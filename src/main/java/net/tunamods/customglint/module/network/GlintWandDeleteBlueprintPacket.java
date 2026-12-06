package net.tunamods.customglint.module.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;
import net.tunamods.customglint.module.blueprint.ServerBlueprints;
import net.tunamods.customglint.module.item.GlintWandItem;

import java.util.function.Supplier;

/** No op check: holding the wand is the gate, as on the save path. */
public class GlintWandDeleteBlueprintPacket {

    public final String name;

    public GlintWandDeleteBlueprintPacket(String name) {
        this.name = name;
    }

    public static void encode(GlintWandDeleteBlueprintPacket pkt, FriendlyByteBuf buf) {
        buf.writeUtf(pkt.name);
    }

    public static GlintWandDeleteBlueprintPacket decode(FriendlyByteBuf buf) {
        return new GlintWandDeleteBlueprintPacket(buf.readUtf());
    }

    public static void handle(GlintWandDeleteBlueprintPacket pkt, Supplier<NetworkEvent.Context> ctx) {
        NetHandlers.withSender(ctx, sp -> {
            if (!GlintWandItem.isHeld(sp)) return;
            ServerBlueprints.delete(pkt.name);
            ServerBlueprints.syncToOffThread(sp);
        });
    }
}
