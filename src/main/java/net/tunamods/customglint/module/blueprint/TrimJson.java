package net.tunamods.customglint.module.blueprint;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.resources.ResourceLocation;
import net.tunamods.customglint.common.CustomGlint;

import javax.annotation.Nullable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * A saved trim file parsed: the format the Glint Table and the wand editor write to
 * {@code config/glint-and-glamour/trims/} and the built-in trims ship in. Server-safe.
 */
public record TrimJson(CustomGlint.Layer[] layers, boolean glowing, int[] glowColors, String displayName,
                       int nameRgb) {

    // nameRgb when the file sets no name colour.
    public static final int NO_NAME_COLOR = -1;

    // Null on malformed JSON. Layers past maxLayers are dropped, and a file with no layers parses to an empty
    // array so each caller decides what an empty trim means.
    @Nullable
    public static TrimJson parse(String json, int maxLayers) {
        try {
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();

            List<CustomGlint.Layer> layers = new ArrayList<>();
            if (obj.has("layers")) {
                JsonArray arr = obj.getAsJsonArray("layers");
                for (int i = 0; i < Math.min(arr.size(), maxLayers); i++) {
                    JsonObject lo = arr.get(i).getAsJsonObject();
                    // design and colors are required; a layer missing either is skipped, not the whole trim.
                    if (!lo.has("design") || !lo.has("colors")) continue;
                    ResourceLocation design = ResourceLocation.parse(lo.get("design").getAsString());
                    int[] colors = hexArray(lo.getAsJsonArray("colors"));
                    float speed = lo.has("speed") ? lo.get("speed").getAsFloat() : 1.0f;
                    boolean interp = !lo.has("interpolate") || lo.get("interpolate").getAsBoolean();
                    float pscale = lo.has("patternScale") ? lo.get("patternScale").getAsFloat() : 1.0f;
                    boolean sim = !lo.has("simultaneous") || lo.get("simultaneous").getAsBoolean();
                    int scroll = lo.has("scroll") ? lo.get("scroll").getAsInt() : CustomGlint.SCROLL_E;
                    float offset = lo.has("offset") ? lo.get("offset").getAsFloat() : 0.0f;
                    layers.add(new CustomGlint.Layer(design, colors, speed, interp, pscale, sim, scroll, offset));
                }
            }

            boolean glowing = obj.has("glowing") && obj.get("glowing").getAsBoolean();
            // Only table-saved trims carry manual glow colours; without them the glow follows layer 0.
            int[] glowColors = obj.has("glowColors") ? hexArray(obj.getAsJsonArray("glowColors")) : new int[0];
            String displayName = obj.has("displayName") ? obj.get("displayName").getAsString() : "";
            int nameRgb = obj.has("nameColor") ? hex(obj.get("nameColor")) & 0xFFFFFF : NO_NAME_COLOR;
            return new TrimJson(layers.toArray(new CustomGlint.Layer[0]), glowing, glowColors, displayName, nameRgb);
        } catch (Exception e) {
            return null;
        }
    }

    // For the Import list rows. NO_NAME_COLOR when unset or unreadable.
    public static int nameRgbOf(@Nullable String json) {
        if (json == null) return NO_NAME_COLOR;
        try {
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            return obj.has("nameColor") ? hex(obj.get("nameColor")) & 0xFFFFFF : NO_NAME_COLOR;
        } catch (Exception e) {
            return NO_NAME_COLOR;
        }
    }

    public static int nameRgbOf(Path file) {
        try {
            return nameRgbOf(Files.readString(file));
        } catch (Exception e) {
            return NO_NAME_COLOR;
        }
    }

    // Colours are written as "0xAARRGGBB" strings; parsed as long so a set alpha bit doesn't overflow.
    private static int hex(JsonElement e) {
        return (int) Long.parseLong(e.getAsString().replace("0x", ""), 16);
    }

    // Cut to the per-layer colour cap, the same cap every other decode path enforces.
    private static int[] hexArray(JsonArray arr) {
        int[] out = new int[Math.min(arr.size(), CustomGlint.MAX_COLORS_PER_LAYER)];
        for (int i = 0; i < out.length; i++) out[i] = hex(arr.get(i));
        return out;
    }
}
