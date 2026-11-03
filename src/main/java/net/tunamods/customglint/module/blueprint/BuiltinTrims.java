package net.tunamods.customglint.module.blueprint;

import com.mojang.logging.LogUtils;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.module.item.GlintTrimItem;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The premade trims that ship inside the jar: six elemental lines (fire, water, grass, ghost, dark, light) of five
 * tiers each. They are read from the jar itself, not the config folder or a data pack, so every install has them.
 * Both Import lists show them as read-only rows, and chest loot rarely drops one as a finished trim. Server-safe.
 */
public final class BuiltinTrims {
    private BuiltinTrims() {}

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final String DIR = "/data/customglint/builtin_trims/";

    // One row per tier, T1 first. Each row runs fire, water, grass, ghost, dark, light.
    private static final List<List<String>> TIERS = List.of(
            List.of("Ember", "Azure", "Verdant", "Faded", "Ebon", "Dawn"),
            List.of("Ignited", "Frosted", "Briar", "Phantom", "Shadow", "Shining"),
            List.of("Molten", "Glaciel", "Sylvan", "Cursed", "Umbral", "Blessed"),
            List.of("Inferno", "Boreal", "Overgrowth", "Demonic", "Starless", "Holy"),
            List.of("Nova", "Quiescent", "Gaia", "Eldritch", "Void", "Divine"));

    // Loot weight per tier, T1 first: each tier drops half as often as the one below it.
    private static final int[] TIER_WEIGHTS = {16, 8, 4, 2, 1};

    // The trim cap every Import path enforces.
    private static final int MAX_LAYERS = 8;

    // tier is 1 to 5.
    public record Entry(String name, int tier, String json, TrimJson trim) {}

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

    // A tier by weight, then an even pick inside it. EMPTY only if the jar is missing its trims.
    public static ItemStack rollLoot(RandomSource random) {
        int total = 0;
        for (int w : TIER_WEIGHTS) total += w;
        int pick = random.nextInt(total);
        int t = 0;
        while (pick >= TIER_WEIGHTS[t]) pick -= TIER_WEIGHTS[t++];

        List<Entry> pool = new ArrayList<>();
        for (Entry e : Holder.ENTRIES) if (e.tier() == t + 1) pool.add(e);
        if (pool.isEmpty()) return ItemStack.EMPTY;
        TrimJson trim = pool.get(random.nextInt(pool.size())).trim();
        return GlintTrimItem.finishedTrim(trim.layers(), trim.glowing(), trim.glowColors(), trim.displayName(),
                trim.nameRgb() == TrimJson.NO_NAME_COLOR ? 0xFFFFFF : trim.nameRgb());
    }

    private static List<Entry> load() {
        List<Entry> out = new ArrayList<>();
        for (int tier = 1; tier <= TIERS.size(); tier++) {
            for (String name : TIERS.get(tier - 1)) {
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
                    out.add(new Entry(name, tier, json, trim));
                } catch (Exception e) {
                    LOGGER.warn("Could not read built-in trim {}: {}", name, e.toString());
                }
            }
        }
        return List.copyOf(out);
    }
}
