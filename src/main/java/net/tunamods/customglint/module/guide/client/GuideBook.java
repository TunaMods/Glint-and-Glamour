package net.tunamods.customglint.module.guide.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.blueprint.BuiltinTrims;
import net.tunamods.customglint.module.blueprint.TrimJson;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.GlowTrimItem;
import net.tunamods.customglint.module.item.ModItems;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The Glint Guide's content, read from {@code assets/customglint/guide/glint_guide.json}, so a resource pack can
 * rewrite it. Client-only.
 */
public final class GuideBook {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Identifier FILE = CustomGlint.res("guide/glint_guide.json");

    public record Book(String title, String subtitle, String intro, List<Category> categories) {}
    public record Category(String name, String description, List<ItemStack> icon, List<Entry> entries) {}
    public record Entry(String name, List<ItemStack> icon, List<Page> pages) {}

    // Every page has an optional title and text; the rest is what each kind draws above the text.
    public sealed interface Page permits TextPage, SpotlightPage, CraftingPage, SmithingPage, SmeltingPage,
            BlockPage, EntityPage, ImagePage {
        @Nullable String title();
        String text();
    }
    public record TextPage(@Nullable String title, String text) implements Page {}
    public record SpotlightPage(@Nullable String title, String text, List<ItemStack> items) implements Page {}
    // grid holds 9 cells, row by row; an empty list is an empty slot.
    public record CraftingPage(@Nullable String title, String text, List<List<ItemStack>> grid, List<ItemStack> result,
                               boolean shapeless) implements Page {}
    public record SmithingPage(@Nullable String title, String text, List<ItemStack> template, List<ItemStack> base,
                               List<ItemStack> addition, List<ItemStack> result) implements Page {}
    public record SmeltingPage(@Nullable String title, String text, List<ItemStack> input, List<ItemStack> result)
            implements Page {}
    // block is shown through its item, turning; a block with no item shows nothing.
    public record BlockPage(@Nullable String title, String text, Block block) implements Page {}
    public record EntityPage(@Nullable String title, String text, EntityType<?> entity,
                             @Nullable CustomGlint.Layer[] glint) implements Page {}
    public record ImagePage(@Nullable String title, String text, Identifier image, int width, int height)
            implements Page {}

    private GuideBook() {}

    // Read fresh on every open; the file is small and this keeps resource-pack edits live.
    @Nullable
    public static Book load() {
        try {
            var resource = Minecraft.getInstance().getResourceManager().getResource(FILE);
            if (resource.isEmpty()) {
                LOGGER.warn("Glint Guide content {} is missing", FILE);
                return null;
            }
            try (Reader reader = new InputStreamReader(resource.get().open(), StandardCharsets.UTF_8)) {
                return book(JsonParser.parseReader(reader).getAsJsonObject());
            }
        } catch (Exception e) {
            LOGGER.error("Could not read the Glint Guide content {}", FILE, e);
            return null;
        }
    }

    //region Book structure
    private static Book book(JsonObject o) {
        List<Category> categories = new ArrayList<>();
        for (JsonElement c : o.getAsJsonArray("categories")) categories.add(category(c.getAsJsonObject()));
        return new Book(str(o, "title", ""), str(o, "subtitle", ""), str(o, "intro", ""), List.copyOf(categories));
    }

    private static Category category(JsonObject o) {
        List<Entry> entries = new ArrayList<>();
        for (JsonElement e : o.getAsJsonArray("entries")) entries.add(entry(e.getAsJsonObject()));
        return new Category(str(o, "name", ""), str(o, "description", ""), stacks(o.get("icon")), List.copyOf(entries));
    }

    private static Entry entry(JsonObject o) {
        List<Page> pages = new ArrayList<>();
        for (JsonElement p : o.getAsJsonArray("pages")) {
            try {
                pages.add(page(p.getAsJsonObject()));
            } catch (Exception ex) {
                LOGGER.warn("Skipping a Glint Guide page in '{}': {}", str(o, "name", "?"), ex.toString());
            }
        }
        return new Entry(str(o, "name", ""), stacks(o.get("icon")), List.copyOf(pages));
    }

