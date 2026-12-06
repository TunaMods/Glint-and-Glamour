package net.tunamods.customglint.module.network;

import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.tunamods.customglint.common.CustomGlint;

import java.util.ArrayList;
import java.util.List;

public record GlintPrintedSyncPacket(List<ItemStack> trims) implements CustomPacketPayload {

    public static final Type<GlintPrintedSyncPacket> TYPE =
            new Type<>(CustomGlint.res("glint_printed_sync"));

    public static final StreamCodec<RegistryFriendlyByteBuf, GlintPrintedSyncPacket> STREAM_CODEC =
            StreamCodec.of(
                    (buf, pkt) -> {
                        buf.writeVarInt(pkt.trims.size());
                        for (ItemStack s : pkt.trims) ItemStack.OPTIONAL_STREAM_CODEC.encode(buf, s);
                    },
                    buf -> {
                        int count = buf.readVarInt();
                        List<ItemStack> trims = new ArrayList<>(ModNetworking.syncListCapacity(count));
                        for (int i = 0; i < count; i++) {
                            ItemStack s = ItemStack.OPTIONAL_STREAM_CODEC.decode(buf);
                            if (!s.isEmpty()) trims.add(s);
                        }
                        return new GlintPrintedSyncPacket(trims);
                    }
            );

    public static final List<ItemStack> CLIENT_PRINTED = new ArrayList<>();

    /** Drops the mirror on disconnect so a later session can't briefly read the previous server's library. */
    public static void clearClient() { CLIENT_PRINTED.clear(); }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void handle(GlintPrintedSyncPacket pkt, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            CLIENT_PRINTED.clear();
            CLIENT_PRINTED.addAll(pkt.trims);
        });
    }
}
