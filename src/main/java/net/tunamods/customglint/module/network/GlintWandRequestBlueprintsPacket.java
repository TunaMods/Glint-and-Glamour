package net.tunamods.customglint.module.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;
import net.tunamods.customglint.module.blueprint.ServerBlueprints;

import java.util.function.Supplier;

/** The wand has no server-side menu to hang an on-open sync from, so its Import list asks for the pool. */
public class GlintWandRequestBlueprintsPacket {

    public static void encode(GlintWandRequestBlueprintsPacket pkt, FriendlyByteBuf buf) {}

    public static GlintWandRequestBlueprintsPacket decode(FriendlyByteBuf buf) {
        return new GlintWandRequestBlueprintsPacket();
    }

    public static void handle(GlintWandRequestBlueprintsPacket pkt, Supplier<NetworkEvent.Context> ctx) {
        // Nothing gates this request, so it is rate-limited: the answer is every shared blueprint in one packet.
        NetHandlers.withSender(ctx, sp -> {
            if (ServerBlueprints.mayRequest(sp)) ServerBlueprints.syncToOffThread(sp);
        });
    }
}