    private static Page page(JsonObject o) {
        String title = o.has("title") ? o.get("title").getAsString() : null;
        String text = str(o, "text", "");
        return switch (str(o, "type", "text")) {
            case "spotlight" -> new SpotlightPage(title, text, stacks(o.get("items")));
            case "crafting" -> crafting(o, title, text);
            case "smithing" -> new SmithingPage(title, text, stacks(o.get("template")), stacks(o.get("base")),
                    stacks(o.get("addition")), stacks(o.get("result")));
            case "smelting" -> new SmeltingPage(title, text, stacks(o.get("input")), stacks(o.get("result")));
            case "block" -> new BlockPage(title, text,
                    BuiltInRegistries.BLOCK.getOptional(id(o.get("block").getAsString())).orElse(Blocks.AIR));
            case "entity" -> new EntityPage(title, text,
                    BuiltInRegistries.ENTITY_TYPE.getOptional(id(o.get("entity").getAsString())).orElse(EntityTypes.PIG),
                    layers(o));
            case "image" -> new ImagePage(title, text, Identifier.parse(o.get("image").getAsString()),
                    o.get("width").getAsInt(), o.get("height").getAsInt());
            default -> new TextPage(title, text);
        };
    }

    // "pattern" is three rows of up to three keys, each key a stack or list of stacks in "key"; a space is empty.
    private static CraftingPage crafting(JsonObject o, @Nullable String title, String text) {
        JsonArray rows = o.getAsJsonArray("pattern");
        JsonObject key = o.getAsJsonObject("key");
        List<List<ItemStack>> grid = new ArrayList<>();
        for (int r = 0; r < 3; r++) {
            String row = r < rows.size() ? rows.get(r).getAsString() : "";
            for (int c = 0; c < 3; c++) {
                char k = c < row.length() ? row.charAt(c) : ' ';
                grid.add(k == ' ' ? List.of() : stacks(key.get(String.valueOf(k))));
            }
        }
        return new CraftingPage(title, text, List.copyOf(grid), stacks(o.get("result")),
                o.has("shapeless") && o.get("shapeless").getAsBoolean());
    }
    //endregion

    //region Item stacks
    // A stack spec is an item id, an object (below) or an array of either, which the page cycles through.
    public static List<ItemStack> stacks(@Nullable JsonElement e) {
        List<ItemStack> out = new ArrayList<>();
        if (e == null || e.isJsonNull()) return out;
        if (e.isJsonArray()) {
            for (JsonElement el : e.getAsJsonArray()) out.addAll(stacks(el));
        } else {
            ItemStack s = stack(e);
            if (!s.isEmpty()) out.add(s);
        }
        return List.copyOf(out);
    }

    // Object fields: item, count, components (SNBT, as in /give's brackets), trim {design, colors, glowing, speed,
    // scale}, builtin (a built-in trim's name), glint (one layer, as in layer()), layers (an array of those), glow
    // (outline colors).
    private static ItemStack stack(JsonElement e) {
        if (e.isJsonPrimitive()) return new ItemStack(item(e.getAsString()));
        JsonObject o = e.getAsJsonObject();
        Item item = item(str(o, "item", "minecraft:air"));
        ItemStack s = new ItemStack(item, o.has("count") ? o.get("count").getAsInt() : 1);
        if (o.has("components")) components(s, o.get("components").getAsString());
        if (o.has("builtin")) s = builtin(s, o.get("builtin").getAsString());
        if (o.has("trim") && item == ModItems.GLINT_TRIM.get()) trim(s, o.getAsJsonObject("trim"));
        if (o.has("glint")) CustomGlint.write(s, new CustomGlint.Layer[]{ layer(o.getAsJsonObject("glint")) });
        if (o.has("layers")) {
            JsonArray a = o.getAsJsonArray("layers");
            CustomGlint.Layer[] layers = new CustomGlint.Layer[a.size()];
            for (int i = 0; i < layers.length; i++) layers[i] = layer(a.get(i).getAsJsonObject());
            CustomGlint.write(s, layers);
        }
        if (o.has("glow")) {
            int[] glow = colors(o.get("glow"));
            if (item == ModItems.GLOW_TRIM.get()) for (int c : glow) GlowTrimItem.addColor(s, c);
            else CustomGlint.setGlowColors(s, glow);
        }
        return s;
    }

