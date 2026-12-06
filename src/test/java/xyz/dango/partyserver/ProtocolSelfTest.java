package xyz.dango.partyserver;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 不依赖 Minecraft 的协议自测：直接按客户端 ServerTransport / ListenParty 的调用顺序驱动
 * {@link PartyStore}，覆盖握手、开房、权限、ETag 冲突、成员控制、监听推送和离线清理。
 */
public final class ProtocolSelfTest {

    private static final UUID HOST = UUID.fromString("82ac8675-7514-365d-91f0-16c6c7264620");
    private static final UUID MEMBER = UUID.fromString("df303742-0430-4acf-b552-6235190efa06");

    private static final List<JsonObject> OUT = new ArrayList<>();
    private static long ids = 0;
    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) {
        PartyStore.setSender((player, message) -> OUT.add(message.deepCopy()));

        hello();
        createRoomFlow();
        permissions();
        memberControl();
        listenerPush();
        roomList();
        orderingAndLimits();
        cleanupOnLeave();

        System.out.println("----------------------------------------");
        System.out.println("passed=" + passed + " failed=" + failed);
        if (failed > 0) System.exit(1);
    }

    // ---------------------------------------------------------------- 场景

    private static void hello() {
        PartyStore.clear();
        JsonObject reply = call(HOST, "hello", "", null, null, null);
        check("hello.protocol", reply != null && reply.get("protocol").getAsInt() == 1);
        check("hello.uid", reply != null && reply.get("uid").getAsString().equals(HOST.toString()));
        check("hello.now", reply != null && reply.get("now").getAsLong() > 1_600_000_000_000L);
        check("hello.status", reply != null && reply.get("status").getAsInt() == 200);
    }

    private static void createRoomFlow() {
        PartyStore.clear();
        String code = "D-ABCDE";

        JsonObject empty = call(HOST, "get", "rooms/" + code, null, null, null);
        check("create.initial-null", empty != null && empty.get("value").isJsonNull());
        String etag0 = empty.get("etag").getAsString();

        JsonObject room = roomJson(HOST, "hostname", 3);
        JsonObject created = call(HOST, "putIf", "rooms/" + code, room, etag0, null);
        check("create.putIf", created != null && created.get("status").getAsInt() == 200);
        check("create.timestamp-resolved",
                created != null && created.getAsJsonObject("value").get("createdAt").getAsJsonPrimitive().isNumber());

        JsonObject read = call(HOST, "get", "rooms/" + code, null, null, null);
        check("create.visible", read != null && read.getAsJsonObject("value").get("host").getAsString().equals(HOST.toString()));
        String etag1 = read.get("etag").getAsString();

        JsonObject stale = call(HOST, "putIf", "rooms/" + code, roomJson(HOST, "again", 3), etag0, null);
        check("create.stale-etag-412", stale != null && stale.get("status").getAsInt() == 412);

        JsonObject state = new JsonObject();
        state.addProperty("trackId", 42);
        state.addProperty("pos", 1000);
        state.addProperty("playing", true);
        state.add("at", JsonParser.parseString("{\".sv\":\"timestamp\"}"));
        JsonObject putState = call(HOST, "put", "rooms/" + code + "/state", state, null, null);
        check("host.write-state", putState != null && putState.get("status").getAsInt() == 200);

        JsonObject readState = call(HOST, "get", "rooms/" + code + "/state", null, null, null);
        check("state.at-resolved",
                readState != null && readState.getAsJsonObject("value").get("at").getAsJsonPrimitive().isNumber());

        // 成员的写：先加自己，再改心跳，再试改 state
        JsonObject join = call(MEMBER, "put", "rooms/" + code + "/members/" + MEMBER,
                memberJson("member"), null, null);
        check("member.join", join != null && join.get("status").getAsInt() == 200);

        JsonObject heartbeat = new JsonObject();
        heartbeat.add("lastSeen", JsonParser.parseString("{\".sv\":\"timestamp\"}"));
        JsonObject hb = call(MEMBER, "patch", "rooms/" + code + "/members/" + MEMBER, heartbeat, null, null);
        check("member.heartbeat", hb != null && hb.get("status").getAsInt() == 200);

        JsonObject steal = call(MEMBER, "put", "rooms/" + code + "/state", state, null, null);
        check("member.state-403", steal != null && steal.get("status").getAsInt() == 403);

        JsonObject other = call(MEMBER, "put", "rooms/" + code + "/members/" + HOST, memberJson("x"), null, null);
        check("member.other-member-403", other != null && other.get("status").getAsInt() == 403);

        JsonObject noEtag = call(HOST, "putIf", "rooms/" + code, roomJson(HOST, "x", 3), null, null);
        check("putIf.no-etag-412", noEtag != null && noEtag.get("status").getAsInt() == 412);
    }

    private static void permissions() {
        PartyStore.clear();
        String code = "D-PERM1";
        call(HOST, "put", "rooms/" + code, roomJson(HOST, "host", 3), null, null);

        JsonObject deleteByMember = call(MEMBER, "delete", "rooms/" + code, null, null, null);
        check("perm.member-cannot-delete-room", deleteByMember != null && deleteByMember.get("status").getAsInt() == 403);

        JsonObject hostDelete = call(HOST, "delete", "rooms/" + code, null, null, null);
        check("perm.host-delete", hostDelete != null && hostDelete.get("status").getAsInt() == 200);

        JsonObject gone = call(HOST, "get", "rooms/" + code, null, null, null);
        check("perm.deleted", gone != null && gone.get("value").isJsonNull());

        // 房主很久没心跳的房间可以被接管
        String old = "D-OLD01";
        JsonObject oldRoom = roomJson(HOST, "ghost", 3);
        oldRoom.getAsJsonObject("members").getAsJsonObject(HOST.toString())
                .addProperty("lastSeen", System.currentTimeMillis() - 20 * 60_000L);
        call(HOST, "put", "rooms/" + old, oldRoom, null, null);
        JsonObject takeover = call(MEMBER, "put", "rooms/" + old, roomJson(MEMBER, "new", 3), null, null);
        check("perm.takeover-abandoned", takeover != null && takeover.get("status").getAsInt() == 200);
    }

    private static void memberControl() {
        PartyStore.clear();
        String code = "D-CTRL1";
        call(HOST, "put", "rooms/" + code, roomJson(HOST, "host", 3), null, null);
        call(MEMBER, "put", "rooms/" + code + "/members/" + MEMBER, memberJson("member"), null, null);

        JsonObject req = requestJson(MEMBER);
        JsonObject allowed = call(MEMBER, "put", "rooms/" + code + "/req", req, null, null);
        check("control.req-allowed", allowed != null && allowed.get("status").getAsInt() == 200);

        JsonObject off = new JsonObject();
        off.addProperty("memberControl", false);
        JsonObject patched = call(HOST, "patch", "rooms/" + code, off, null, null);
        check("control.host-sets-false", patched != null && patched.get("status").getAsInt() == 200);

        JsonObject denied = call(MEMBER, "put", "rooms/" + code + "/req", requestJson(MEMBER), null, null);
        check("control.req-denied", denied != null && denied.get("status").getAsInt() == 403);

        JsonObject outsider = call(UUID.randomUUID(), "put", "rooms/" + code + "/req", requestJson(MEMBER), null, null);
        check("control.outsider-denied", outsider != null && outsider.get("status").getAsInt() == 403);
    }

    private static void listenerPush() {
        PartyStore.clear();
        String code = "D-LIST1";
        call(HOST, "put", "rooms/" + code, roomJson(HOST, "host", 3), null, null);

        int sub = 1;
        OUT.clear();
        call(MEMBER, "listen", "rooms/" + code, null, null, sub);
        JsonObject first = lastPush(sub);
        check("listen.initial-push", first != null && first.getAsJsonObject("data").get("host").getAsString().equals(HOST.toString()));

        OUT.clear();
        JsonObject state = new JsonObject();
        state.addProperty("trackId", 7);
        state.addProperty("playing", true);
        call(HOST, "put", "rooms/" + code + "/state", state, null, null);
        JsonObject second = lastPush(sub);
        check("listen.update-push",
                second != null && second.getAsJsonObject("data").getAsJsonObject("state").get("trackId").getAsInt() == 7);

        OUT.clear();
        call(MEMBER, "unlisten", "rooms/" + code, null, null, sub);
        JsonObject afterUnlisten = new JsonObject();
        afterUnlisten.addProperty("trackId", 9);
        call(HOST, "put", "rooms/" + code + "/state", afterUnlisten, null, null);
        check("listen.no-push-after-unlisten", lastPush(sub) == null);
    }

    private static void roomList() {
        PartyStore.clear();
        call(HOST, "put", "rooms/D-LST01", roomJson(HOST, "Alice", 3), null, null);
        JsonObject state = new JsonObject();
        state.addProperty("name", "Song A");
        state.addProperty("artists", "Someone");
        state.addProperty("playing", true);
        state.addProperty("pos", 1000);
        call(HOST, "put", "rooms/D-LST01/state", state, null, null);
        call(MEMBER, "put", "rooms/D-LST02", roomJson(MEMBER, "Bob", 3), null, null);

        // 房主 120 秒没心跳的幽灵房不应该出现在列表里
        String ghost = "D-GHOST";
        JsonObject ghostRoom = roomJson(HOST, "Ghost", 3);
        ghostRoom.getAsJsonObject("members").getAsJsonObject(HOST.toString())
                .addProperty("lastSeen", System.currentTimeMillis() - 120_000L);
        call(HOST, "put", "rooms/" + ghost, ghostRoom, null, null);

        JsonArray rooms = callList(MEMBER, 12).getAsJsonArray("rooms");
        check("list.count", rooms.size() == 2);

        JsonObject alice = null;
        for (JsonElement element : rooms) {
            JsonObject item = element.getAsJsonObject();
            if ("D-LST01".equals(item.get("code").getAsString())) alice = item;
        }
        check("list.hostname", alice != null && "Alice".equals(alice.get("hostName").getAsString()));
        check("list.members", alice != null && alice.get("members").getAsInt() == 1);
        check("list.track", alice != null && "Song A".equals(alice.get("track").getAsString()));
        check("list.playing", alice != null && alice.get("playing").getAsBoolean());
        check("list.ghost-hidden", rooms.size() == 2);

        check("list.limit", callList(MEMBER, 1).getAsJsonArray("rooms").size() == 1);
    }

    private static JsonObject callList(UUID player, int limit) {
        JsonObject msg = new JsonObject();
        msg.addProperty("id", ++ids);
        msg.addProperty("op", "list");
        msg.addProperty("limit", limit);
        long thisId = ids;
        OUT.clear();
        PartyStore.handle(player, msg);
        for (JsonObject out : OUT) {
            if (out.has("re") && out.get("re").getAsLong() == thisId) return out;
        }
        return new JsonObject();
    }

    private static void orderingAndLimits() {
        PartyStore.clear();
        String code = "D-ORD01";
        call(HOST, "put", "rooms/" + code, roomJson(HOST, "host", 3), null, null);

        // 应答必须在推送之前发出（上游顺序）
        OUT.clear();
        JsonObject msg = new JsonObject();
        msg.addProperty("id", ++ids);
        msg.addProperty("op", "listen");
        msg.addProperty("path", "rooms/" + code);
        msg.addProperty("sub", 5);
        long thisId = ids;
        PartyStore.handle(MEMBER, msg);
        boolean replyFirst = !OUT.isEmpty() && OUT.get(0).has("re") && OUT.get(0).get("re").getAsLong() == thisId;
        boolean pushSecond = OUT.size() > 1 && OUT.get(1).has("ev") && OUT.get(1).get("ev").getAsInt() == 5;
        check("order.reply-before-push", replyFirst && pushSecond);

        // 监听数量上限：第 33 条被拒（服务端防御，不依赖客户端自觉）
        OUT.clear();
        JsonObject last = null;
        for (int sub = 100; sub <= 132; sub++) {
            JsonObject listen = new JsonObject();
            listen.addProperty("id", ++ids);
            listen.addProperty("op", "listen");
            listen.addProperty("path", "rooms/" + code);
            listen.addProperty("sub", sub);
            long id = ids;
            PartyStore.handle(MEMBER, listen);
            for (JsonObject out : OUT) {
                if (out.has("re") && out.get("re").getAsLong() == id) last = out;
            }
        }
        check("limits.listener-cap-403", last != null && last.get("status").getAsInt() == 403);

        // 房间数量上限
        PartyStore.clear();
        String stress = "D-CAP";
        JsonObject result = null;
        for (int i = 0; i < 257; i++) {
            String c = String.format("D-%04d", i);
            result = call(HOST, "put", "rooms/" + c, roomJson(HOST, "h", 3), null, null);
            if (i == 256) {
                check("limits.room-cap-403", result != null && result.get("status").getAsInt() == 403);
            }
        }
        String unused = stress;
    }

    private static void cleanupOnLeave() {
        PartyStore.clear();
        String mine = "D-LEAV1";
        String others = "D-LEAV2";
        call(HOST, "put", "rooms/" + mine, roomJson(HOST, "host", 3), null, null);
        call(MEMBER, "put", "rooms/" + others, roomJson(MEMBER, "member", 3), null, null);
        call(MEMBER, "put", "rooms/" + mine + "/members/" + MEMBER, memberJson("member"), null, null);

        PartyStore.playerLeft(HOST);
        JsonObject goneRoom = call(MEMBER, "get", "rooms/" + mine, null, null, null);
        check("leave.host-room-removed", goneRoom != null && goneRoom.get("value").isJsonNull());

        String third = "D-LEAV3";
        call(HOST, "put", "rooms/" + third, roomJson(HOST, "host", 3), null, null);
        call(MEMBER, "put", "rooms/" + third + "/members/" + MEMBER, memberJson("member"), null, null);
        PartyStore.playerLeft(MEMBER);
        JsonObject members = call(HOST, "get", "rooms/" + third + "/members", null, null, null);
        check("leave.member-entry-removed",
                members != null && !members.getAsJsonObject("value").has(MEMBER.toString()));
    }

    // ---------------------------------------------------------------- 工具

    private static JsonObject roomJson(UUID host, String hostName, int protocol) {
        JsonObject room = new JsonObject();
        room.addProperty("protocol", protocol);
        room.addProperty("host", host.toString());
        room.addProperty("hostName", hostName);
        room.addProperty("memberControl", true);
        room.add("createdAt", JsonParser.parseString("{\".sv\":\"timestamp\"}"));
        JsonObject members = new JsonObject();
        JsonObject self = new JsonObject();
        self.addProperty("name", hostName);
        self.add("lastSeen", JsonParser.parseString("{\".sv\":\"timestamp\"}"));
        members.add(host.toString(), self);
        room.add("members", members);
        return room;
    }

    private static JsonObject memberJson(String name) {
        JsonObject me = new JsonObject();
        me.addProperty("name", name);
        me.add("lastSeen", JsonParser.parseString("{\".sv\":\"timestamp\"}"));
        return me;
    }

    private static JsonObject requestJson(UUID by) {
        JsonObject req = new JsonObject();
        req.addProperty("id", "req-1");
        req.addProperty("by", by.toString());
        req.addProperty("byName", "member");
        req.addProperty("op", "next");
        req.addProperty("trackId", 1);
        req.add("at", JsonParser.parseString("{\".sv\":\"timestamp\"}"));
        return req;
    }

    private static JsonObject call(UUID player, String op, String path, JsonElement value, String etag, Integer sub) {
        JsonObject msg = new JsonObject();
        msg.addProperty("id", ++ids);
        msg.addProperty("op", op);
        msg.addProperty("path", path);
        if (value != null) msg.add("value", value);
        if (etag != null) msg.addProperty("etag", etag);
        if (sub != null) msg.addProperty("sub", sub);
        OUT.clear();
        PartyStore.handle(player, msg);
        for (JsonObject out : OUT) {
            if (out.has("re") && out.get("re").getAsLong() == ids) return out;
        }
        return null;
    }

    private static JsonObject lastPush(int sub) {
        JsonObject found = null;
        for (JsonObject out : OUT) {
            if (out.has("ev") && out.get("ev").getAsInt() == sub) found = out;
        }
        return found;
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("PASS  " + name);
        } else {
            failed++;
            System.out.println("FAIL  " + name);
        }
    }

    private static JsonArray unused() {
        return new JsonArray();
    }
}
