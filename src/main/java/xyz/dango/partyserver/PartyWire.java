package xyz.dango.partyserver;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 分片 / 拼片 / 收发，语义与客户端 PartyNet 一致：
 * 一块的格式是 {@code msgId|第几块|共几块|内容}，每块最多 8000 个字符。
 * 客户端发给服务器的包上限 32 KB，中文 3 字节一个字也不会超。
 */
final class PartyWire {

    private static final int CHUNK = 8000;
    private static final long PARTIAL_TTL_MS = 30_000L;

    private static final AtomicLong IDS = new AtomicLong();
    private static final Map<String, Partial> PARTIALS = new ConcurrentHashMap<>();
    private static volatile MinecraftServer server;

    private PartyWire() {}

    static void bind(MinecraftServer s) {
        server = s;
    }

    static void unbind(MinecraftServer s) {
        server = null;
        PARTIALS.clear();
    }

    /** 客户端掉线时丢掉它没拼完的碎片 */
    static void forget(UUID player) {
        String prefix = player + "|";
        PARTIALS.keySet().removeIf(k -> k.startsWith(prefix));
    }

    /**
     * 玩家进服几秒后在服务器线程上确认一次：这个客户端是否已经注册了 dangomusic:party。
     * 这是通道协商（Fabric API 在配置阶段交换注册表）是否成功的直接证据。
     */
    static void probeChannel(UUID player) {
        MinecraftServer s = server;
        if (s == null) return;
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(3000L);
            } catch (InterruptedException e) {
                return;
            }
            s.execute(() -> {
                try {
                    ServerPlayer p = s.getPlayerList().getPlayer(player);
                    if (p == null) return;
                    boolean known = ServerPlayNetworking.canSend(p, PartyServerMod.Frame.TYPE);
                    PartyServerMod.LOG.info("[dango-party] {} channel {}: {}", player,
                            PartyServerMod.Frame.TYPE.id(), known ? "known by client" : "NOT known by client");
                } catch (Exception e) {
                    // 服务器可能正在关，探测失败不影响任何功能
                }
            });
        }, "dango-party-probe");
        t.setDaemon(true);
        t.start();
    }

    // ---------------------------------------------------------------- 收

    static void receive(UUID player, String frame) {
        String text = accept(player.toString(), frame);
        if (text == null) return;
        JsonObject msg;
        try {
            msg = JsonParser.parseString(text).getAsJsonObject();
        } catch (Exception e) {
            PartyServerMod.LOG.warn("[dango-party] malformed message from {}: {}", player, e.toString());
            return;
        }
        try {
            PartyStore.handle(player, msg);
        } catch (Exception e) {
            PartyServerMod.LOG.warn("[dango-party] handler failed: {}", e.toString());
        }
    }

    // ---------------------------------------------------------------- 发

    static void sendToPlayer(UUID target, JsonObject message) {
        MinecraftServer s = server;
        if (s == null) return;
        ServerPlayer player = s.getPlayerList().getPlayer(target);
        if (player == null) return;
        String text = message.toString();
        Runnable task = () -> {
            for (String piece : split(text)) {
                try {
                    if (ServerPlayNetworking.canSend(player, PartyServerMod.Frame.TYPE)) {
                        ServerPlayNetworking.send(player, new PartyServerMod.Frame(piece));
                    } else {
                        return;
                    }
                } catch (Exception e) {
                    PartyServerMod.LOG.warn("[dango-party] send to {} failed: {}", target, e.toString());
                    return;
                }
            }
        };
        if (s.isSameThread()) task.run();
        else s.execute(task);
    }

    private static List<String> split(String message) {
        long id = IDS.incrementAndGet();
        int count = Math.max(1, (message.length() + CHUNK - 1) / CHUNK);
        List<String> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int from = i * CHUNK;
            int to = Math.min(message.length(), (i + 1) * CHUNK);
            out.add(id + "|" + i + "|" + count + "|" + message.substring(from, to));
        }
        return out;
    }

    // ---------------------------------------------------------------- 拼

    private static final class Partial {
        final String[] parts;
        int got;
        final long at = System.currentTimeMillis();

        Partial(int count) {
            this.parts = new String[count];
        }
    }

    private static String accept(String sender, String frame) {
        int p1 = frame.indexOf('|');
        int p2 = p1 < 0 ? -1 : frame.indexOf('|', p1 + 1);
        int p3 = p2 < 0 ? -1 : frame.indexOf('|', p2 + 1);
        if (p1 <= 0 || p2 <= p1 || p3 <= p2) return null;

        String id = frame.substring(0, p1);
        int index;
        int count;
        try {
            index = Integer.parseInt(frame.substring(p1 + 1, p2));
            count = Integer.parseInt(frame.substring(p2 + 1, p3));
        } catch (NumberFormatException e) {
            return null;
        }
        if (count < 1 || count > 256 || index < 0 || index >= count) return null;

        String body = frame.substring(p3 + 1);
        if (count == 1) return body;

        long now = System.currentTimeMillis();
        PARTIALS.entrySet().removeIf(e -> now - e.getValue().at > PARTIAL_TTL_MS);

        String key = sender + "|" + id;
        Partial partial = PARTIALS.computeIfAbsent(key, k -> new Partial(count));
        synchronized (partial) {
            if (partial.parts.length != count || partial.parts[index] != null) return null;
            partial.parts[index] = body;
            if (++partial.got < count) return null;
        }
        PARTIALS.remove(key);

        StringBuilder sb = new StringBuilder(count * CHUNK);
        for (String s : partial.parts) sb.append(s);
        return sb.toString();
    }
}
