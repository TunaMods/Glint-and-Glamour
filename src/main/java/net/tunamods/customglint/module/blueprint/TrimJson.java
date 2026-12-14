package net.tunamods.customglint.module.blueprint;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;

import javax.annotation.Nullable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A saved trim file parsed: the format the Glint Table and the wand editor write to
 * {@code config/glint-and-glamour/trims/} and the built-in trims ship in. Server-safe.
 */
public record TrimJson(CustomGlint.Layer[] layers, boolean glowing, int[] glowColors, String displayName,
                       int nameRgb) {

    // nameRgb when the file sets no name colour.
    public static final int NO_NAME_COLOR = -1;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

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
                    // A file edited by hand can hold any number; the packets clamp the same way.
                    layers.add(new CustomGlint.Layer(design, colors, speed, interp, pscale, sim, scroll, offset).sanitized());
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

    /** The file text for a trim: what {@link #parse} reads back. {@code name} is the blueprint's own name
     *  (null to leave it out), {@code displayName} and {@code nameRgb} the trim's custom hover name and its
     *  color ("" and {@link #NO_NAME_COLOR} for none). Chromatic seeds are not written, so every import of a
     *  file rolls its own.
     *  The one writer for the wand editor's Save Design, the Glint Table's save and {@code /glint export}. */
    public static String toJson(@Nullable String name, CustomGlint.Layer[] layers, boolean glowing, int[] glowColors,
                                String displayName, int nameRgb) {
        JsonObject root = new JsonObject();
        if (name != null) root.addProperty("name", name);
        root.addProperty("glowing", glowing);
        if (glowColors.length > 0) root.add("glowColors", hexArray(glowColors));
        if (!displayName.isEmpty()) {
            root.addProperty("displayName", displayName);
            if (nameRgb != NO_NAME_COLOR) root.addProperty("nameColor", String.format(Locale.ROOT, "0x%06X", nameRgb & 0xFFFFFF));
        }
        JsonArray layersArray = new JsonArray();
        for (CustomGlint.Layer layer : layers) {
            JsonObject lo = new JsonObject();
            lo.addProperty("design", layer.design().toString());
            lo.add("colors", hexArray(layer.colors()));
            lo.addProperty("speed", layer.speed());
            lo.addProperty("interpolate", layer.interpolate());
            lo.addProperty("patternScale", layer.patternScale());
            lo.addProperty("simultaneous", layer.simultaneous());
            lo.addProperty("scroll", layer.scrollDir());
            lo.addProperty("offset", layer.scrollOffset());
            layersArray.add(lo);
        }
        root.add("layers", layersArray);
        return GSON.toJson(root);
    }

    public static String toJson(@Nullable String name, CustomGlint.Layer[] layers, ItemStack stack) {
        String displayName = "";
        int nameRgb = NO_NAME_COLOR;
        if (stack.has(DataComponents.CUSTOM_NAME)) {
            Component hover = stack.getHoverName();
            displayName = hover.getString();
            TextColor color = hover.getStyle().getColor();
            if (color != null) nameRgb = color.getValue() & 0xFFFFFF;
        }
        return toJson(name, layers, CustomGlint.isGlowing(stack), CustomGlint.getGlowColors(stack), displayName, nameRgb);
    }

    private static JsonArray hexArray(int[] colors) {
        JsonArray out = new JsonArray();
        for (int c : colors) out.add(String.format(Locale.ROOT, "0x%08X", c));
        return out;
    }

    // NO_NAME_COLOR when unset or unreadable.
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
