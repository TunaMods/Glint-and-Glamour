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
 * S→C: the server's shared blueprint trims, name to raw JSON, so the client reuses the parser it reads local files
 * with. In single player the integrated server's pool is the client's own trims folder, so the Import lists treat a
 * name in both as the personal file.
 */
public record GlintServerBlueprintsSyncPacket(Map<String, String> blueprints) implements CustomPacketPayload {

    public static final Type<GlintServerBlueprintsSyncPacket> TYPE =
            new Type<>(CustomGlint.res("glint_server_blueprints"));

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
                        // Read exactly what the writer wrote (bounded by MAX_BLUEPRINTS on save); truncating the
                        // loop would leave trailing bytes unread and trip NeoForge's "did not read all bytes" check.
                        int count = buf.readVarInt();
                        Map<String, String> map = new LinkedHashMap<>();
                        for (int i = 0; i < count; i++) {
                            String name = buf.readUtf();
                            String json = buf.readUtf(ServerBlueprints.MAX_BLUEPRINT_BYTES);
                            map.put(name, json);
                        }
                        return new GlintServerBlueprintsSyncPacket(map);
                    }
            );

    /** Client-side mirror of the connected server's shared blueprints (name → raw JSON). Empty in single-player. */
    public static final Map<String, String> CLIENT_SERVER_BLUEPRINTS = new LinkedHashMap<>();

    // Moves on every change to the mirror, for the Import lists to rebuild on. Client thread only.
    private static int clientVersion;

    public static int clientVersion() { return clientVersion; }

    /** Drops the mirror on disconnect so a later session can't read the previous server's blueprints. */
    public static void clearClient() {
        CLIENT_SERVER_BLUEPRINTS.clear();
        clientVersion++;
    }

    /** Drop one entry ahead of the server's re-sync, for instant feedback on a delete. */
    public static void forgetClient(String name) {
        if (CLIENT_SERVER_BLUEPRINTS.remove(name) != null) clientVersion++;
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void handle(GlintServerBlueprintsSyncPacket pkt, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            CLIENT_SERVER_BLUEPRINTS.clear();
            CLIENT_SERVER_BLUEPRINTS.putAll(pkt.blueprints);
            clientVersion++;
        });
    }
}
