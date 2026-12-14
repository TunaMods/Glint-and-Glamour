package net.tunamods.customglint.module.network;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.network.NetworkEvent;

public class GlintPrintedSyncPacket {

    public static final List<ItemStack> CLIENT_PRINTED = new ArrayList<>();

    public final List<ItemStack> trims;

    public GlintPrintedSyncPacket(List<ItemStack> trims) {
        this.trims = trims;
    }

    public static void encode(GlintPrintedSyncPacket pkt, FriendlyByteBuf buf) {
        buf.writeVarInt(pkt.trims.size());
        for (ItemStack s : pkt.trims) buf.writeItem(s);
    }

    public static GlintPrintedSyncPacket decode(FriendlyByteBuf buf) {
        // Cap the wire count (the real set is at most 128).
        int count = Math.max(0, Math.min(buf.readVarInt(), 1024));
        List<ItemStack> trims = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            ItemStack s = buf.readItem();
            if (!s.isEmpty()) trims.add(s);
        }
        return new GlintPrintedSyncPacket(trims);
    }

    public static void handle(GlintPrintedSyncPacket pkt, Supplier<NetworkEvent.Context> ctx) {
        NetHandlers.work(ctx, () -> {
            CLIENT_PRINTED.clear();
            CLIENT_PRINTED.addAll(pkt.trims);
        });
    }

    // On disconnect, so a later session can't read the previous server's data.
    public static void clearClient() { CLIENT_PRINTED.clear(); }
}
