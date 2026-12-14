package net.tunamods.customglint.module.network;

import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.blueprint.FoundTreasures;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/** S→C: the treasure trims this player has found, for the Glint Guide's treasure log. */
public record GlintTreasuresSyncPacket(List<String> found) implements CustomPacketPayload {

    private static final int MAX_NAMES = 256;
    private static final int MAX_NAME_LENGTH = 64;

    public static final Type<GlintTreasuresSyncPacket> TYPE = new Type<>(CustomGlint.res("glint_treasures_sync"));

    public static final StreamCodec<FriendlyByteBuf, GlintTreasuresSyncPacket> STREAM_CODEC = StreamCodec.of(
            (buf, pkt) -> {
                buf.writeVarInt(pkt.found.size());
                for (String name : pkt.found) buf.writeUtf(name, MAX_NAME_LENGTH);
            },
            buf -> {
                int count = buf.readVarInt();
                if (count < 0 || count > MAX_NAMES) throw new DecoderException("Bad treasure count: " + count);
                List<String> found = new ArrayList<>(count);
                for (int i = 0; i < count; i++) found.add(buf.readUtf(MAX_NAME_LENGTH));
                return new GlintTreasuresSyncPacket(found);
            });

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void handle(GlintTreasuresSyncPacket pkt, IPayloadContext ctx) {
        ctx.enqueueWork(() -> FoundTreasures.setClientFound(new LinkedHashSet<>(pkt.found)));
    }
}
