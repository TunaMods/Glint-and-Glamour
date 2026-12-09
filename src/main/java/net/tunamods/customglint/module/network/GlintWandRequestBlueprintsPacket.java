package net.tunamods.customglint.module.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.blueprint.ServerBlueprints;

/** The wand has no server-side menu to hang an on-open sync from, as the Glint Table does, so it asks. */
public record GlintWandRequestBlueprintsPacket() implements CustomPacketPayload {

    public static final Type<GlintWandRequestBlueprintsPacket> TYPE =
            new Type<>(CustomGlint.res("glint_wand_request_blueprints"));

    public static final StreamCodec<FriendlyByteBuf, GlintWandRequestBlueprintsPacket> STREAM_CODEC =
            StreamCodec.unit(new GlintWandRequestBlueprintsPacket());

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void handle(GlintWandRequestBlueprintsPacket pkt, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            // Nothing gates this request, so it is rate-limited: the answer is every shared blueprint in one packet.
            if (ctx.player() instanceof ServerPlayer sp && ServerBlueprints.mayRequest(sp)) ServerBlueprints.syncTo(sp);
        });
    }
}
