package net.tunamods.customglint.module.blueprint;

import com.mojang.logging.LogUtils;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.module.item.GlintTrimItem;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The premade trims that ship inside the jar: six elemental lines (fire, water, grass, ghost, dark, light) of five
 * tiers each. They are read from the jar itself, not the config folder or a data pack, so every install has them.
 * Both Import lists show all 30 as read-only rows. Only T4 and T5 are loot: treasure trims, found finished and
 * very rarely in the vanilla structures that fit their element. Server-safe.
 */
public final class BuiltinTrims {
    private BuiltinTrims() {}

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final String DIR = "/data/customglint/builtin_trims/";

    // Element columns of TIERS.
    public static final int FIRE = 0, WATER = 1, GRASS = 2, GHOST = 3, DARK = 4, LIGHT = 5;

    // One row per tier, T1 first. Each row runs fire, water, grass, ghost, dark, light.
    private static final List<List<String>> TIERS = List.of(
            List.of("Ember", "Azure", "Verdant", "Faded", "Ebon", "Dawn"),
            List.of("Ignited", "Frosted", "Briar", "Phantom", "Shadow", "Shining"),
            List.of("Molten", "Glaciel", "Sylvan", "Cursed", "Umbral", "Blessed"),
            List.of("Inferno", "Boreal", "Overgrowth", "Demonic", "Starless", "Holy"),
            List.of("Nova", "Quiescent", "Gaia", "Eldritch", "Void", "Divine"));

    // Vanilla chest tables that hold treasure trims, and the element each one gives.
    private static final Map<String, Integer> TREASURE_TABLES = Map.ofEntries(
            Map.entry("chests/bastion_treasure", FIRE),
            Map.entry("chests/bastion_other", FIRE),
            Map.entry("chests/bastion_bridge", FIRE),
            Map.entry("chests/bastion_hoglin_stable", FIRE),
            Map.entry("chests/nether_bridge", FIRE),
            Map.entry("chests/ruined_portal", FIRE),
            Map.entry("chests/shipwreck_treasure", WATER),
            Map.entry("chests/shipwreck_map", WATER),
            Map.entry("chests/shipwreck_supply", WATER),
            Map.entry("chests/buried_treasure", WATER),
            Map.entry("chests/underwater_ruin_big", WATER),
            Map.entry("chests/underwater_ruin_small", WATER),
            Map.entry("chests/jungle_temple", GRASS),
            Map.entry("chests/woodland_mansion", GRASS),
            Map.entry("chests/ancient_city", GHOST),
            Map.entry("chests/ancient_city_ice_box", GHOST),
            Map.entry("chests/stronghold_corridor", GHOST),
            Map.entry("chests/stronghold_crossing", GHOST),
            Map.entry("chests/stronghold_library", GHOST),
            Map.entry("chests/end_city_treasure", DARK),
            Map.entry("chests/simple_dungeon", DARK),
            Map.entry("chests/abandoned_mineshaft", DARK),
            Map.entry("chests/desert_pyramid", LIGHT),
            Map.entry("chests/pillager_outpost", LIGHT),
            Map.entry("chests/igloo_chest", LIGHT));

    // Per chest in a treasure table: 1 in 400.
    private static final float TREASURE_CHANCE = 0.0025f;

    // Of the treasure that drops, 1 in 10 is the element's T5, the rest its T4.
    private static final float T5_SHARE = 0.10f;

    // The trim cap every Import path enforces.
    private static final int MAX_LAYERS = 8;

    // tier is 1 to 5, element one of the column constants.
    public record Entry(String name, int tier, int element, String json, TrimJson trim) {}

    // Loaded on first use, from whichever thread asks first.
    private static final class Holder {
        static final List<Entry> ENTRIES = load();
    }

    // Tier order, T1 to T5.
    public static List<Entry> all() {
        return Holder.ENTRIES;
    }

    @Nullable
    public static Entry get(String name) {
        for (Entry e : Holder.ENTRIES) if (e.name().equals(name)) return e;
        return null;
    }

    // A finished treasure trim for a chest from this table, or EMPTY: a table that holds no treasure, a missed
    // roll, or a jar missing its trims.
    public static ItemStack rollTreasure(ResourceLocation table, RandomSource random) {
        if (!"minecraft".equals(table.getNamespace())) return ItemStack.EMPTY;
        Integer element = TREASURE_TABLES.get(table.getPath());
        if (element == null || random.nextFloat() >= TREASURE_CHANCE) return ItemStack.EMPTY;
        int tier = random.nextFloat() < T5_SHARE ? 5 : 4;
        for (Entry e : Holder.ENTRIES) {
            if (e.tier() != tier || e.element() != element) continue;
            TrimJson trim = e.trim();
            return GlintTrimItem.finishedTrim(trim.layers(), trim.glowing(), trim.glowColors(), trim.displayName(),
                    trim.nameRgb() == TrimJson.NO_NAME_COLOR ? 0xFFFFFF : trim.nameRgb());
        }
        return ItemStack.EMPTY;
    }

    private static List<Entry> load() {
        List<Entry> out = new ArrayList<>();
        for (int tier = 1; tier <= TIERS.size(); tier++) {
            List<String> row = TIERS.get(tier - 1);
            for (int element = 0; element < row.size(); element++) {
                String name = row.get(element);
                try (InputStream in = BuiltinTrims.class.getResourceAsStream(DIR + name + ".json")) {
                    if (in == null) {
                        LOGGER.warn("Built-in trim {} is missing from the jar", name);
                        continue;
                    }
                    String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    TrimJson trim = TrimJson.parse(json, MAX_LAYERS);
                    if (trim == null || trim.layers().length == 0) {
                        LOGGER.warn("Built-in trim {} did not parse", name);
                        continue;
                    }
                    out.add(new Entry(name, tier, element, json, trim));
                } catch (Exception e) {
                    LOGGER.warn("Could not read built-in trim {}: {}", name, e.toString());
                }
            }
        }
        return List.copyOf(out);
    }
}
