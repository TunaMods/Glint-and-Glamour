package net.tunamods.customglint.module.network;

import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;
import net.tunamods.customglint.module.menu.GlintTableMenu;

import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

final class NetHandlers {
    private NetHandlers() {}

    static void work(Supplier<NetworkEvent.Context> ctx, Runnable action) {
        ctx.get().enqueueWork(action);
        ctx.get().setPacketHandled(true);
    }

    static void withSender(Supplier<NetworkEvent.Context> ctx, Consumer<ServerPlayer> action) {
        work(ctx, () -> {
            ServerPlayer sp = ctx.get().getSender();
            if (sp != null) action.accept(sp);
        });
    }

    static void withTableMenu(Supplier<NetworkEvent.Context> ctx, BiConsumer<ServerPlayer, GlintTableMenu> action) {
        work(ctx, () -> {
            ServerPlayer sp = ctx.get().getSender();
            if (sp != null && sp.containerMenu instanceof GlintTableMenu m) action.accept(sp, m);
        });
    }
}
