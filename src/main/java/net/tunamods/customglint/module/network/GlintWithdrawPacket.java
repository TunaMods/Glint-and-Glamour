package net.tunamods.customglint.module.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;
import net.tunamods.customglint.module.menu.GlintTableMenu;

import java.util.function.Supplier;

public class GlintWithdrawPacket {

    public final int index;

    public GlintWithdrawPacket(int index) {
        this.index = index;
    }

    public static void encode(GlintWithdrawPacket pkt, FriendlyByteBuf buf) {
        buf.writeVarInt(pkt.index);
    }

    public static GlintWithdrawPacket decode(FriendlyByteBuf buf) {
        return new GlintWithdrawPacket(buf.readVarInt());
    }

    public static void handle(GlintWithdrawPacket pkt, Supplier<NetworkEvent.Context> ctx) {
        NetHandlers.withTableMenu(ctx, (sp, m) -> m.withdrawPrinted(pkt.index));
    }
}
