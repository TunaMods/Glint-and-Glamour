package net.tunamods.customglint.module.guide.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;
import net.minecraft.advancements.AdvancementType;
import net.minecraft.client.Minecraft;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.CustomModelData;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.armortrim.ArmorTrim;
import net.minecraft.world.item.armortrim.TrimMaterial;
import net.minecraft.world.item.armortrim.TrimPattern;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.fml.ModList;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.module.blueprint.BuiltinTrims;
import net.tunamods.customglint.module.blueprint.FoundTreasures;
import net.tunamods.customglint.module.blueprint.TrimJson;
import net.tunamods.customglint.module.compat.epicknights.EpicKnightsDecorations;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.GlowTrimItem;
import net.tunamods.customglint.module.item.ModItems;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The Glint Guide's content, read from {@code assets/customglint/guide/glint_guide.json}, so a resource pack can
 * rewrite it. Client-only.
 */
public final class GuideBook {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final ResourceLocation FILE = CustomGlint.res("guide/glint_guide.json");

    public record Book(String title, String subtitle, String intro, List<Category> categories) {}
    public record Category(String name, String description, List<ItemStack> icon, List<Entry> entries) {}
    public record Entry(String name, List<ItemStack> icon, List<Page> pages) {}

    // Every page has an optional title and text; the rest is what each kind draws above the text.
    public sealed interface Page permits TextPage, SpotlightPage, CraftingPage, SmithingPage, SmeltingPage,
            BlockPage, EntityPage, ImagePage, AdvancementsPage, CollectionPage {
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
    public record BlockPage(@Nullable String title, String text, BlockState block) implements Page {}
    // A glints or equipment list longer than one steps on the slots' clock, every list on the page together.
    public record EntityPage(@Nullable String title, String text, EntityType<?> entity,
                             List<CustomGlint.Layer[]> glints, Map<EquipmentSlot, List<ItemStack>> equipment)
            implements Page {}
    public record ImagePage(@Nullable String title, String text, ResourceLocation image, int width, int height)
            implements Page {}
    // One row per advancement. icon and frame stand in until the server has sent the advancement itself, which it
    // only does once the player is close to it in the tree.
    public record AdvancementsPage(@Nullable String title, String text, List<AdvancementRow> rows) implements Page {}
    public record AdvancementRow(ResourceLocation id, List<ItemStack> icon, AdvancementType frame) {}
    // A grid of trims to collect, each as found (its glint and glow) and as a ghost (neither), the screen picking one
    // by whether the player has it: the treasure trims they've found (FoundTreasures), or the base designs in their
    // Glint Table collection. cells is this page's share when the grid runs over pages; all is the whole set, for
    // the count under it.
    public enum Collection { TREASURES, DESIGNS }
    public record CollectionPage(@Nullable String title, String text, Collection collection, List<CollectionCell> cells,
                                 List<CollectionCell> all) implements Page {}
    // key: the treasure trim's name, or the design's name as the collection stores it
    public record CollectionCell(String key, ItemStack found, ItemStack ghost) {}

    private GuideBook() {}

    // Kept after the first open, since parsing rebuilds every stack on its pages. A resource reload drops it, so a
    // pack's edit still shows. The pages never change a stack they hold, so one set serves every open.
    @Nullable private static Book cached;

    static { CustomGlintRenderer.additionalReloadCleanup.add(GuideBook::clearCache); }

    // Also on logout: armor trim stacks hold holders from the world's registries.
    public static void clearCache() {
        cached = null;
    }

    @Nullable
    public static Book load() {
        if (cached == null) cached = read(); // a failed read stays null and is tried again on the next open
        return cached;
    }

    @Nullable
    private static Book read() {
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
    // A category, entry or page with "requires" (a mod id, or a list of them) shows only when one of those mods is
    // loaded. One left with nothing in it is dropped too.
    private static boolean wanted(JsonObject o) {
        if (!o.has("requires")) return true;
        JsonElement r = o.get("requires");
        if (r.isJsonPrimitive()) return ModList.get().isLoaded(r.getAsString());
        for (JsonElement id : r.getAsJsonArray()) if (ModList.get().isLoaded(id.getAsString())) return true;
        return false;
    }

    private static Book book(JsonObject o) {
        List<Category> categories = new ArrayList<>();
        for (JsonElement c : o.getAsJsonArray("categories")) {
            if (!wanted(c.getAsJsonObject())) continue;
            Category category = category(c.getAsJsonObject());
            if (!category.entries().isEmpty()) categories.add(category);
        }
        return new Book(str(o, "title", ""), str(o, "subtitle", ""), str(o, "intro", ""), List.copyOf(categories));
    }

    private static Category category(JsonObject o) {
        List<Entry> entries = new ArrayList<>();
        for (JsonElement e : o.getAsJsonArray("entries")) {
            if (!wanted(e.getAsJsonObject())) continue;
            Entry entry = entry(e.getAsJsonObject());
            if (!entry.pages().isEmpty()) entries.add(entry);
        }
        return new Category(str(o, "name", ""), str(o, "description", ""), stacks(o.get("icon")), List.copyOf(entries));
    }

    private static Entry entry(JsonObject o) {
        List<Page> pages = new ArrayList<>();
        for (JsonElement p : o.getAsJsonArray("pages")) {
            if (!wanted(p.getAsJsonObject())) continue;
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
            case "block" -> {
                Block block = BuiltInRegistries.BLOCK.getOptional(ResourceLocation.parse(o.get("block").getAsString()))
                        .orElse(Blocks.AIR);
                yield new BlockPage(title, text, block.defaultBlockState());
            }
            case "entity" -> new EntityPage(title, text,
                    EntityType.byString(o.get("entity").getAsString()).orElse(EntityType.PIG), glints(o), equipment(o));
            case "image" -> new ImagePage(title, text, ResourceLocation.parse(o.get("image").getAsString()),
                    o.get("width").getAsInt(), o.get("height").getAsInt());
            case "advancements" -> new AdvancementsPage(title, text, advancementRows(o.getAsJsonArray("advancements")));
            case "treasures" -> {
                List<CollectionCell> cells = treasures(o.has("trims") ? o.getAsJsonArray("trims") : null);
                yield new CollectionPage(title, text, Collection.TREASURES, cells, cells);
            }
            case "designs" -> {
                List<CollectionCell> cells = designs();
                yield new CollectionPage(title, text, Collection.DESIGNS, cells, cells);
            }
            default -> new TextPage(title, text);
        };
    }

    // Built-in trim names, or with none given every treasure trim (FoundTreasures.treasures).
    private static List<CollectionCell> treasures(@Nullable JsonArray names) {
        List<String> wanted = new ArrayList<>();
        if (names != null) for (JsonElement n : names) wanted.add(n.getAsString());
        else for (BuiltinTrims.Entry e : FoundTreasures.treasures()) wanted.add(e.name());
        List<CollectionCell> out = new ArrayList<>();
        for (String name : wanted) {
            if (BuiltinTrims.get(name) == null) {
                LOGGER.warn("No built-in trim {} for the Glint Guide's treasure log", name);
                continue;
            }
            out.add(cell(name, builtin(new ItemStack(ModItems.GLINT_TRIM.get()), name)));
        }
        return List.copyOf(out);
    }

    // The dyes the design grid colors its trims with, in turn, so neighbours differ: orange, magenta, light blue,
    // yellow, lime, pink, cyan, purple, blue, green, red (DyeColor ids; the grays, white, black and brown read poorly).
    private static final int[] DESIGN_DYES = { 1, 2, 3, 4, 5, 6, 9, 10, 11, 13, 14 };

    // Every base design (CustomGlint.PATTERNS), the set the collection advancements count, as a trim of that design.
    private static List<CollectionCell> designs() {
        List<CollectionCell> out = new ArrayList<>();
        for (int i = 0; i < CustomGlint.PATTERNS.length; i++) {
            ResourceLocation design = CustomGlint.PATTERNS[i];
            ItemStack trim = CustomGlint.isChromatic(design) ? GlintTrimItem.example(design)
                    : GlintTrimItem.example(design, GlintTrimItem.DYE_COLORS[DESIGN_DYES[i % DESIGN_DYES.length]]);
            out.add(cell(CustomGlint.designName(design), trim));
        }
        return List.copyOf(out);
    }

    // The ghost keeps the trim's icon and tint but drops its glint and glow.
    private static CollectionCell cell(String key, ItemStack found) {
        ItemStack ghost = found.copy();
        CustomGlint.remove(ghost);
        return new CollectionCell(key, found, ghost);
    }

    // Each row: {id, icon (a stack spec), frame (task, goal or challenge)}.
    private static List<AdvancementRow> advancementRows(JsonArray a) {
        List<AdvancementRow> out = new ArrayList<>();
        for (JsonElement e : a) {
            JsonObject r = e.getAsJsonObject();
            out.add(new AdvancementRow(ResourceLocation.parse(r.get("id").getAsString()), stacks(r.get("icon")),
                    frameType(str(r, "frame", "task"))));
        }
        return List.copyOf(out);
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
            for (JsonElement el : e.getAsJsonArray()) {
                if (isEmptyStep(el)) out.add(ItemStack.EMPTY);
                else out.addAll(stacks(el));
            }
        } else {
            ItemStack s = stack(e);
            if (!s.isEmpty()) out.add(s);
        }
        return List.copyOf(out);
    }

    private static AdvancementType frameType(String name) {
        return switch (name) {
            case "goal" -> AdvancementType.GOAL;
            case "challenge" -> AdvancementType.CHALLENGE;
            default -> AdvancementType.TASK;
        };
    }

    private static boolean isEmptyStep(JsonElement el) {
        if (!el.isJsonPrimitive()) return false;
        String id = el.getAsString();
        return id.isEmpty() || id.equals("minecraft:air");
    }

    // Object fields: item, count, nbt (SNBT), trim {design, colors, glowing, speed, scale, opacity}, builtin (a
    // built-in trim's name), glint (one layer, as in layer()), layers (an array of those), glow (outline colors),
    // armorTrim {pattern, material} (a vanilla armor trim, as registry ids) and trimGlint (that trim's own glint: one
    // layer, or an array of them). optional: true drops the stack, rather than showing a barrier, when its item isn't
    // registered (another mod's item, in a slot that cycles through whatever is installed).
    private static ItemStack stack(JsonElement e) {
        if (e.isJsonPrimitive()) return new ItemStack(item(e.getAsString()));
        JsonObject o = e.getAsJsonObject();
        Item item = item(str(o, "item", "minecraft:air"));
        if (item == Items.BARRIER && o.has("optional") && o.get("optional").getAsBoolean()) return ItemStack.EMPTY;
        ItemStack s = new ItemStack(item, o.has("count") ? o.get("count").getAsInt() : 1);
        try {
            if (o.has("nbt")) applyNbt(s, TagParser.parseTag(o.get("nbt").getAsString()));
        } catch (Exception ex) {
            LOGGER.warn("Bad SNBT in a Glint Guide stack: {}", ex.toString());
        }
        if (o.has("builtin")) s = builtin(s, o.get("builtin").getAsString());
        if (o.has("trim") && item == ModItems.GLINT_TRIM.get()) trim(s, o.getAsJsonObject("trim"));
        if (o.has("glint")) CustomGlint.write(s, new CustomGlint.Layer[]{ layer(o.getAsJsonObject("glint")) });
        if (o.has("layers")) {
            JsonArray a = o.getAsJsonArray("layers");
            CustomGlint.Layer[] layers = new CustomGlint.Layer[a.size()];
            for (int i = 0; i < layers.length; i++) layers[i] = layer(a.get(i).getAsJsonObject());
            CustomGlint.write(s, layers);
        }
        // Looked up in the world's registries, which hold the trim patterns and materials: the guide only opens in a world.
        if (o.has("armorTrim") && Minecraft.getInstance().level != null) {
            JsonObject t = o.getAsJsonObject("armorTrim");
            RegistryAccess access = Minecraft.getInstance().level.registryAccess();
            Optional<Holder.Reference<TrimPattern>> pattern = access.registryOrThrow(Registries.TRIM_PATTERN)
                    .getHolder(ResourceLocation.parse(str(t, "pattern", "minecraft:coast")));
            Optional<Holder.Reference<TrimMaterial>> material = access.registryOrThrow(Registries.TRIM_MATERIAL)
                    .getHolder(ResourceLocation.parse(str(t, "material", "minecraft:iron")));
            if (pattern.isPresent() && material.isPresent()) s.set(DataComponents.TRIM, new ArmorTrim(material.get(), pattern.get()));
        }
        if (o.has("trimGlint")) {
            JsonElement g = o.get("trimGlint");
            List<CustomGlint.Layer> layers = new ArrayList<>();
            if (g.isJsonArray()) for (JsonElement el : g.getAsJsonArray()) layers.add(layer(el.getAsJsonObject()));
            else layers.add(layer(g.getAsJsonObject()));
            CustomGlint.writeTrim(s, layers.toArray(new CustomGlint.Layer[0]));
        }
        if (o.has("glow")) {
            int[] glow = colors(o.get("glow"));
            if (item == ModItems.GLOW_TRIM.get()) for (int c : glow) GlowTrimItem.addColor(s, c);
            else CustomGlint.setGlowColors(s, glow);
        }
        return s;
    }

    // The page's nbt in the shape the 1.20.1 guide writes it, so one guide file serves both lines. CustomModelData
    // sets the model, the customglint compound is the item's glint, ArmorDecoration is Epic Knights' decoration
    // component, and anything else is kept as custom data.
    private static void applyNbt(ItemStack s, CompoundTag tag) {
        if (tag.contains("CustomModelData", Tag.TAG_ANY_NUMERIC)) {
            s.set(DataComponents.CUSTOM_MODEL_DATA, new CustomModelData(tag.getInt("CustomModelData")));
            tag.remove("CustomModelData");
        }
        if (tag.contains("customglint", Tag.TAG_COMPOUND)) {
            CustomGlint.writeItemTag(s, glintState(tag.getCompound("customglint")));
            tag.remove("customglint");
        }
        if (tag.contains("ArmorDecoration", Tag.TAG_COMPOUND)) {
            armorDecorations(s, tag.getCompound("ArmorDecoration"));
            tag.remove("ArmorDecoration");
        }
        if (!tag.isEmpty()) s.set(DataComponents.CUSTOM_DATA, CustomData.of(tag));
    }

    private static CompoundTag glintState(CompoundTag glint) {
        CompoundTag state = new CompoundTag();
        state.put("glint", glint);
        return state;
    }

    @SuppressWarnings("unchecked")
    private static void armorDecorations(ItemStack s, CompoundTag decorations) {
        DataComponentType<?> type = BuiltInRegistries.DATA_COMPONENT_TYPE.get(EpicKnightsDecorations.DECORATION_COMPONENT);
        if (type == null) return;
        for (Tag entry : decorations.getList(EpicKnightsDecorations.ITEMS_KEY, Tag.TAG_COMPOUND)) {
            CompoundTag d = (CompoundTag) entry;
            if (d.contains(EpicKnightsDecorations.GLINT_KEY, Tag.TAG_COMPOUND)) {
                d.put(EpicKnightsDecorations.GLINT_KEY, glintState(d.getCompound(EpicKnightsDecorations.GLINT_KEY)));
            }
        }
        s.set((DataComponentType<CustomData>) type, CustomData.of(decorations));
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
        // glass steps (0..8), as crafting that much glass in would set
        if (t.has("opacity")) {
            int alpha = CustomGlint.opacityAlpha(Math.max(0, Math.min(8, t.get("opacity").getAsInt())));
            int[] c = GlintTrimItem.getColors(s);
            for (int i = 0; i < c.length; i++) c[i] = (alpha << 24) | (c[i] & 0xFFFFFF);
            GlintTrimItem.setColors(s, c);
        }
        if (t.has("glowing") && t.get("glowing").getAsBoolean()) GlintTrimItem.setGlowing(s, true);
    }

    // "equipment": slot name (head, chest, legs, feet, mainhand, offhand) to a stack spec.
    private static Map<EquipmentSlot, List<ItemStack>> equipment(JsonObject o) {
        Map<EquipmentSlot, List<ItemStack>> out = new EnumMap<>(EquipmentSlot.class);
        if (!o.has("equipment")) return out;
        for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("equipment").entrySet()) {
            try {
                EquipmentSlot slot = EquipmentSlot.byName(e.getKey());
                List<ItemStack> stacks = stacks(e.getValue());
                if (!stacks.isEmpty()) out.put(slot, stacks);
            } catch (IllegalArgumentException ex) {
                LOGGER.warn("Unknown equipment slot in the Glint Guide: {}", e.getKey());
            }
        }
        return out;
    }

