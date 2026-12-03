package net.tunamods.customglint.module.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;
import net.tunamods.customglint.module.menu.GlintTableMenu;

import java.util.function.Supplier;

public class GlintDeleteServerBlueprintPacket {

    public final String name;

    public GlintDeleteServerBlueprintPacket(String name) {
        this.name = name;
    }

    public static void encode(GlintDeleteServerBlueprintPacket pkt, FriendlyByteBuf buf) {
        buf.writeUtf(pkt.name);
    }

    public static GlintDeleteServerBlueprintPacket decode(FriendlyByteBuf buf) {
        return new GlintDeleteServerBlueprintPacket(buf.readUtf());
    }

    public static void handle(GlintDeleteServerBlueprintPacket pkt, Supplier<NetworkEvent.Context> ctx) {
        NetHandlers.withTableMenu(ctx, (sp, m) -> m.deleteServerBlueprint(sp, pkt.name));
    }
}
