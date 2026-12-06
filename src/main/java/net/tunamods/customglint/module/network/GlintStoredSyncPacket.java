package net.tunamods.customglint.module.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.tunamods.customglint.common.CustomGlint;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public record GlintStoredSyncPacket(List<String> designs) implements CustomPacketPayload {

    public static final Type<GlintStoredSyncPacket> TYPE =
            new Type<>(CustomGlint.res("glint_stored_sync"));

    public static final StreamCodec<FriendlyByteBuf, GlintStoredSyncPacket> STREAM_CODEC =
            StreamCodec.of(
                    (buf, pkt) -> {
                        buf.writeVarInt(pkt.designs.size());
                        for (String design : pkt.designs) buf.writeUtf(design);
                    },
                    buf -> {
                        int count = buf.readVarInt();
                        List<String> designs = new ArrayList<>(ModNetworking.syncListCapacity(count));
                        for (int i = 0; i < count; i++) designs.add(buf.readUtf());
                        return new GlintStoredSyncPacket(designs);
                    }
            );

    public static final Set<String> CLIENT_STORED = new HashSet<>();

    /** Drops the mirror on disconnect so a later session can't briefly read the previous server's set. */
    public static void clearClient() { CLIENT_STORED.clear(); }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void handle(GlintStoredSyncPacket pkt, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            CLIENT_STORED.clear();
            CLIENT_STORED.addAll(pkt.designs);
        });
    }
}
