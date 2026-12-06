package xyz.dango.partyserver;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 只装在服务器上的一起听歌中转（DangoMusic 客户端 ServerTransport 的服务器端实现）。
 *
 * 客户端 jar 的 environment 是 client，专用服上永远加载不到它的 PartyNetwork，
 * 所以这个 mod 补上同一套通道：dangomusic:party，载荷是一段文字。
 * 通道是可选的：没装这个 mod 的客户端照样进服，只是退回 Firebase。
 */
public final class PartyServerMod implements ModInitializer {

    public static final Logger LOG = LoggerFactory.getLogger("DangoPartyServer");

    /** 一段文字。和客户端 PartyNetwork.Frame 完全一致的 id 与编码。 */
    public record Frame(String data) implements CustomPacketPayload {
        public static final Type<Frame> TYPE = new Type<>(Identifier.fromNamespaceAndPath("dangomusic", "party"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Frame> CODEC = StreamCodec.of(
                (buf, frame) -> buf.writeUtf(frame.data(), 32767),
                buf -> new Frame(buf.readUtf(32767)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    @Override
    public void onInitialize() {
        PayloadTypeRegistry.serverboundPlay().register(Frame.TYPE, Frame.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(Frame.TYPE, Frame.CODEC);

        ServerPlayNetworking.registerGlobalReceiver(Frame.TYPE, (frame, context) ->
                PartyWire.receive(context.player().getUUID(), frame.data()));

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) ->
                PartyWire.probeChannel(handler.getPlayer().getUUID()));

        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
            PartyWire.forget(handler.getPlayer().getUUID());
            PartyStore.playerLeft(handler.getPlayer().getUUID());
        });

        ServerLifecycleEvents.SERVER_STARTED.register(PartyWire::bind);
        ServerLifecycleEvents.SERVER_STOPPING.register(PartyWire::unbind);
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> PartyStore.clear());

        LOG.info("[dango-party] Listen Together relay ready on channel dangomusic:party (protocol {})",
                PartyStore.PROTOCOL);
    }
}
