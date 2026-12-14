package net.tunamods.customglint.module.network;

import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.network.NetworkEvent;
import net.tunamods.customglint.module.blueprint.FoundTreasures;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Supplier;

public class GlintTreasuresSyncPacket {

    // Sanity cap; there are 12 treasure trims.
    private static final int MAX_NAMES = 256;
    private static final int MAX_NAME_LENGTH = 64;

    private final List<String> found;

    public GlintTreasuresSyncPacket(List<String> found) {
        this.found = found;
    }

    public static void encode(GlintTreasuresSyncPacket pkt, FriendlyByteBuf buf) {
        buf.writeVarInt(pkt.found.size());
        for (String name : pkt.found) buf.writeUtf(name, MAX_NAME_LENGTH);
    }

    public static GlintTreasuresSyncPacket decode(FriendlyByteBuf buf) {
        int count = buf.readVarInt();
        if (count < 0 || count > MAX_NAMES) throw new DecoderException("Bad treasure count: " + count);
        List<String> found = new ArrayList<>(count);
        for (int i = 0; i < count; i++) found.add(buf.readUtf(MAX_NAME_LENGTH));
        return new GlintTreasuresSyncPacket(found);
    }

    public static void handle(GlintTreasuresSyncPacket pkt, Supplier<NetworkEvent.Context> ctx) {
        NetHandlers.work(ctx, () -> FoundTreasures.setClientFound(new LinkedHashSet<>(pkt.found)));
    }
}