    // Item stacks hold components rather than NBT here, so a stack's extra data is a component patch in SNBT:
    // {"minecraft:custom_name": "Hi"}. Read against the level's registries when one is loaded.
    private static void components(ItemStack s, String snbt) {
        try {
            var level = Minecraft.getInstance().level;
            var ops = level != null ? level.registryAccess().createSerializationContext(NbtOps.INSTANCE) : NbtOps.INSTANCE;
            DataComponentPatch.CODEC.parse(ops, TagParser.parseCompoundFully(snbt)).resultOrPartial(
                    err -> LOGGER.warn("Bad components in a Glint Guide stack: {}", err)).ifPresent(s::applyComponents);
        } catch (Exception ex) {
            LOGGER.warn("Bad components in a Glint Guide stack: {}", ex.toString());
        }
    }

    private static ItemStack builtin(ItemStack s, String name) {
        BuiltinTrims.Entry entry = BuiltinTrims.get(name);
        if (entry == null) return s;
        TrimJson t = entry.trim();
        if (s.is(ModItems.GLINT_TRIM.get())) {
            return GlintTrimItem.finishedTrim(t.layers(), t.glowing(), t.glowColors(), t.displayName(),
                    t.nameRgb() == TrimJson.NO_NAME_COLOR ? 0xFFFFFF : t.nameRgb());
        }
        CustomGlint.write(s, t.layers());
        if (t.glowing()) CustomGlint.setGlowing(s, true);
        if (t.glowColors().length > 0) CustomGlint.setGlowColors(s, t.glowColors());
        return s;
    }

    private static void trim(ItemStack s, JsonObject t) {
        GlintTrimItem.setPattern(s, CustomGlint.designFromName(str(t, "design", "vanilla")));
        for (int c : colors(t.get("colors"))) GlintTrimItem.addColor(s, c);
        if (t.has("speed")) GlintTrimItem.setSpeed(s, num(t, "speed", 1.0f));
        if (t.has("scale")) GlintTrimItem.setScale(s, num(t, "scale", 1.0f));
        if (t.has("glowing") && t.get("glowing").getAsBoolean()) GlintTrimItem.setGlowing(s, true);
    }

    @Nullable
    private static CustomGlint.Layer[] layers(JsonObject o) {
        if (o.has("builtin")) {
            BuiltinTrims.Entry entry = BuiltinTrims.get(o.get("builtin").getAsString());
            return entry == null ? null : entry.trim().layers();
        }
        return o.has("glint") ? new CustomGlint.Layer[]{ layer(o.getAsJsonObject("glint")) } : null;
    }

    // {design, colors, speed, scale, simultaneous}
    private static CustomGlint.Layer layer(JsonObject g) {
        return new CustomGlint.Layer(CustomGlint.designFromName(str(g, "design", "vanilla")), colors(g.get("colors")),
                num(g, "speed", 1.0f), true, num(g, "scale", 1.0f),
                !g.has("simultaneous") || g.get("simultaneous").getAsBoolean(), CustomGlint.SCROLL_E, 0.0f);
    }

    // A dye name (the colors dyeing a trim gives) or #RRGGBB.
    private static int[] colors(@Nullable JsonElement e) {
        if (e == null) return new int[0];
        JsonArray a = e.getAsJsonArray();
        int[] out = new int[a.size()];
        for (int i = 0; i < out.length; i++) {
            String name = a.get(i).getAsString();
            DyeColor dye = DyeColor.byName(name, null);
            out[i] = dye != null ? GlintTrimItem.DYE_COLORS[dye.getId()] : CustomGlint.color(name);
        }
        return out;
    }

    private static Item item(String id) {
        return BuiltInRegistries.ITEM.getOptional(id(id)).orElse(Items.BARRIER);
    }

    private static Identifier id(String s) {
        Identifier id = Identifier.tryParse(s);
        return id != null ? id : Identifier.withDefaultNamespace("air");
    }
    //endregion

    private static String str(JsonObject o, String key, String fallback) {
        return o.has(key) ? o.get(key).getAsString() : fallback;
    }

    private static float num(JsonObject o, String key, float fallback) {
        return o.has(key) ? o.get(key).getAsFloat() : fallback;
    }
}
