package net.tunamods.customglint.module.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;
import net.tunamods.customglint.module.menu.GlintTableMenu;

import java.util.function.Supplier;

public class GlintGiveDesignPacket {

    public final String design;

    public GlintGiveDesignPacket(String design) {
        this.design = design;
    }

    public static void encode(GlintGiveDesignPacket pkt, FriendlyByteBuf buf) {
        buf.writeUtf(pkt.design);
    }

    public static GlintGiveDesignPacket decode(FriendlyByteBuf buf) {
        return new GlintGiveDesignPacket(buf.readUtf());
    }

    public static void handle(GlintGiveDesignPacket pkt, Supplier<NetworkEvent.Context> ctx) {
        NetHandlers.withTableMenu(ctx, (sp, m) -> m.giveDesignCopy(pkt.design));
    }
}
