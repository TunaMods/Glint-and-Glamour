package net.tunamods.customglint.module.item;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import io.netty.buffer.ByteBuf;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.Identifier;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.tunamods.customglint.common.CustomGlint;

import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static net.tunamods.customglint.CustomGlintMod.MOD_ID;

/**
 * The full mod's own item components; the glint component itself is the api jar's {@code CustomGlintComponents}.
 * Colors are a {@code List<Integer>} so the components are value-equal: items stack and
 * {@code ItemStack.matches} works.
 */
public final class ModComponents {
    private ModComponents() {}

    public static final DeferredRegister.DataComponents DATA_COMPONENTS =
            DeferredRegister.createDataComponents(Registries.DATA_COMPONENT_TYPE, MOD_ID);

    public record TrimConfig(Optional<Identifier> pattern, List<Integer> colors, float speed, float scale,
                             int scroll, float offset, boolean glowing, int seed) {
        // seed stays 0 until the trim turns chromatic and rolls one.
        public static final TrimConfig EMPTY = new TrimConfig(Optional.empty(), List.of(), 1.0f, 1.0f,
                CustomGlint.SCROLL_E, 0.0f, false, 0);

        public TrimConfig withPattern(Identifier p) {
            return new TrimConfig(Optional.of(p), colors, speed, scale, scroll, offset, glowing, seed);
        }

        public TrimConfig withColors(int[] c) {
            return new TrimConfig(pattern, TrimColors.toList(c), speed, scale, scroll, offset, glowing, seed);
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
                Identifier.CODEC.optionalFieldOf("pattern").forGetter(TrimConfig::pattern),
                Codec.INT.sizeLimitedListOf(CustomGlint.MAX_COLORS_PER_LAYER).optionalFieldOf("colors", List.of()).forGetter(TrimConfig::colors),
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

    // Capped like every input path, so a crafted component can't store more.
    public static final Supplier<DataComponentType<List<Integer>>> GLOW_TRIM =
            DATA_COMPONENTS.registerComponentType("glow_trim", b -> b
                    .persistent(Codec.INT.sizeLimitedListOf(CustomGlint.MAX_COLORS_PER_LAYER))
                    .networkSynchronized(ByteBufCodecs.fromCodec(Codec.INT.sizeLimitedListOf(CustomGlint.MAX_COLORS_PER_LAYER))));

    // On a printed-library trim imported from a file and not yet printed: dimmed in the Glint Table's right grid
    // and not withdrawable until the player prints a matching trim, which clears it.
    public static final Supplier<DataComponentType<Boolean>> IMPORT_LOCKED =
            DATA_COMPONENTS.registerComponentType("import_locked", b -> b
                    .persistent(Codec.BOOL)
                    .networkSynchronized(ByteBufCodecs.BOOL));

    // Absent means on.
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
