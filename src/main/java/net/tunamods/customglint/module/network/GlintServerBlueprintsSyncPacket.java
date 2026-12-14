package net.tunamods.customglint.module.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.blueprint.ServerBlueprints;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The server's shared blueprints, as name to raw JSON so the client reuses the parser it has for local files. The
 * integrated (single-player) server never sends this; there the client's local scan already covers the same
 * directory.
 */
public record GlintServerBlueprintsSyncPacket(Map<String, String> blueprints) implements CustomPacketPayload {

    public static final Type<GlintServerBlueprintsSyncPacket> TYPE =
            new Type<>(CustomGlint.res("glint_server_blueprints"));

    // Four times ServerBlueprints.MAX_BLUEPRINTS, so a full pool always fits.
    private static final int MAX_ENTRIES = 4096;

    public static final StreamCodec<FriendlyByteBuf, GlintServerBlueprintsSyncPacket> STREAM_CODEC =
            StreamCodec.of(
                    (buf, pkt) -> {
                        buf.writeVarInt(pkt.blueprints.size());
                        for (Map.Entry<String, String> e : pkt.blueprints.entrySet()) {
                            buf.writeUtf(e.getKey());
                            buf.writeUtf(e.getValue(), ServerBlueprints.MAX_BLUEPRINT_BYTES);
                        }
                    },
                    buf -> {
                        int count = buf.readVarInt();
                        Map<String, String> map = new LinkedHashMap<>();
                        // Read at most MAX_ENTRIES pairs. This is the payload's only field, so stopping short
                        // of an absurd count can't misalign anything after it.
                        for (int i = 0; i < Math.max(0, Math.min(count, MAX_ENTRIES)); i++) {
                            String name = buf.readUtf();
                            String json = buf.readUtf(ServerBlueprints.MAX_BLUEPRINT_BYTES);
                            map.put(name, json);
                        }
                        return new GlintServerBlueprintsSyncPacket(map);
                    }
            );

    // Client side. Empty in single-player.
    public static final Map<String, String> CLIENT_SERVER_BLUEPRINTS = new LinkedHashMap<>();

    public static void clearClient() { CLIENT_SERVER_BLUEPRINTS.clear(); }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void handle(GlintServerBlueprintsSyncPacket pkt, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            CLIENT_SERVER_BLUEPRINTS.clear();
            CLIENT_SERVER_BLUEPRINTS.putAll(pkt.blueprints);
        });
    }
}
