package xyz.dango.partyserver;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 一起听歌的服务端数据：和 Firebase 实时数据库一样的一棵 JSON 树，只放在内存里。
 *
 * 收到的每条消息：{"id":序号,"op":操作,"path":"rooms/...",...}，回一条 {"re":序号,"status":200,...}；
 * 有人监听的路径变了，推一条 {"ev":监听号,"data":...}。
 * 谁能在哪儿写，和 DangoMusic 的 database.rules.json 一致。
 */
final class PartyStore {

    /** 与客户端 PartyNet.PROTOCOL 一致；不一致客户端会退回 Firebase */
    static final int PROTOCOL = 1;

    private static final int MAX_ROOM_CHARS = 1_000_000;
    private static final long ABANDONED_MS = 600_000L;
    /** 防御性上限：一个玩家最多挂多少条监听、整棵树最多多少个房间 */
    private static final int MAX_LISTENERS_PER_PLAYER = 32;
    private static final int MAX_ROOMS = 256;

    private static final Object LOCK = new Object();
    private static JsonObject root = new JsonObject();

    private record Listener(UUID player, int sub, List<String> path) {}

    private record Outbound(UUID to, JsonObject message) {}

    private static final List<Listener> listeners = new ArrayList<>();

    /** 出站出口；正常是网络包，自测时换成收集器 */
    interface Sender {
        void send(UUID player, JsonObject message);
    }

    private static volatile Sender sender = PartyWire::sendToPlayer;

    static void setSender(Sender testSender) {
        sender = testSender;
    }

    private PartyStore() {}

    static void clear() {
        synchronized (LOCK) {
            root = new JsonObject();
            listeners.clear();
        }
    }

    // ---------------------------------------------------------------- 树的读写

    private static List<String> segments(String path) {
        List<String> out = new ArrayList<>();
        if (path == null) return out;
        for (String s : path.split("/")) {
            if (!s.isEmpty()) out.add(s);
        }
        return out;
    }

    private static JsonElement read(List<String> path) {
        JsonElement node = root;
        for (String key : path) {
            if (!(node instanceof JsonObject obj)) return null;
            node = obj.get(key);
            if (node == null) return null;
        }
        return node;
    }

    private static void write(List<String> path, JsonElement value) {
        JsonElement result = set(root, path, value);
        root = result instanceof JsonObject obj ? obj : new JsonObject();
    }

    private static JsonElement set(JsonElement node, List<String> path, JsonElement value) {
        if (path.isEmpty()) return value;
        JsonObject obj = node instanceof JsonObject existing ? existing : new JsonObject();
        String key = path.getFirst();
        JsonElement child = set(obj.get(key), path.subList(1, path.size()), value);
        if (child == null) obj.remove(key);
        else obj.add(key, child);
        return obj.entrySet().isEmpty() ? null : obj;
    }

    /** 写入前把 {".sv":"timestamp"} 换成服务器现在的时间；空对象 / null 当成删除 */
    private static JsonElement resolve(JsonElement value, long now) {
        if (value == null || value.isJsonNull()) return null;
        if (!value.isJsonObject()) return value;
        JsonObject obj = value.getAsJsonObject();
        if (obj.entrySet().size() == 1) {
            JsonElement sv = obj.get(".sv");
            if (sv != null && sv.isJsonPrimitive() && sv.getAsJsonPrimitive().isString()
                    && "timestamp".equals(sv.getAsString())) {
                return new JsonPrimitive(now);
            }
        }
        JsonObject out = new JsonObject();
        for (var entry : obj.entrySet()) {
            JsonElement resolved = resolve(entry.getValue(), now);
            if (resolved != null) out.add(entry.getKey(), resolved);
        }
        return out.entrySet().isEmpty() ? null : out;
    }