    // An entity page's "glint" array is its steps, each one layer or an array of them.
    private static List<CustomGlint.Layer[]> glints(JsonObject o) {
        if (o.has("builtin")) {
            BuiltinTrims.Entry entry = BuiltinTrims.get(o.get("builtin").getAsString());
            return entry == null ? List.of() : List.<CustomGlint.Layer[]>of(entry.trim().layers());
        }
        if (!o.has("glint")) return List.of();
        JsonElement g = o.get("glint");
        if (!g.isJsonArray()) return List.<CustomGlint.Layer[]>of(layers(g));
        List<CustomGlint.Layer[]> out = new ArrayList<>();
        for (JsonElement step : g.getAsJsonArray()) out.add(layers(step));
        return List.copyOf(out);
    }

    private static CustomGlint.Layer[] layers(JsonElement g) {
        if (!g.isJsonArray()) return new CustomGlint.Layer[]{ layer(g.getAsJsonObject()) };
        JsonArray a = g.getAsJsonArray();
        CustomGlint.Layer[] out = new CustomGlint.Layer[a.size()];
        for (int i = 0; i < out.length; i++) out[i] = layer(a.get(i).getAsJsonObject());
        return out;
    }

    // {design, colors, speed, scale, simultaneous}
    private static CustomGlint.Layer layer(JsonObject g) {
        return new CustomGlint.Layer(CustomGlint.designFromName(str(g, "design", "vanilla")), colors(g.get("colors")),
                num(g, "speed", 1.0f), true, num(g, "scale", 1.0f),
                !g.has("simultaneous") || g.get("simultaneous").getAsBoolean()).sanitized();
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

    // A barrier for an id no item is registered under. The item registry hands back air for those, which would leave
    // the slot silently empty.
    private static Item item(String id) {
        return BuiltInRegistries.ITEM.getOptional(ResourceLocation.tryParse(id)).orElse(Items.BARRIER);
    }
    //endregion

    private static String str(JsonObject o, String key, String fallback) {
        return o.has(key) ? o.get(key).getAsString() : fallback;
    }

    private static float num(JsonObject o, String key, float fallback) {
        return o.has(key) ? o.get(key).getAsFloat() : fallback;
    }
}
