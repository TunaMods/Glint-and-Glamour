package net.tunamods.customglint.module.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;
import net.tunamods.customglint.module.menu.GlintTableMenu;

import java.util.function.Supplier;

public class GlintDepositPacket {

    public static void encode(GlintDepositPacket pkt, FriendlyByteBuf buf) {}

    public static GlintDepositPacket decode(FriendlyByteBuf buf) {
        return new GlintDepositPacket();
    }

    public static void handle(GlintDepositPacket pkt, Supplier<NetworkEvent.Context> ctx) {
        NetHandlers.withTableMenu(ctx, (sp, m) -> m.depositCarried());
    }
}
