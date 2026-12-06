package net.tunamods.customglint.module.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.network.NetworkEvent;
import net.tunamods.customglint.module.blueprint.ServerBlueprints;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/** Raw JSON, so the client parses it like its local files. Single-player never sends this: the client's own scan reads
 *  the same folder. */
public class GlintServerBlueprintsSyncPacket {

    // writeUtf's default 32767 would throw on a larger blueprint and break sync for everyone opening a table.
    private static final int MAX_JSON = ServerBlueprints.MAX_BLUEPRINT_BYTES;

    // Name to raw JSON. Empty in single-player.
    public static final Map<String, String> CLIENT_SERVER_BLUEPRINTS = new LinkedHashMap<>();

    public final Map<String, String> blueprints;

    public GlintServerBlueprintsSyncPacket(Map<String, String> blueprints) {
        this.blueprints = blueprints;
    }

    public static void encode(GlintServerBlueprintsSyncPacket pkt, FriendlyByteBuf buf) {
        buf.writeVarInt(pkt.blueprints.size());
        for (Map.Entry<String, String> e : pkt.blueprints.entrySet()) {
            buf.writeUtf(e.getKey());
            buf.writeUtf(e.getValue(), MAX_JSON);
        }
    }

    public static GlintServerBlueprintsSyncPacket decode(FriendlyByteBuf buf) {
        // Cap the wire count; shared pool is bounded at 1024, so 4096 is ample headroom.
        int count = Math.max(0, Math.min(buf.readVarInt(), 4096));
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            String name = buf.readUtf();
            String json = buf.readUtf(MAX_JSON);
            map.put(name, json);
        }
        return new GlintServerBlueprintsSyncPacket(map);
    }

    // Moves on every change to the mirror, for the Import lists to rebuild on: a sync that swaps one blueprint for
    // another (a save after a delete) keeps the size the lists used to watch. Client thread only.
    private static int clientVersion;

    public static int clientVersion() { return clientVersion; }

    public static void handle(GlintServerBlueprintsSyncPacket pkt, Supplier<NetworkEvent.Context> ctx) {
        NetHandlers.work(ctx, () -> {
            CLIENT_SERVER_BLUEPRINTS.clear();
            CLIENT_SERVER_BLUEPRINTS.putAll(pkt.blueprints);
            clientVersion++;
        });
    }

    // On disconnect, so a later session can't read the previous server's data.
    public static void clearClient() {
        CLIENT_SERVER_BLUEPRINTS.clear();
        clientVersion++;
    }

    // Drop one entry ahead of the server's re-sync, for instant feedback on a delete.
    public static void forgetClient(String name) {
        if (CLIENT_SERVER_BLUEPRINTS.remove(name) != null) clientVersion++;
    }
}
