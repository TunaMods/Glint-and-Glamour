package net.tunamods.customglint.common;

import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import io.netty.buffer.ByteBuf;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import javax.annotation.Nullable;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

import static net.tunamods.customglint.CustomGlintMod.MOD_ID;

/**
 * Server-safe glint data API. Imports nothing client-side so a dedicated server can load it.
 *
 * <p>Naming: {@code read}/{@code write} move a whole set of glint layers, {@code get}/{@code set} touch a
 * single glow field, and the {@code *Tag} methods go through the CompoundTag bridge.
 */
public final class CustomGlint {

    private CustomGlint() {}

    // Layer.scrollDir values, counter-clockwise from East. STATIC holds still at Layer.scrollOffset.
    public static final int SCROLL_STATIC = 0, SCROLL_E = 1, SCROLL_NE = 2, SCROLL_N = 3, SCROLL_NW = 4,
            SCROLL_W = 5, SCROLL_SW = 6, SCROLL_S = 7, SCROLL_SE = 8;

    public static final int MAX_COLORS_PER_LAYER = 8;
    public static final int MAX_LAYERS = 8;

    // Alpha at the most glass (8). No glass is 255.
    public static final int GLINT_ALPHA_MIN = 32;
    private static final float OPACITY_LEVELS = 8f;
    public static final float STEP_MIN = 0.10f, STEP_MAX = 8.0f;

    // Stepper clicks from 1x (0.10 a click below, 0.5 above); each click costs one redstone or slime.
    public static int stepCost(float value) {
        if (value >= 1.0f) return Math.round((value - 1.0f) / 0.5f);
        return Math.round((1.0f - value) / 0.10f);
    }

    public static int glassCost(int alpha) {
        return Math.round((255f - alpha) * OPACITY_LEVELS / (255f - GLINT_ALPHA_MIN));
    }

    // Inverse of glassCost, so crafted brightness matches the table.
    public static int opacityAlpha(int level) {
        return Math.round(255f - level * (255f - GLINT_ALPHA_MIN) / OPACITY_LEVELS);
    }

    // What N redstone or slime buys when crafted.
    public static float stepsAbove(int steps) {
        return 1.0f + steps * 0.5f;
    }

    public static float clampStep(float value) {
        return Float.isFinite(value) ? Math.max(STEP_MIN, Math.min(STEP_MAX, value)) : 1.0f;
    }

    public static float clampOffset(float offset) {
        return Float.isFinite(offset) ? Math.max(0.0f, Math.min(1.0f, offset)) : 0.0f;
    }

    //region Layer
    /** {@code int[]} through a list codec. The boxing round-trip is spelled out because
     *  {@code List#toArray} yields {@code Object[]}, never {@code int[]}. Shared by the layer colors and
     *  the glow colors, which serialize the same way. */
    private static final Codec<int[]> INT_ARRAY_CODEC = Codec.INT.listOf().xmap(
            list -> { int[] a = new int[list.size()]; for (int n = 0; n < a.length; n++) a[n] = list.get(n); return a; },
            arr -> Arrays.stream(arr).boxed().toList());

    // A creative client can send any stack it likes, and the renderer builds a RenderType per layer per color, so
    // the caps hold wherever a glint is decoded: disk, network, commands and NBT alike.
    private static final Codec<int[]> COLORS_CODEC = INT_ARRAY_CODEC.xmap(CustomGlint::capColors, arr -> arr);

    private static int[] capColors(int[] colors) {
        return colors.length > MAX_COLORS_PER_LAYER ? Arrays.copyOf(colors, MAX_COLORS_PER_LAYER) : colors;
    }

    private static final int[] EMPTY_COLORS = new int[0];

