package net.tunamods.customglint.module.network;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.blueprint.ServerBlueprints;
import net.tunamods.customglint.module.item.GlintWandItem;

/** Anyone holding the wand may save: the wand is the gate, so there is no op check, as on the delete path. */
public record GlintWandSaveBlueprintPacket(String baseName, String json) implements CustomPacketPayload {

    public static final Type<GlintWandSaveBlueprintPacket> TYPE =
            new Type<>(CustomGlint.res("glint_wand_save_blueprint"));

    private static final int MAX_JSON = ServerBlueprints.MAX_BLUEPRINT_BYTES;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static final StreamCodec<FriendlyByteBuf, GlintWandSaveBlueprintPacket> STREAM_CODEC = StreamCodec.of(
            (buf, pkt) -> { buf.writeUtf(pkt.baseName); buf.writeUtf(pkt.json, MAX_JSON); },
            buf -> new GlintWandSaveBlueprintPacket(buf.readUtf(), buf.readUtf(MAX_JSON)));

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void handle(GlintWandSaveBlueprintPacket pkt, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            if (!GlintWandItem.isHeldBy(sp)) return;
            if (pkt.json == null || pkt.json.length() > MAX_JSON) return;
            if (ServerBlueprints.count() >= ServerBlueprints.MAX_BLUEPRINTS) return;
            // Re-serialized, so nothing but clean JSON lands on disk.
            String clean;
            try {
                JsonObject obj = JsonParser.parseString(pkt.json).getAsJsonObject();
                if (!obj.has("layers") || obj.getAsJsonArray("layers").isEmpty()) return;
                clean = GSON.toJson(obj);
            } catch (Exception e) {
                return;
            }
            // Pretty printing can grow it past the cap, and the folder read skips a file that big.
            if (clean.length() > MAX_JSON) return;
            ServerBlueprints.saveUnique(pkt.baseName, clean);
            ServerBlueprints.syncTo(sp);
        });
    }
}
