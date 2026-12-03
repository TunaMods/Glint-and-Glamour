package net.tunamods.customglint.module.network;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.network.NetworkEvent;

public class GlintStoredSyncPacket {

    public static final Set<String> CLIENT_STORED = new HashSet<>();

    public final List<String> designs;

    public GlintStoredSyncPacket(List<String> designs) {
        this.designs = designs;
    }

    public static void encode(GlintStoredSyncPacket pkt, FriendlyByteBuf buf) {
        buf.writeVarInt(pkt.designs.size());
        for (String design : pkt.designs) buf.writeUtf(design);
    }

    public static GlintStoredSyncPacket decode(FriendlyByteBuf buf) {
        // Cap the wire count (the real set is at most 128).
        int count = Math.max(0, Math.min(buf.readVarInt(), 1024));
        List<String> designs = new ArrayList<>(count);
        for (int i = 0; i < count; i++) designs.add(buf.readUtf());
        return new GlintStoredSyncPacket(designs);
    }

    public static void handle(GlintStoredSyncPacket pkt, Supplier<NetworkEvent.Context> ctx) {
        NetHandlers.work(ctx, () -> {
            CLIENT_STORED.clear();
            CLIENT_STORED.addAll(pkt.designs);
        });
    }

    // On disconnect, so a later session can't read the previous server's data.
    public static void clearClient() { CLIENT_STORED.clear(); }
}