    public record Layer(ResourceLocation design, int[] colors, float speed, boolean interpolate,
                        float patternScale, boolean simultaneous, int scrollDir, float scrollOffset, int seed) {
        public Layer(ResourceLocation design, int[] colors, float speed, boolean interpolate,
                     float patternScale, boolean simultaneous, int scrollDir, float scrollOffset) {
            this(design, colors, speed, interpolate, patternScale, simultaneous, scrollDir, scrollOffset, 0);
        }

        public Layer(ResourceLocation design, int[] colors, float speed, boolean interpolate,
                     float patternScale, boolean simultaneous) {
            this(design, colors, speed, interpolate, patternScale, simultaneous, SCROLL_E, 0.0f, 0);
        }

        public static final Codec<Layer> CODEC = RecordCodecBuilder.create(i -> i.group(
                ResourceLocation.CODEC.fieldOf("design").forGetter(Layer::design),
                COLORS_CODEC.fieldOf("colors").forGetter(Layer::colors),
                Codec.FLOAT.optionalFieldOf("speed", 1.0f).forGetter(Layer::speed),
                Codec.BOOL.optionalFieldOf("interpolate", true).forGetter(Layer::interpolate),
                Codec.FLOAT.optionalFieldOf("scale", 1.0f).forGetter(Layer::patternScale),
                Codec.BOOL.optionalFieldOf("simultaneous", true).forGetter(Layer::simultaneous),
                Codec.INT.optionalFieldOf("scroll", SCROLL_E).forGetter(Layer::scrollDir),
                Codec.FLOAT.optionalFieldOf("offset", 0.0f).forGetter(Layer::scrollOffset),
                Codec.INT.optionalFieldOf("seed", 0).forGetter(Layer::seed)
        ).apply(i, Layer::new));

        public Layer withSeed(int seed) {
            return new Layer(design, colors, speed, interpolate, patternScale, simultaneous, scrollDir, scrollOffset, seed);
        }

        public Layer withSimultaneous(boolean simultaneous) {
            return new Layer(design, colors, speed, interpolate, patternScale, simultaneous, scrollDir, scrollOffset, seed);
        }

        public Layer withPatternScale(float patternScale) {
            return new Layer(design, colors, speed, interpolate, patternScale, simultaneous, scrollDir, scrollOffset, seed);
        }

        public Layer sanitized() {
            int dir = scrollDir >= SCROLL_STATIC && scrollDir <= SCROLL_SE ? scrollDir : SCROLL_E;
            return new Layer(design, capColors(colors), clampStep(speed), interpolate, clampStep(patternScale),
                    simultaneous, dir, clampOffset(scrollOffset), seed);
        }

        // Value equality (the record default compares the int[] by identity, which would break item
        // stacking / ItemStack.matches / recipe matching; the old NBT was value-equal).
        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Layer l)) return false;
            return Float.compare(speed, l.speed) == 0 && interpolate == l.interpolate
                    && Float.compare(patternScale, l.patternScale) == 0 && simultaneous == l.simultaneous
                    && scrollDir == l.scrollDir && Float.compare(scrollOffset, l.scrollOffset) == 0
                    && seed == l.seed
                    && Objects.equals(design, l.design) && Arrays.equals(colors, l.colors);
        }
        // Objects.hash would box every field into a new array, and the renderer hashes a layer on every glint
        // lookup, every frame.
        @Override public int hashCode() {
            int h = Objects.hashCode(design);
            h = 31 * h + Float.floatToIntBits(speed);
            h = 31 * h + (interpolate ? 1231 : 1237);
            h = 31 * h + Float.floatToIntBits(patternScale);
            h = 31 * h + (simultaneous ? 1231 : 1237);
            h = 31 * h + scrollDir;
            h = 31 * h + Float.floatToIntBits(scrollOffset);
            h = 31 * h + seed;
            return h * 31 + Arrays.hashCode(colors);
        }
    }

    //endregion

    //region Data and GlintState
    // Array-aware equals/hashCode for the same reason as Layer.
    public record Data(Layer[] layers) {
        public static final Codec<Data> CODEC = Layer.CODEC.listOf().xmap(
                list -> new Data(list.subList(0, Math.min(list.size(), MAX_LAYERS)).toArray(new Layer[0])),
                data -> List.of(data.layers())
        ).fieldOf("layers").codec();

        @Override public boolean equals(Object o) {
            return this == o || (o instanceof Data d && Arrays.equals(layers, d.layers));
        }
        @Override public int hashCode() { return Arrays.hashCode(layers); }
    }

    // Array-aware equals/hashCode for the same reason as Layer.
    public record GlintState(@Nullable Data data, boolean glowing, int[] glowColors, float glowSpeed, boolean glowInterp) {
        public static final GlintState EMPTY = new GlintState(null, false, EMPTY_COLORS, 1.0f, true);

        public boolean isEmpty() {
            // glowSpeed / glowInterp are modifiers of an existing glow, meaningless without it, so they don't
            // count toward emptiness: a stack carrying only a non-default glow speed but no glow is still empty.
            return data == null && !glowing && glowColors.length == 0;
        }

        public static final MapCodec<GlintState> MAP_CODEC = RecordCodecBuilder.mapCodec(i -> i.group(
                Data.CODEC.optionalFieldOf("glint").forGetter(s -> Optional.ofNullable(s.data())),
                Codec.BOOL.optionalFieldOf("glowing", false).forGetter(GlintState::glowing),
                COLORS_CODEC.optionalFieldOf("glowColors", EMPTY_COLORS).forGetter(GlintState::glowColors),
                // Glow-outline animation speed + interpolation, kept alongside the glow colors. Default 1.0 /
                // true so any pre-existing item decodes to the vanilla cycle (they're absent from its tag).
                Codec.FLOAT.optionalFieldOf("glowSpeed", 1.0f).forGetter(GlintState::glowSpeed),
                Codec.BOOL.optionalFieldOf("glowInterp", true).forGetter(GlintState::glowInterp)
        ).apply(i, (glint, glowing, colors, speed, interp) -> new GlintState(glint.orElse(null), glowing, colors, speed, interp)));

        public static final Codec<GlintState> CODEC = MAP_CODEC.codec();
        public static final StreamCodec<ByteBuf, GlintState> STREAM_CODEC = ByteBufCodecs.fromCodec(CODEC);

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof GlintState g)) return false;
            return glowing == g.glowing && glowInterp == g.glowInterp && Float.compare(glowSpeed, g.glowSpeed) == 0
                    && Objects.equals(data, g.data) && Arrays.equals(glowColors, g.glowColors);
        }
        @Override public int hashCode() {
            int h = Objects.hashCode(data);
            h = 31 * h + (glowing ? 1231 : 1237);
            h = 31 * h + Float.floatToIntBits(glowSpeed);
            h = 31 * h + (glowInterp ? 1231 : 1237);
            return h * 31 + Arrays.hashCode(glowColors);
        }
    }

    //endregion

    //region Colors
    // "RRGGBB" or "#RRGGBB" to opaque ARGB. Throws NumberFormatException on anything else.
    public static int color(String hex) {
        return Integer.parseUnsignedInt(hex.startsWith("#") ? hex.substring(1) : hex, 16) | 0xFF000000;
    }

    // The 16 named glint colors ARE Minecraft's dye colors, from DyeColor.getTextColor() so they track
    // vanilla. getTextColor() returns 0x00RRGGBB (alpha 0), but the render path multiplies colour by alpha
    // and would draw nothing, so OR in full alpha. Consumers wanting bare RGB already mask with & 0xFFFFFF.
    private static int dye(DyeColor c) { return 0xFF000000 | c.getTextColor(); }
    public static final int RED        = dye(DyeColor.RED);
    public static final int ORANGE     = dye(DyeColor.ORANGE);
    public static final int YELLOW     = dye(DyeColor.YELLOW);
    public static final int LIME       = dye(DyeColor.LIME);
    public static final int GREEN      = dye(DyeColor.GREEN);
    public static final int CYAN       = dye(DyeColor.CYAN);
    public static final int LIGHT_BLUE = dye(DyeColor.LIGHT_BLUE);
    public static final int BLUE       = dye(DyeColor.BLUE);
    public static final int PURPLE     = dye(DyeColor.PURPLE);
    public static final int MAGENTA    = dye(DyeColor.MAGENTA);
    public static final int PINK       = dye(DyeColor.PINK);
    public static final int BROWN      = dye(DyeColor.BROWN);
    public static final int WHITE      = dye(DyeColor.WHITE);
    public static final int LIGHT_GRAY = dye(DyeColor.LIGHT_GRAY);
    public static final int GRAY       = dye(DyeColor.GRAY);
    public static final int BLACK      = dye(DyeColor.BLACK);

    public static final int[] VIBRANT_COLORS = {
            RED, ORANGE, YELLOW, LIME, GREEN, CYAN, LIGHT_BLUE, BLUE, PURPLE, MAGENTA, PINK
    };

    public static final int[] ALL_COLORS = {
            RED, ORANGE, YELLOW, LIME, GREEN, CYAN, LIGHT_BLUE, BLUE, PURPLE, MAGENTA, PINK,
            BROWN, WHITE, LIGHT_GRAY, GRAY, BLACK
    };
    //endregion

    //region Designs
    public static ResourceLocation res(String path) {
        return ResourceLocation.fromNamespaceAndPath(MOD_ID, path);
    }

    /** Resolves a design <em>name</em> (as stored on a Trim / typed in a command / shown in the picker) to
     *  its design {@link ResourceLocation}. Handles the {@code vanilla} sentinel and {@code namespace:name}
     *  qualified names; everything else maps to {@code <ns>:textures/glint/<name>.png}. Uses tryParse (not the
     *  throwing factory) so a malformed remote name falls back to vanilla instead of crashing the server tick. */
    public static ResourceLocation designFromName(@Nullable String name) {
        if (name == null) return VANILLA;
        if ("vanilla".equals(name)) return VANILLA;
        if ("chromatic".equals(name)) return CHROMATIC;
        int c = name.indexOf(':');
        ResourceLocation id = c >= 0
                ? ResourceLocation.tryParse(name.substring(0, c) + ":" + DESIGN_PATH_PREFIX + name.substring(c + 1) + DESIGN_PATH_SUFFIX)
                : ResourceLocation.tryParse(MOD_ID + ":" + DESIGN_PATH_PREFIX + name + DESIGN_PATH_SUFFIX);
        return id != null ? id : VANILLA;
    }

    private static final String DESIGN_PATH_PREFIX = "textures/glint/";
    private static final String DESIGN_PATH_SUFFIX = ".png";

    // Inverse of designFromName. Store, compare and send designs by name only through this pair, on both
    // sides, so a namespaced design is the same string everywhere.
    public static String designName(ResourceLocation design) {
        if (VANILLA.equals(design)) return "vanilla";
        if (CHROMATIC.equals(design)) return "chromatic";
        String path = design.getPath();
        String name = path.startsWith(DESIGN_PATH_PREFIX) && path.endsWith(DESIGN_PATH_SUFFIX)
                ? path.substring(DESIGN_PATH_PREFIX.length(), path.length() - DESIGN_PATH_SUFFIX.length())
                : path;
        return MOD_ID.equals(design.getNamespace()) ? name : design.getNamespace() + ":" + name;
    }

    // Seed 0 means unseeded.
    public static int randomChromaticSeed() {
        int s;
        do { s = ThreadLocalRandom.current().nextInt(); } while (s == 0);
        return s;
    }

    public static boolean isChromatic(ResourceLocation design) { return CHROMATIC.equals(design); }
    public static boolean isChromatic(Layer layer) { return layer != null && CHROMATIC.equals(layer.design()); }

    /** Re-uses the seed already stored on {@code existing} for any incoming unseeded chromatic layer at the
     *  same index, so re-writing an item (a trim colour/speed edit, a no-op refresh) keeps its oil-slick
     *  pattern instead of dropping the seed. Does NOT roll fresh seeds: that happens once at commit
     *  ({@link #ensureChromaticSeeds}) so editor/table PREVIEWS (which re-build their stack every frame from
     *  unseeded layers) stay seed-stable and don't flicker. */
    private static Layer[] carryChromaticSeeds(Layer[] layers, @Nullable GlintState existing) {
        if (existing == null || existing.data() == null) return layers;
        Layer[] oldL = existing.data().layers();
        Layer[] out = layers;
        for (int i = 0; i < layers.length && i < oldL.length; i++) {
            Layer l = layers[i];
            if (isChromatic(l) && l.seed() == 0 && isChromatic(oldL[i]) && oldL[i].seed() != 0) {
                if (out == layers) out = layers.clone();
                out[i] = l.withSeed(oldL[i].seed());
            }
        }
        return out;
    }

    // Call server-side where layers are committed.
    public static Layer[] ensureChromaticSeeds(Layer[] layers) {
        Layer[] out = layers;
        for (int i = 0; i < layers.length; i++) {
            Layer l = layers[i];
            if (isChromatic(l) && l.seed() == 0) {
                if (out == layers) out = layers.clone();
                out[i] = l.withSeed(randomChromaticSeed());
            }
        }
        return out;
    }

    public static final ResourceLocation VANILLA    = ResourceLocation.fromNamespaceAndPath("minecraft", "textures/misc/enchanted_glint_item.png");
    // No PNG: the chromatic shader draws per-seed noise tinted by the layer's colors.
    public static final ResourceLocation CHROMATIC  = res("chromatic");
    public static final ResourceLocation ARCS      = res("textures/glint/arcs.png");
    public static final ResourceLocation AURORA    = res("textures/glint/aurora.png");
    public static final ResourceLocation BLOBS     = res("textures/glint/blobs.png");
    public static final ResourceLocation CASCADE   = res("textures/glint/cascade.png");
    public static final ResourceLocation CHECKER   = res("textures/glint/checker.png");
    public static final ResourceLocation CHEVRON   = res("textures/glint/chevron.png");
    public static final ResourceLocation CORAL     = res("textures/glint/coral.png");
    public static final ResourceLocation CRACKS    = res("textures/glint/cracks.png");
    public static final ResourceLocation CROSSHATCH = res("textures/glint/crosshatch.png");
    public static final ResourceLocation CRYSTAL   = res("textures/glint/crystal.png");
    public static final ResourceLocation DEBRIS    = res("textures/glint/debris.png");
    public static final ResourceLocation DIAMONDS  = res("textures/glint/diamonds.png");
    public static final ResourceLocation DUNES     = res("textures/glint/dunes.png");
    public static final ResourceLocation EMBER     = res("textures/glint/ember.png");
    public static final ResourceLocation FEATHER   = res("textures/glint/feather.png");
    public static final ResourceLocation FIRE      = res("textures/glint/fire.png");
    public static final ResourceLocation FROST     = res("textures/glint/frost.png");
    public static final ResourceLocation GLITCH    = res("textures/glint/glitch.png");
    public static final ResourceLocation GLOW      = res("textures/glint/glow.png");
    public static final ResourceLocation GRID      = res("textures/glint/grid.png");
    public static final ResourceLocation HALO      = res("textures/glint/halo.png");
    public static final ResourceLocation HEXAGON   = res("textures/glint/hexagon.png");
    public static final ResourceLocation LIGHTNING = res("textures/glint/lightning.png");
    public static final ResourceLocation MARBLE    = res("textures/glint/marble.png");
    public static final ResourceLocation MATRIX    = res("textures/glint/matrix.png");
    public static final ResourceLocation MESH      = res("textures/glint/mesh.png");
    public static final ResourceLocation MOSAIC    = res("textures/glint/mosaic.png");
    public static final ResourceLocation NET       = res("textures/glint/net.png");
    public static final ResourceLocation OIL       = res("textures/glint/oil.png");
    public static final ResourceLocation PETAL     = res("textures/glint/petal.png");
    public static final ResourceLocation PLASMA    = res("textures/glint/plasma.png");
    public static final ResourceLocation PLATE     = res("textures/glint/plate.png");
    public static final ResourceLocation PRISM     = res("textures/glint/prism.png");
    public static final ResourceLocation PULSE     = res("textures/glint/pulse.png");
    public static final ResourceLocation RIPPLE    = res("textures/glint/ripple.png");
    public static final ResourceLocation SAND      = res("textures/glint/sand.png");
    public static final ResourceLocation SCALES    = res("textures/glint/scales.png");
    public static final ResourceLocation SHEEN     = res("textures/glint/sheen.png");
    public static final ResourceLocation SHIMMER   = res("textures/glint/shimmer.png");
    public static final ResourceLocation SILK      = res("textures/glint/silk.png");
    public static final ResourceLocation SLASH     = res("textures/glint/slash.png");
    public static final ResourceLocation SMOKE     = res("textures/glint/smoke.png");
    public static final ResourceLocation SOLID     = res("textures/glint/solid.png");
    public static final ResourceLocation SPARKLE   = res("textures/glint/sparkle.png");
    public static final ResourceLocation STARS     = res("textures/glint/stars.png");
    public static final ResourceLocation STATIC    = res("textures/glint/static.png");
    public static final ResourceLocation STRIPES   = res("textures/glint/stripes.png");
    public static final ResourceLocation SWIRL     = res("textures/glint/swirl.png");
    public static final ResourceLocation TIDE      = res("textures/glint/tide.png");
    public static final ResourceLocation TILE      = res("textures/glint/tile.png");
    public static final ResourceLocation VEIN      = res("textures/glint/vein.png");
    public static final ResourceLocation WAVE      = res("textures/glint/wave.png");
    public static final ResourceLocation WEAVE     = res("textures/glint/weave.png");
    public static final ResourceLocation ZIGZAG    = res("textures/glint/zigzag.png");

    public static final ResourceLocation[] PATTERNS = {
            VANILLA, CHROMATIC,
            ARCS, AURORA, BLOBS, CASCADE, CHECKER, CHEVRON, CORAL, CRACKS,
            CROSSHATCH, CRYSTAL, DEBRIS, DIAMONDS, DUNES, EMBER, FEATHER, FIRE,
            FROST, GLITCH, GLOW, GRID, HALO, HEXAGON, LIGHTNING, MARBLE,
            MATRIX, MESH, MOSAIC, NET, OIL, PETAL, PLASMA, PLATE,
            PRISM, PULSE, RIPPLE, SAND, SCALES, SHEEN, SHIMMER, SILK,
            SLASH, SMOKE, SOLID, SPARKLE, STARS, STATIC, STRIPES, SWIRL,
            TIDE, TILE, VEIN, WAVE, WEAVE, ZIGZAG
    };
    //endregion

    //region Item glint
    @Nullable
    public static Data read(ItemStack stack) {
        GlintProfiler.count(GlintProfiler.Stat.READ);
        return ownData(stack);
    }

    @Nullable
    private static Data ownData(ItemStack stack) {
        GlintState state = stack.get(CustomGlintComponents.GLINT.get());
        return state == null ? null : state.data();
    }

    /** Render-side read: the stack's own glint, else the type-wide glint for its item ({@link #getItemGlint}).
     *  Only the render paths call this. Server logic uses {@link #read}, which never falls back, so a type-wide
     *  glint is never written to the component, copied by a recipe, or counted by the Glint Table. */
    @Nullable
    public static Data readForRender(ItemStack stack) {
        GlintProfiler.count(GlintProfiler.Stat.READ_FOR_RENDER);
        Data own = ownData(stack);
        return own != null ? own : getItemGlint(stack.getItem());
    }

    private static GlintState stateOrEmpty(ItemStack stack) {
        GlintState s = stack.get(CustomGlintComponents.GLINT.get());
        return s == null ? GlintState.EMPTY : s;
    }

    /** Sets the glint component, or removes it when the result is empty, so a cleared item carries no
     *  component at all (matching the old "remove the tag" behaviour and keeping stacks value-equal). */
    private static void setState(ItemStack stack, GlintState state) {
        if (stack.isEmpty()) return; // ItemStack.EMPTY is shared, and set() has no guard of its own
        GlintProfiler.count(GlintProfiler.Stat.WRITE);
        if (state.isEmpty()) stack.remove(CustomGlintComponents.GLINT.get());
        else stack.set(CustomGlintComponents.GLINT.get(), state);
    }

    public static boolean has(ItemStack stack) {
        GlintState state = stack.get(CustomGlintComponents.GLINT.get());
        return state != null && !state.isEmpty();
    }

    public static void write(ItemStack stack, Layer[] layers) {
        GlintState s = stateOrEmpty(stack);
        layers = carryChromaticSeeds(layers, s);
        // write() overwrites the glint layers but preserves any glow state already on the stack (glint and
        // glow are independent, so applying a new Glint Trim must not nuke a Glow Trim's colors).
        setState(stack, new GlintState(new Data(layers), s.glowing(), s.glowColors(), s.glowSpeed(), s.glowInterp()));
    }

    public static void write(ItemStack stack, ResourceLocation design, int[] colors, float speed, boolean interpolate, float patternScale, boolean simultaneous) {
        write(stack, new Layer[]{ new Layer(design, colors, speed, interpolate, patternScale, simultaneous) });
    }

    public static void write(ItemStack stack, ResourceLocation design, int[] colors, float speed, boolean interpolate, float patternScale, boolean simultaneous, int scrollDir, float scrollOffset) {
        write(stack, new Layer[]{ new Layer(design, colors, speed, interpolate, patternScale, simultaneous, scrollDir, scrollOffset) });
    }

    public static void write(ItemStack stack, ResourceLocation design, int[] colors, float speed, boolean interpolate, float patternScale, boolean simultaneous, int scrollDir, float scrollOffset, int seed) {
        write(stack, new Layer[]{ new Layer(design, colors, speed, interpolate, patternScale, simultaneous, scrollDir, scrollOffset, seed) });
    }

    public static void write(ItemStack stack, ResourceLocation design, int[] colors) {
        write(stack, design, colors, 1.0f, true, 1.0f, true);
    }

    public static void write(ItemStack stack, ResourceLocation design, int color) {
        write(stack, design, new int[]{color}, 1.0f, true, 1.0f, true);
    }

    public static void remove(ItemStack stack) {
        stack.remove(CustomGlintComponents.GLINT.get());
    }

    // Trim glint
    // Drawn only on the texels of the piece's vanilla armor trim, and the piece's own glint stays off them.
    // Its own component (TRIM_GLINT), so writing, removing or counting the piece's glint never touches it.
    // Does nothing on a piece with no trim.
    @Nullable
    public static Data readTrim(ItemStack stack) {
        return stack.get(CustomGlintComponents.TRIM_GLINT.get());
    }
    public static boolean hasTrim(ItemStack stack) {
        return stack.has(CustomGlintComponents.TRIM_GLINT.get());
    }
    public static void writeTrim(ItemStack stack, Layer[] layers) {
        if (layers == null || layers.length == 0) { removeTrim(stack); return; }
        if (stack.isEmpty()) return; // as in setState
        Data old = readTrim(stack);
        layers = carryChromaticSeeds(layers, old == null ? null : new GlintState(old, false, EMPTY_COLORS, 1.0f, true));
        GlintProfiler.count(GlintProfiler.Stat.WRITE);
        stack.set(CustomGlintComponents.TRIM_GLINT.get(), new Data(layers));
    }
    public static void removeTrim(ItemStack stack) {
        stack.remove(CustomGlintComponents.TRIM_GLINT.get());
    }

    public static boolean isGlowing(ItemStack stack) {
        if (stack.isEmpty()) return false;
        GlintState state = stack.get(CustomGlintComponents.GLINT.get());
        return state != null && state.glowing();
    }

    public static void setGlowing(ItemStack stack, boolean glowing) {
        GlintState s = stateOrEmpty(stack);
        setState(stack, new GlintState(s.data(), glowing, s.glowColors(), s.glowSpeed(), s.glowInterp()));
    }

    public static boolean hasGlowEffect(ItemStack stack) {
        if (stack.isEmpty()) return false;
        GlintState state = stack.get(CustomGlintComponents.GLINT.get());
        return state != null && (state.glowing() || state.glowColors().length > 0);
    }

    public static int[] getGlowColors(ItemStack stack) {
        if (stack.isEmpty()) return EMPTY_COLORS;
        GlintState state = stack.get(CustomGlintComponents.GLINT.get());
        return state == null ? EMPTY_COLORS : state.glowColors();
    }

    public static boolean hasGlowColors(ItemStack stack) {
        return getGlowColors(stack).length > 0;
    }

    public static void setGlowColors(ItemStack stack, int[] colors) {
        if (colors == null) { clearGlowColors(stack); return; }
        GlintState s = stateOrEmpty(stack);
        setState(stack, new GlintState(s.data(), true, capColors(colors), s.glowSpeed(), s.glowInterp()));
    }

    public static void clearGlowColors(ItemStack stack) {
        GlintState s = stack.get(CustomGlintComponents.GLINT.get());
        if (s == null || s.glowColors().length == 0) return;
        setState(stack, new GlintState(s.data(), s.glowing(), EMPTY_COLORS, s.glowSpeed(), s.glowInterp()));
    }

    public static float getGlowSpeed(ItemStack stack) {
        return stateOrEmpty(stack).glowSpeed();
    }

    public static boolean getGlowInterpolate(ItemStack stack) {
        return stateOrEmpty(stack).glowInterp();
    }

    // On a stack with no glint or glow this stores nothing (GlintState.isEmpty ignores these fields).
    public static void setGlowAnim(ItemStack stack, float speed, boolean interpolate) {
        GlintState s = stateOrEmpty(stack);
        setState(stack, new GlintState(s.data(), s.glowing(), s.glowColors(), speed, interpolate));
    }

    public static ItemStack glinted(Item item, ResourceLocation design, int[] colors, float speed, boolean interpolate, float patternScale, boolean simultaneous) {
        ItemStack stack = new ItemStack(item);
        write(stack, design, colors, speed, interpolate, patternScale, simultaneous);
        return stack;
    }

    public static ItemStack glinted(Item item, ResourceLocation design, int[] colors) {
        return glinted(item, design, colors, 1.0f, true, 1.0f, true);
    }

    public static ItemStack glinted(Item item, ResourceLocation design, int color) {
        return glinted(item, design, new int[]{color}, 1.0f, true, 1.0f, true);
    }

    //endregion

    //region Auto-apply registries
    private static void applyFrom(Map<Item, Data> registry, ItemStack stack) {
        Data data = registry.get(stack.getItem());
        if (data == null) return;
        write(stack, data.layers());
    }

    private static Data singleLayer(ResourceLocation design, int[] colors, float speed, boolean interpolate,
                                    float patternScale, boolean simultaneous) {
        return new Data(new Layer[]{ new Layer(design, colors, speed, interpolate, patternScale, simultaneous) });
    }

    private static void putGlint(Map<Item, Data> registry, Item item, ResourceLocation design, int[] colors,
                                 float speed, boolean interpolate, float patternScale, boolean simultaneous) {
        registry.put(item, singleLayer(design, colors, speed, interpolate, patternScale, simultaneous));
    }

    public static final Map<Item, Data> CRAFT_GLINTS = new ConcurrentHashMap<>();

    public static void registerCraftGlint(Item item, ResourceLocation design, int[] colors, float speed, boolean interpolate, float patternScale, boolean simultaneous) {
        putGlint(CRAFT_GLINTS, item, design, colors, speed, interpolate, patternScale, simultaneous);
    }

    public static void registerCraftGlint(Item item, ResourceLocation design, int[] colors) {
        registerCraftGlint(item, design, colors, 1.0f, true, 1.0f, true);
    }

    public static void applyCraftGlint(ItemStack stack) {
        applyFrom(CRAFT_GLINTS, stack);
    }

    public static final Map<Item, Data> FISHING_GLINTS = new ConcurrentHashMap<>();

    public static void registerFishingGlint(Item item, ResourceLocation design, int[] colors, float speed, boolean interpolate, float patternScale, boolean simultaneous) {
        putGlint(FISHING_GLINTS, item, design, colors, speed, interpolate, patternScale, simultaneous);
    }

    public static void registerFishingGlint(Item item, ResourceLocation design, int[] colors) {
        registerFishingGlint(item, design, colors, 1.0f, true, 1.0f, true);
    }

    public static void applyFishingGlint(ItemStack stack) {
        applyFrom(FISHING_GLINTS, stack);
    }

    public static final Map<Item, Data> MOB_DROP_GLINTS = new ConcurrentHashMap<>();

    public static void registerMobDropGlint(Item item, ResourceLocation design, int[] colors, float speed, boolean interpolate, float patternScale, boolean simultaneous) {
        putGlint(MOB_DROP_GLINTS, item, design, colors, speed, interpolate, patternScale, simultaneous);
    }

    public static void registerMobDropGlint(Item item, ResourceLocation design, int[] colors) {
        registerMobDropGlint(item, design, colors, 1.0f, true, 1.0f, true);
    }

    public static void applyMobDropGlint(ItemStack stack) {
        applyFrom(MOB_DROP_GLINTS, stack);
    }

    public static final Map<ResourceLocation, Map<Item, Data>> LOOT_GLINTS = new ConcurrentHashMap<>();

    public static void registerLootGlint(ResourceLocation lootTable, Item item, ResourceLocation design, int[] colors, float speed, boolean interpolate, float patternScale, boolean simultaneous) {
        putGlint(LOOT_GLINTS.computeIfAbsent(lootTable, k -> new ConcurrentHashMap<>()), item, design, colors, speed, interpolate, patternScale, simultaneous);
    }

    public static void registerLootGlint(ResourceLocation lootTable, Item item, ResourceLocation design, int[] colors) {
        registerLootGlint(lootTable, item, design, colors, 1.0f, true, 1.0f, true);
    }

    //endregion

    //region Item-type glints
    // Every stack of a registered item renders with its glint, with nothing written to the component: /give,
    // creative, other mods' loot and items that existed before the registration all show it. A stack's own
    // glint always wins. Read only through readForRender, so it is render-side only (layers, no glow outline).
    //
    // Two sources. ITEM_GLINTS is the public registry for mods, filled from code at load. The rule map is
    // owned by the full mod's /glint rule item command: the server syncs it to each client, which replaces it
    // wholesale through setRuleItemGlints. Rules take precedence, so a pack author can override a mod.

    public static final Map<Item, Data> ITEM_GLINTS = new ConcurrentHashMap<>();

    public static void registerItemGlint(Item item, Data data) {
        ITEM_GLINTS.put(item, data);
    }

    public static void registerItemGlint(Item item, ResourceLocation design, int[] colors) {
        registerItemGlint(item, singleLayer(design, colors, 1.0f, true, 1.0f, true));
    }

    /** Synced copy of the server's item rules. Replaced, never mutated, so the render thread can read it while
     *  a sync lands without locking. */
    private static volatile Map<Item, Data> ruleItemGlints = Map.of();

    public static void setRuleItemGlints(Map<Item, Data> glints) {
        ruleItemGlints = Map.copyOf(glints);
    }

    @Nullable
    public static Data getItemGlint(Item item) {
        Data rule = ruleItemGlints.get(item);
        return rule != null ? rule : ITEM_GLINTS.get(item);
    }

    //endregion

    //region Entity glint
    // Per-instance state is the synced ENTITY_GLINT attachment; writing it server-side syncs to trackers.
    // ENTITY_GLINTS is the type-wide fallback for an entity with no state of its own.
    public static final Map<EntityType<?>, Data> ENTITY_GLINTS = new ConcurrentHashMap<>();

    public static void registerEntityGlint(EntityType<?> type, Data data) {
        ENTITY_GLINTS.put(type, data);
    }

    public static void registerEntityGlint(EntityType<?> type, ResourceLocation design, int[] colors) {
        registerEntityGlint(type, singleLayer(design, colors, 1.0f, true, 1.0f, true));
    }

    @Nullable
    public static Data getEntityGlint(EntityType<?> type) {
        return ENTITY_GLINTS.get(type);
    }

    private static GlintState entityState(LivingEntity entity) {
        GlintState s = entity.getExistingDataOrNull(CustomGlintComponents.ENTITY_GLINT);
        return s == null ? GlintState.EMPTY : s;
    }

    private static void setEntityState(LivingEntity entity, GlintState state) {
        GlintProfiler.count(GlintProfiler.Stat.WRITE);
        if (state.isEmpty()) entity.removeData(CustomGlintComponents.ENTITY_GLINT);
        else entity.setData(CustomGlintComponents.ENTITY_GLINT, state);
    }

    @Nullable
    public static Data readEntity(LivingEntity entity) {
        return entityState(entity).data();
    }

    public static boolean hasEntity(LivingEntity entity) {
        return !entityState(entity).isEmpty();
    }

    public static void writeEntity(LivingEntity entity, Layer[] layers) {
        GlintState cur = entityState(entity);
        setEntityState(entity, new GlintState(new Data(layers), cur.glowing(), cur.glowColors(), cur.glowSpeed(), cur.glowInterp()));
    }

    public static void removeEntity(LivingEntity entity) {
        entity.removeData(CustomGlintComponents.ENTITY_GLINT);
    }

    public static boolean isEntityGlowing(LivingEntity entity) {
        return entityState(entity).glowing();
    }

    public static void setEntityGlowing(LivingEntity entity, boolean glowing) {
        GlintState cur = entityState(entity);
        setEntityState(entity, new GlintState(cur.data(), glowing, cur.glowColors(), cur.glowSpeed(), cur.glowInterp()));
    }

    public static int[] getEntityGlowColors(LivingEntity entity) {
        return entityState(entity).glowColors();
    }

    public static boolean hasEntityGlowColors(LivingEntity entity) {
        return getEntityGlowColors(entity).length > 0;
    }

    public static void setEntityGlowColors(LivingEntity entity, int[] colors) {
        if (colors == null) { clearEntityGlowColors(entity); return; }
        GlintState cur = entityState(entity);
        setEntityState(entity, new GlintState(cur.data(), true, capColors(colors), cur.glowSpeed(), cur.glowInterp()));
    }

    public static void clearEntityGlowColors(LivingEntity entity) {
        GlintState cur = entityState(entity);
        if (cur.glowColors().length == 0) return;
        setEntityState(entity, new GlintState(cur.data(), cur.glowing(), EMPTY_COLORS, cur.glowSpeed(), cur.glowInterp()));
    }

    //endregion

    //region CompoundTag bridge
    // Item and entity tags share one shape, so a mob's glint copies onto an item and back.

    private static CompoundTag stateToTag(GlintState state) {
        if (state.isEmpty()) return new CompoundTag();
        return (CompoundTag) GlintState.CODEC.encodeStart(NbtOps.INSTANCE, state).getOrThrow();
    }

    private static GlintState stateFromTag(@Nullable CompoundTag tag) {
        if (tag == null || tag.isEmpty()) return GlintState.EMPTY;
        return GlintState.CODEC.parse(NbtOps.INSTANCE, tag).result().orElse(GlintState.EMPTY);
    }

    public static CompoundTag itemGlintTag(ItemStack stack) {
        return stateToTag(stateOrEmpty(stack));
    }

    public static CompoundTag entityGlintTag(LivingEntity entity) {
        return stateToTag(entityState(entity));
    }

    public static void writeEntityTag(LivingEntity entity, @Nullable CompoundTag glintTag) {
        setEntityState(entity, stateFromTag(glintTag));
    }

    public static void writeItemTag(ItemStack stack, @Nullable CompoundTag glintTag) {
        setState(stack, stateFromTag(glintTag));
    }

    @Nullable
    public static Data fromTag(@Nullable CompoundTag glintTag) {
        return stateFromTag(glintTag).data();
    }

    public static boolean tagGlowing(@Nullable CompoundTag glintTag) {
        return stateFromTag(glintTag).glowing();
    }

    public static int[] tagGlowColors(@Nullable CompoundTag glintTag) {
        return stateFromTag(glintTag).glowColors();
    }

    public static CompoundTag toTag(Layer[] layers) {
        return stateToTag(new GlintState(new Data(layers), false, EMPTY_COLORS, 1.0f, true));
    }
    //endregion
}
