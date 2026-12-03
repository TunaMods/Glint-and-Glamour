package net.tunamods.customglint.module.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;
import net.tunamods.customglint.module.menu.GlintTableMenu;

import java.util.function.Supplier;

public class GlintDeletePrintedPacket {

    public final int index;

    public GlintDeletePrintedPacket(int index) {
        this.index = index;
    }

    public static void encode(GlintDeletePrintedPacket pkt, FriendlyByteBuf buf) {
        buf.writeVarInt(pkt.index);
    }

    public static GlintDeletePrintedPacket decode(FriendlyByteBuf buf) {
        return new GlintDeletePrintedPacket(buf.readVarInt());
    }

    public static void handle(GlintDeletePrintedPacket pkt, Supplier<NetworkEvent.Context> ctx) {
        NetHandlers.withTableMenu(ctx, (sp, m) -> m.deletePrinted(pkt.index));
    }
}