    private static String etag(JsonElement value) {
        String text = value == null ? "null" : value.toString();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(24);
            for (int i = 0; i < 12; i++) {
                sb.append(Character.forDigit((digest[i] >> 4) & 0xF, 16));
                sb.append(Character.forDigit(digest[i] & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return "null";
        }
    }

    private static JsonElement deepCopy(JsonElement element) {
        return element == null ? null : JsonParser.parseString(element.toString());
    }

    // ---------------------------------------------------------------- 谁能写

    private static boolean canWrite(String uid, List<String> path, long now) {
        if (path.size() < 2 || !"rooms".equals(path.get(0))) return false;
        String code = path.get(1);
        if (code.length() > 16) return false;

        JsonObject room = read(List.of("rooms", code)) instanceof JsonObject o ? o : null;
        String host = room != null && room.get("host") != null && room.get("host").isJsonPrimitive()
                && room.get("host").getAsJsonPrimitive().isString()
                ? room.get("host").getAsString() : null;

        long hostSeen = 0L;
        if (room != null && room.get("members") instanceof JsonObject members && host != null
                && members.get(host) instanceof JsonObject hostEntry
                && hostEntry.get("lastSeen") != null && hostEntry.get("lastSeen").isJsonPrimitive()) {
            try {
                hostSeen = hostEntry.get("lastSeen").getAsLong();
            } catch (Exception ignored) {
                hostSeen = 0L;
            }
        }

        // 房间本身：还没有、自己是房主，或者房主很久没心跳了（可以接管）
        if (room == null) {
            // 新建房间：树里房间不能无限增长
            JsonElement rooms = root.get("rooms");
            int count = rooms instanceof JsonObject o ? o.entrySet().size() : 0;
            return count < MAX_ROOMS;
        }
        if (uid.equals(host) || now - hostSeen > ABANDONED_MS) return true;
        // 成员只能改自己那条
        if (path.size() >= 4 && "members".equals(path.get(2))) return path.get(3).equals(uid);
        // 请求：房间里的成员，并且房主开着"允许成员控制"
        if (path.size() >= 3 && "req".equals(path.get(2))) {
            boolean member = room.get("members") instanceof JsonObject m && m.has(uid);
            JsonElement control = room.get("memberControl");
            boolean allowed = control != null && control.isJsonPrimitive() && control.getAsJsonPrimitive().isBoolean()
                    && control.getAsBoolean();
            return member && allowed;
        }
        return false;
    }

    /** 写完以后房间不能太大，房主也不能被改成别人 */
    private static boolean valid(String uid, String code, JsonElement before) {
        JsonObject room = read(List.of("rooms", code)) instanceof JsonObject o ? o : null;
        if (room == null) return true;
        if (room.toString().length() > MAX_ROOM_CHARS) return false;
        JsonElement hostElement = room.get("host");
        if (hostElement == null || !hostElement.isJsonPrimitive()) return false;
        String host = hostElement.getAsString();
        String oldHost = before instanceof JsonObject b && b.get("host") != null && b.get("host").isJsonPrimitive()
                ? b.get("host").getAsString() : null;
        return uid.equals(host) || host.equals(oldHost);
    }

    /** 试着写：没权限 / 写完不合规就撤回，返回 false */
    private static boolean tryWrite(String uid, List<String> path, Runnable apply, long now) {
        if (!canWrite(uid, path, now)) return false;
        String code = path.get(1);
        JsonElement before = deepCopy(read(List.of("rooms", code)));
        apply.run();
        if (valid(uid, code, before)) return true;
        write(List.of("rooms", code), before);
        return false;
    }

    // ---------------------------------------------------------------- 消息

    static void handle(UUID player, JsonObject msg) {
        String uid = player.toString();

        JsonElement idElement = msg.get("id");
        if (idElement == null || !idElement.isJsonPrimitive()) return;
        long id;
        try {
            id = idElement.getAsLong();
        } catch (Exception e) {
            return;
        }
        JsonElement opElement = msg.get("op");
        if (opElement == null || !opElement.isJsonPrimitive()) return;
        String op = opElement.getAsString();

        JsonElement pathElement = msg.get("path");
        List<String> path = segments(pathElement != null && pathElement.isJsonPrimitive() ? pathElement.getAsString() : "");

        long now = System.currentTimeMillis();
        JsonObject reply = new JsonObject();
        reply.addProperty("re", id);
        reply.addProperty("status", 200);

        List<List<String>> changed = new ArrayList<>();
        List<Outbound> outbound = new ArrayList<>();
        int listenSub = 0;

        synchronized (LOCK) {
            switch (op) {
                case "hello" -> {
                    reply.addProperty("protocol", PROTOCOL);
                    reply.addProperty("uid", uid);
                    reply.addProperty("now", now);
                    PartyServerMod.LOG.info("[dango-party] handshake from {} (protocol {})", uid, PROTOCOL);
                }
                case "time" -> reply.addProperty("now", now);
                case "get" -> {
                    JsonElement value = read(path);
                    reply.add("value", value == null ? JsonNull.INSTANCE : value.deepCopy());
                    reply.addProperty("etag", etag(value));
                }
                case "put", "putIf" -> {
                    JsonElement value = resolve(msg.get("value"), now);
                    boolean etagMismatch = false;
                    if ("putIf".equals(op)) {
                        JsonElement clientEtag = msg.get("etag");
                        String expected = clientEtag != null && clientEtag.isJsonPrimitive() ? clientEtag.getAsString() : null;
                        // 和上游一致：没带 etag 也算冲突
                        if (expected == null || !expected.equals(etag(read(path)))) etagMismatch = true;
                    }
                    if (etagMismatch) {
                        reply.addProperty("status", 412);
                    } else if (tryWrite(uid, path, () -> write(path, value), now)) {
                        reply.add("value", value == null ? JsonNull.INSTANCE : value.deepCopy());
                        changed.add(path);
                    } else {
                        reply.addProperty("status", 403);
                    }
                }
                case "patch" -> {
                    JsonElement valueElement = msg.get("value");
                    if (!(valueElement instanceof JsonObject data)) {
                        reply.addProperty("status", 400);
                    } else {
                        List<List<String>> targets = new ArrayList<>();
                        List<JsonElement> values = new ArrayList<>();
                        for (var entry : data.entrySet()) {
                            List<String> target = new ArrayList<>(path);
                            target.addAll(segments(entry.getKey()));
                            targets.add(target);
                            values.add(resolve(entry.getValue(), now));
                        }
                        boolean allowed = true;
                        for (List<String> target : targets) {
                            if (!canWrite(uid, target, now)) {
                                allowed = false;
                                break;
                            }
                        }
                        if (allowed && tryWrite(uid, path, () -> {
                            for (int i = 0; i < targets.size(); i++) write(targets.get(i), values.get(i));
                        }, now)) {
                            reply.add("value", data.deepCopy());
                            changed.add(path);
                        } else {
                            reply.addProperty("status", 403);
                        }
                    }
                }
                case "delete" -> {
                    if (tryWrite(uid, path, () -> write(path, null), now)) changed.add(path);
                    else reply.addProperty("status", 403);
                }
                case "list" -> {
                    // 扩展：把当前开着的房间列给客户端（客户端只用旧协议时不会发这个 op）
                    int limit = Math.min(24, Math.max(1, intOr(msg.get("limit"), 12)));
                    JsonArray roomsOut = new JsonArray();
                    if (root.get("rooms") instanceof JsonObject rooms) {
                        for (var entry : rooms.entrySet()) {
                            if (roomsOut.size() >= limit) break;
                            if (!(entry.getValue() instanceof JsonObject room)) continue;
                            JsonElement hostEl = room.get("host");
                            long seen = 0L;
                            if (hostEl != null && hostEl.isJsonPrimitive()
                                    && room.get("members") instanceof JsonObject m
                                    && m.get(hostEl.getAsString()) instanceof JsonObject h
                                    && h.get("lastSeen") != null && h.get("lastSeen").isJsonPrimitive()) {
                                try {
                                    seen = h.get("lastSeen").getAsLong();
                                } catch (Exception ignored) {
                                    seen = 0L;
                                }
                            }
                            // 房主 90 秒没心跳的房间不显示（还没到 10 分钟可接管）
                            if (now - seen > 90_000L) continue;
                            JsonObject item = new JsonObject();
                            item.addProperty("code", entry.getKey());
                            item.addProperty("hostName", string(room, "hostName", "?"));
                            item.addProperty("members", room.get("members") instanceof JsonObject mm ? mm.entrySet().size() : 0);
                            JsonElement ctl = room.get("memberControl");
                            item.addProperty("memberControl", ctl != null && ctl.isJsonPrimitive() && ctl.getAsJsonPrimitive().isBoolean() && ctl.getAsBoolean());
                            if (room.get("state") instanceof JsonObject st) {
                                item.addProperty("track", string(st, "name", ""));
                                item.addProperty("artists", string(st, "artists", ""));
                                item.addProperty("playing", st.get("playing") != null && st.get("playing").getAsBoolean());
                                item.addProperty("pos", st.get("pos") != null && st.get("pos").isJsonPrimitive() ? st.get("pos").getAsLong() : 0L);
                            }
                            roomsOut.add(item);
                        }
                    }
                    reply.add("rooms", roomsOut);
                }
                case "listen" -> {
                    listenSub = intOr(msg.get("sub"), 0);
                    UUID self = player;
                    int sub = listenSub;
                    boolean already = listeners.stream().anyMatch(l -> l.player().equals(self) && l.sub() == sub);
                    long mine = listeners.stream().filter(l -> l.player().equals(self)).count();
                    if (!already && mine >= MAX_LISTENERS_PER_PLAYER) {
                        reply.addProperty("status", 403);
                    } else {
                        listeners.removeIf(l -> l.player().equals(self) && l.sub() == sub);
                        listeners.add(new Listener(player, sub, path));
                    }
                }
                case "unlisten" -> {
                    int sub = intOr(msg.get("sub"), 0);
                    UUID self = player;
                    listeners.removeIf(l -> l.player().equals(self) && l.sub() == sub);
                }
                default -> reply.addProperty("status", 400);
            }

            if ("listen".equals(op)) {
                UUID self = player;
                int sub = listenSub;
                List<Listener> fresh = listeners.stream()
                        .filter(l -> l.player().equals(self) && l.sub() == sub)
                        .toList();
                collectPushLocked(fresh, outbound);
            }
            for (List<String> changedPath : changed) {
                collectPushLocked(affectedLocked(changedPath), outbound);
            }
        }

        // 先回应答、再推送；两者都不在锁里做网络 I/O
        sender.send(player, reply);
        for (Outbound out : outbound) sender.send(out.to(), out.message());
    }

    private static String string(JsonObject obj, String key, String fallback) {
        JsonElement element = obj.get(key);
        return element != null && element.isJsonPrimitive() ? element.getAsString() : fallback;
    }

    private static int intOr(JsonElement element, int fallback) {
        if (element == null || !element.isJsonPrimitive()) return fallback;
        try {
            return element.getAsInt();
        } catch (Exception e) {
            return fallback;
        }
    }

    /** 写了某条路径：监听路径在它上面或者下面的都要推 */
    private static List<Listener> affectedLocked(List<String> path) {
        List<Listener> out = new ArrayList<>();
        for (Listener l : listeners) {
            int n = Math.min(l.path().size(), path.size());
            if (l.path().subList(0, n).equals(path.subList(0, n))) out.add(l);
        }
        return out;
    }

    /** 只收集要推的消息（持锁调用），真正发送由调用方在锁外做 */
    private static void collectPushLocked(List<Listener> targets, List<Outbound> out) {
        for (Listener l : targets) {
            JsonElement data = read(l.path());
            JsonObject push = new JsonObject();
            push.addProperty("ev", l.sub());
            push.add("data", data == null ? JsonNull.INSTANCE : data.deepCopy());
            out.add(new Outbound(l.player(), push));
        }
    }

    /** 玩家离开服务器：他开的房间关掉，在别人房间里的那条成员记录删掉 */
    static void playerLeft(UUID player) {
        String uid = player.toString();
        List<List<String>> changed = new ArrayList<>();
        List<Outbound> outbound = new ArrayList<>();

        synchronized (LOCK) {
            listeners.removeIf(l -> l.player().equals(player));
            if (root.get("rooms") instanceof JsonObject rooms) {
                for (var entry : List.copyOf(rooms.entrySet())) {
                    String code = entry.getKey();
                    if (!(entry.getValue() instanceof JsonObject room)) continue;
                    JsonElement hostElement = room.get("host");
                    String host = hostElement != null && hostElement.isJsonPrimitive() ? hostElement.getAsString() : null;
                    if (uid.equals(host)) {
                        write(List.of("rooms", code), null);
                        changed.add(List.of("rooms", code));
                    } else if (room.get("members") instanceof JsonObject members && members.has(uid)) {
                        write(List.of("rooms", code, "members", uid), null);
                        changed.add(List.of("rooms", code, "members", uid));
                    }
                }
            }
            for (List<String> path : changed) {
                collectPushLocked(affectedLocked(path), outbound);
            }
        }

        for (Outbound out : outbound) sender.send(out.to(), out.message());
        if (!changed.isEmpty()) PartyServerMod.LOG.info("[dango-party] cleaned up rooms after a player left");
    }
}
