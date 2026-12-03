package net.tunamods.customglint.module.network;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;
import net.tunamods.customglint.module.blueprint.ServerBlueprints;
import net.tunamods.customglint.module.item.GlintWandItem;

import java.util.function.Supplier;

/** No op check: holding the wand is the gate, as on the delete path. */
public class GlintWandSaveBlueprintPacket {

    private static final int MAX_JSON = ServerBlueprints.MAX_BLUEPRINT_BYTES;

    public final String baseName;
    public final String json;

    public GlintWandSaveBlueprintPacket(String baseName, String json) {
        this.baseName = baseName;
        this.json = json;
    }

    public static void encode(GlintWandSaveBlueprintPacket pkt, FriendlyByteBuf buf) {
        buf.writeUtf(pkt.baseName);
        buf.writeUtf(pkt.json, MAX_JSON);
    }

    public static GlintWandSaveBlueprintPacket decode(FriendlyByteBuf buf) {
        return new GlintWandSaveBlueprintPacket(buf.readUtf(), buf.readUtf(MAX_JSON));
    }

    public static void handle(GlintWandSaveBlueprintPacket pkt, Supplier<NetworkEvent.Context> ctx) {
        NetHandlers.withSender(ctx, sp -> {
            // Holding a wand is the only gate, so enforce it server-side.
            if (!GlintWandItem.isHeld(sp)) return;
            if (pkt.json == null || pkt.json.length() > MAX_JSON) return;
            if (ServerBlueprints.count() >= ServerBlueprints.MAX_BLUEPRINTS) return;
            // Validate + normalize the (untrusted) JSON: only a well-formed object carrying at least one
            // layer is written, and it is re-serialized so nothing but clean JSON lands on disk.
            String clean;
            try {
                JsonObject obj = JsonParser.parseString(pkt.json).getAsJsonObject();
                if (!obj.has("layers") || obj.getAsJsonArray("layers").isEmpty()) return;
                Gson gson = new GsonBuilder().setPrettyPrinting().create();
                clean = gson.toJson(obj);
            } catch (Exception e) {
                return; // malformed: ignore
            }
            ServerBlueprints.saveUnique(pkt.baseName, clean);
            ServerBlueprints.syncTo(sp);
        });
    }
}
