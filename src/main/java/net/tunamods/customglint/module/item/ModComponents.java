package net.tunamods.customglint.module.item;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import io.netty.buffer.ByteBuf;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.tunamods.customglint.common.CustomGlint;

import static net.tunamods.customglint.CustomGlintMod.MOD_ID;

/**
 * Full-jar item data components for the Trim items. The api-side glint component lives in
 * {@code CustomGlintComponents}; these are standalone-only because the
 * Trim items are. Colors use {@code List<Integer>} so the components are value-equal (items stack and
 * {@code ItemStack.matches} works, matching the old NBT behaviour).
 */
public final class ModComponents {
    private ModComponents() {}

    public static final DeferredRegister.DataComponents DATA_COMPONENTS =
            DeferredRegister.createDataComponents(Registries.DATA_COMPONENT_TYPE, MOD_ID);

    /** A trim color list, at most {@link CustomGlint#MAX_COLORS_PER_LAYER} long. */
    public static List<Integer> colorList(int[] colors) {
        int n = Math.min(colors.length, CustomGlint.MAX_COLORS_PER_LAYER);
        Integer[] boxed = new Integer[n];
        for (int i = 0; i < n; i++) boxed[i] = colors[i];
        return List.of(boxed);
    }

    public static int[] colorArray(List<Integer> colors) {
        int[] a = new int[colors.size()];
        for (int i = 0; i < a.length; i++) a[i] = colors.get(i);
        return a;
    }

    // Capped on decode, so a hand-edited or crafted stack can't carry more colors than any editor makes.
    private static final Codec<List<Integer>> COLOR_LIST_CODEC = Codec.INT.listOf().xmap(
            l -> l.size() > CustomGlint.MAX_COLORS_PER_LAYER ? List.copyOf(l.subList(0, CustomGlint.MAX_COLORS_PER_LAYER)) : l,
            l -> l);

    /** The Glint Trim's editable config: pattern, color list, speed, scale, scroll direction + static
     *  offset, glowing flag, and the procedural-chromatic seed. {@code scroll}/{@code offset}/{@code seed}
     *  mirror {@link CustomGlint.Layer}. */
    public record TrimConfig(Optional<ResourceLocation> pattern, List<Integer> colors, float speed, float scale,
                             int scroll, float offset, boolean glowing, int seed) {
        public static final TrimConfig EMPTY = new TrimConfig(Optional.empty(), List.of(), 1.0f, 1.0f,
                CustomGlint.SCROLL_E, 0.0f, false, 0);

        public TrimConfig withPattern(ResourceLocation p) {
            return new TrimConfig(Optional.of(p), colors, speed, scale, scroll, offset, glowing, seed);
        }

        public TrimConfig withColors(int[] c) {
            return new TrimConfig(pattern, colorList(c), speed, scale, scroll, offset, glowing, seed);
        }

        public TrimConfig withSpeed(float s) {
            return new TrimConfig(pattern, colors, s, scale, scroll, offset, glowing, seed);
        }

        public TrimConfig withScale(float s) {
            return new TrimConfig(pattern, colors, speed, s, scroll, offset, glowing, seed);
        }

        public TrimConfig withScroll(int dir) {
            return new TrimConfig(pattern, colors, speed, scale, dir, offset, glowing, seed);
        }

        public TrimConfig withOffset(float o) {
            return new TrimConfig(pattern, colors, speed, scale, scroll, o, glowing, seed);
        }

        public TrimConfig withGlowing(boolean g) {
            return new TrimConfig(pattern, colors, speed, scale, scroll, offset, g, seed);
        }

        public TrimConfig withSeed(int s) {
            return new TrimConfig(pattern, colors, speed, scale, scroll, offset, glowing, s);
        }

        public static final Codec<TrimConfig> CODEC = RecordCodecBuilder.create(i -> i.group(
                ResourceLocation.CODEC.optionalFieldOf("pattern").forGetter(TrimConfig::pattern),
                COLOR_LIST_CODEC.optionalFieldOf("colors", List.of()).forGetter(TrimConfig::colors),
                Codec.FLOAT.optionalFieldOf("speed", 1.0f).forGetter(TrimConfig::speed),
                Codec.FLOAT.optionalFieldOf("scale", 1.0f).forGetter(TrimConfig::scale),
                Codec.INT.optionalFieldOf("scroll", CustomGlint.SCROLL_E).forGetter(TrimConfig::scroll),
                Codec.FLOAT.optionalFieldOf("offset", 0.0f).forGetter(TrimConfig::offset),
                Codec.BOOL.optionalFieldOf("glowing", false).forGetter(TrimConfig::glowing),
                Codec.INT.optionalFieldOf("seed", 0).forGetter(TrimConfig::seed)
        ).apply(i, TrimConfig::new));

        public static final StreamCodec<ByteBuf, TrimConfig> STREAM_CODEC = ByteBufCodecs.fromCodec(CODEC);
    }

    public static final Supplier<DataComponentType<TrimConfig>> TRIM =
            DATA_COMPONENTS.registerComponentType("trim", b -> b
                    .persistent(TrimConfig.CODEC)
                    .networkSynchronized(TrimConfig.STREAM_CODEC));

    /** The Glow Trim's color list (drives the glow-color animation on smithing). */
    public static final Supplier<DataComponentType<List<Integer>>> GLOW_TRIM =
            DATA_COMPONENTS.registerComponentType("glow_trim", b -> b
                    .persistent(COLOR_LIST_CODEC)
                    .networkSynchronized(ByteBufCodecs.fromCodec(COLOR_LIST_CODEC)));

    /** Marks a printed-library trim that was imported from a config file but not yet crafted: it renders
     *  dimmed in the Glint Table's right grid and can't be withdrawn until the player prints a matching
     *  trim, which clears the flag. Present (true) = locked; absent = a normal, owned printed trim. */
    public static final Supplier<DataComponentType<Boolean>> IMPORT_LOCKED =
            DATA_COMPONENTS.registerComponentType("import_locked", b -> b
                    .persistent(Codec.BOOL)
                    .networkSynchronized(ByteBufCodecs.BOOL));

    /** Glint Bag auto-collect toggle. Absent = on (the default for a fresh bag); {@code false} = off. Drives
     *  both the pickup/sweep behaviour and the golden glint/glow that marks it. */
    public static final Supplier<DataComponentType<Boolean>> BAG_AUTO_COLLECT =
            DATA_COMPONENTS.registerComponentType("bag_auto_collect", b -> b
                    .persistent(Codec.BOOL)
                    .networkSynchronized(ByteBufCodecs.BOOL));

    // The treasure trim a stack was dropped as, by name (BuiltinTrims.rollTreasure). FoundTreasures reads it.
    public static final Supplier<DataComponentType<String>> TREASURE =
            DATA_COMPONENTS.registerComponentType("treasure", b -> b
                    .persistent(Codec.STRING)
                    .networkSynchronized(ByteBufCodecs.STRING_UTF8));

    public static void register(IEventBus modEventBus) {
        DATA_COMPONENTS.register(modEventBus);
    }
}
