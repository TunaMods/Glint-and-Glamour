package net.tunamods.customglint.common;

import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import io.netty.buffer.ByteBuf;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import javax.annotation.Nullable;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

import static net.tunamods.customglint.CustomGlintMod.MOD_ID;

/**
 * Server-safe data API for Custom Glints. Item/entity glint state read/write (backed by a typed
 * {@code GlintState} data component + a synced attachment, not loose NBT), color and design constants,
 * and the auto-apply registries live here. The rendering pipeline lives in
 * {@code net.tunamods.customglint.common.client.CustomGlintRenderer} (referenced by name, not imported:
 * it is client-only, and a real symbol reference from this server-reachable class would
 * {@code ClassNotFoundException} on a dedicated server). The split exists because the old unified
 * class extended {@code RenderStateShard} and imported {@code Minecraft}/{@code RenderType}, which
 * crashed dedicated servers.
 *
 * <p>Three verb prefixes are used deliberately, and they mean different things:
 * {@code read}/{@code write} move whole state on or off a live holder (an {@code ItemStack} or a
 * {@code LivingEntity}); {@code get}/{@code set} touch a single field of that state; {@code fromTag}/
 * {@code toTag} and the {@code *GlintTag} accessors cross into the serialized {@code CompoundTag} form.
 */
public final class CustomGlint {

    private CustomGlint() {}

    private static final int[] NO_COLORS = new int[0];

    //region Layer

    // Layer.scrollDir values. STATIC freezes the animation and uses Layer.scrollOffset as a manual position.
    // The compass values go counter-clockwise from East.
    public static final int SCROLL_STATIC = 0, SCROLL_E = 1, SCROLL_NE = 2, SCROLL_N = 3, SCROLL_NW = 4,
            SCROLL_W = 5, SCROLL_SW = 6, SCROLL_S = 7, SCROLL_SE = 8;

    // Enforced at every input boundary (wand editor, packets, Layer.CODEC). The renderer cycles through them, so
    // more would never display.
    public static final int MAX_COLORS_PER_LAYER = 8;
    public static final int MAX_LAYERS = 8;

    // The primitive round-trip is spelled out because List<Integer>::toArray yields Object[], not int[].
    private static final Codec<int[]> COLOR_ARRAY_CODEC = Codec.INT.sizeLimitedListOf(MAX_COLORS_PER_LAYER).xmap(
            list -> { int[] a = new int[list.size()]; for (int n = 0; n < a.length; n++) a[n] = list.get(n); return a; },
            arr -> Arrays.stream(arr).boxed().toList());

    public record Layer(Identifier design, int[] colors, float speed, boolean interpolate, float patternScale,
                        boolean simultaneous, int scrollDir, float scrollOffset, int seed) {
        // The codec refuses to encode past the cap, so a longer layer would live fine in memory and then throw
        // EncoderException on its first component sync or save.
        public Layer {
            if (colors != null && colors.length > MAX_COLORS_PER_LAYER)
                colors = Arrays.copyOf(colors, MAX_COLORS_PER_LAYER);
        }

        public Layer(Identifier design, int[] colors, float speed, boolean interpolate, float patternScale,
                     boolean simultaneous, int scrollDir, float scrollOffset) {
            this(design, colors, speed, interpolate, patternScale, simultaneous, scrollDir, scrollOffset, 0);
        }

        public Layer(Identifier design, int[] colors, float speed, boolean interpolate, float patternScale,
                     boolean simultaneous) {
            this(design, colors, speed, interpolate, patternScale, simultaneous, SCROLL_E, 0.0f, 0);
        }

        public Layer withSeed(int seed) {
            return new Layer(design, colors, speed, interpolate, patternScale, simultaneous, scrollDir, scrollOffset, seed);
        }

        public Layer withSimultaneous(boolean simultaneous) {
            return new Layer(design, colors, speed, interpolate, patternScale, simultaneous, scrollDir, scrollOffset, seed);
        }

        // A client can send any numbers it likes. The color cap is the constructor's.
        public Layer sanitized() {
            int dir = scrollDir >= SCROLL_STATIC && scrollDir <= SCROLL_SE ? scrollDir : SCROLL_E;
            return new Layer(design, colors, clampStep(speed), interpolate, clampStep(patternScale),
                    simultaneous, dir, clampOffset(scrollOffset), seed);
        }

        public static final Codec<Layer> CODEC = RecordCodecBuilder.create(i -> i.group(
                Identifier.CODEC.fieldOf("design").forGetter(Layer::design),
                COLOR_ARRAY_CODEC.fieldOf("colors").forGetter(Layer::colors),
                Codec.FLOAT.optionalFieldOf("speed", 1.0f).forGetter(Layer::speed),
                Codec.BOOL.optionalFieldOf("interpolate", true).forGetter(Layer::interpolate),
                Codec.FLOAT.optionalFieldOf("scale", 1.0f).forGetter(Layer::patternScale),
                Codec.BOOL.optionalFieldOf("simultaneous", true).forGetter(Layer::simultaneous),
                Codec.INT.optionalFieldOf("scroll", SCROLL_E).forGetter(Layer::scrollDir),
                Codec.FLOAT.optionalFieldOf("offset", 0.0f).forGetter(Layer::scrollOffset),
                Codec.INT.optionalFieldOf("seed", 0).forGetter(Layer::seed)
        ).apply(i, Layer::new));

        // Value equality (the record default would compare the int[] by identity, breaking item
        // stacking / ItemStack.matches / recipe matching, the old NBT was value-equal).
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

    public record Data(Layer[] layers) {
        // Glow state is stored as sibling keys in the same tag, outside this codec.
        public static final Codec<Data> CODEC = Layer.CODEC.listOf().xmap(
                list -> new Data(list.toArray(new Layer[0])),
                data -> List.of(data.layers())
        ).fieldOf("layers").codec();

        @Override public boolean equals(Object o) {
            return this == o || (o instanceof Data d && Arrays.equals(layers, d.layers));
        }
        @Override public int hashCode() { return Arrays.hashCode(layers); }
    }

    /**
     * The payload of both the {@link CustomGlintComponents#GLINT} item component and the
     * {@link CustomGlintComponents#ENTITY_GLINT} entity attachment. The attachment syncs itself on write.
     */
    public record GlintState(@Nullable Data data, boolean glowing, int[] glowColors, float glowSpeed, boolean glowInterp) {
        // The same cap as Layer, for the same reason.
        public GlintState {
            if (glowColors == null) glowColors = NO_COLORS;
            else if (glowColors.length > MAX_COLORS_PER_LAYER) glowColors = Arrays.copyOf(glowColors, MAX_COLORS_PER_LAYER);
        }

        public static final GlintState EMPTY = new GlintState(null, false, NO_COLORS, 1.0f, true);

        public GlintState withData(@Nullable Data data) {
            return new GlintState(data, glowing, glowColors, glowSpeed, glowInterp);
        }

        public GlintState withGlow(boolean glowing, int[] glowColors) {
            return new GlintState(data, glowing, glowColors, glowSpeed, glowInterp);
        }

        public GlintState withGlowAnim(float glowSpeed, boolean glowInterp) {
            return new GlintState(data, glowing, glowColors, glowSpeed, glowInterp);
        }

        public boolean isEmpty() {
            // glowSpeed / glowInterp are modifiers of an existing glow, meaningless without it, so they don't
            // count toward emptiness: a stack carrying only a non-default glow speed but no glow is still empty.
            return data == null && !glowing && glowColors.length == 0;
        }

        public static final MapCodec<GlintState> MAP_CODEC = RecordCodecBuilder.mapCodec(i -> i.group(
                Data.CODEC.optionalFieldOf("glint").forGetter(s -> Optional.ofNullable(s.data())),
                Codec.BOOL.optionalFieldOf("glowing", false).forGetter(GlintState::glowing),
                COLOR_ARRAY_CODEC.optionalFieldOf("glowColors", NO_COLORS).forGetter(GlintState::glowColors),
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
        // Unboxed for the same reason as Layer.hashCode.
        @Override public int hashCode() {
            int h = Objects.hashCode(data);
            h = 31 * h + (glowing ? 1231 : 1237);
            h = 31 * h + Float.floatToIntBits(glowSpeed);
            h = 31 * h + (glowInterp ? 1231 : 1237);
            return h * 31 + Arrays.hashCode(glowColors);
        }
    }
    //endregion

    //region Glint Table cost
    // Shared so the client preview/cost readout and the server-side print charge the same materials.

    // At the 8th glass. No glass is fully opaque (255).
    public static final int GLINT_ALPHA_MIN = 32;
    private static final float OPACITY_LEVELS = 8f;
    public static final float STEP_MIN = 0.10f, STEP_MAX = 8.0f;

    // Stepper clicks from 1x: 0.10 a click below it, 0.5 above. A click costs one redstone or slime.
    public static int stepCost(float value) {
        if (value >= 1.0f) return Math.round((value - 1.0f) / 0.5f);
        return Math.round((1.0f - value) / 0.10f);
    }

    // The opacity level (0 to 8) an alpha encodes. One glass a level.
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
    //endregion

    //region Colors

    // "RRGGBB" or "#RRGGBB" to opaque ARGB.
    public static int color(String hex) {
        return Integer.parseUnsignedInt(hex.startsWith("#") ? hex.substring(1) : hex, 16) | 0xFF000000;
    }

    public static Identifier res(String path) {
        return Identifier.fromNamespaceAndPath(MOD_ID, path);
    }

    // The 16 named glint colors ARE Minecraft's dye colors, sourced from DyeColor.getTextColor()
    // (the vivid per-dye colour, already opaque ARGB) so they track vanilla instead of drifting.
    public static final int RED        = DyeColor.RED.getTextColor();
    public static final int ORANGE     = DyeColor.ORANGE.getTextColor();
    public static final int YELLOW     = DyeColor.YELLOW.getTextColor();
    public static final int LIME       = DyeColor.LIME.getTextColor();
    public static final int GREEN      = DyeColor.GREEN.getTextColor();
    public static final int CYAN       = DyeColor.CYAN.getTextColor();
    public static final int LIGHT_BLUE = DyeColor.LIGHT_BLUE.getTextColor();
    public static final int BLUE       = DyeColor.BLUE.getTextColor();
    public static final int PURPLE     = DyeColor.PURPLE.getTextColor();
    public static final int MAGENTA    = DyeColor.MAGENTA.getTextColor();
    public static final int PINK       = DyeColor.PINK.getTextColor();
    public static final int BROWN      = DyeColor.BROWN.getTextColor();
    public static final int WHITE      = DyeColor.WHITE.getTextColor();
    public static final int LIGHT_GRAY = DyeColor.LIGHT_GRAY.getTextColor();
    public static final int GRAY       = DyeColor.GRAY.getTextColor();
    public static final int BLACK      = DyeColor.BLACK.getTextColor();
    //endregion

    //region Designs

    public static final Identifier VANILLA    = Identifier.fromNamespaceAndPath("minecraft", "textures/misc/enchanted_glint_item.png");
    // Has no PNG and is never sampled as a texture: the chromatic shader makes oil-slick noise from the layer's
    // seed, tinted by its colors (a rainbow when it has none).
    public static final Identifier CHROMATIC  = res("chromatic");
    public static final Identifier ARCS      = res("textures/glint/arcs.png");
    public static final Identifier AURORA    = res("textures/glint/aurora.png");
    public static final Identifier BLOBS     = res("textures/glint/blobs.png");
    public static final Identifier CASCADE   = res("textures/glint/cascade.png");
    public static final Identifier CHECKER   = res("textures/glint/checker.png");
    public static final Identifier CHEVRON   = res("textures/glint/chevron.png");
    public static final Identifier CORAL     = res("textures/glint/coral.png");
    public static final Identifier CRACKS    = res("textures/glint/cracks.png");
    public static final Identifier CROSSHATCH = res("textures/glint/crosshatch.png");
    public static final Identifier CRYSTAL   = res("textures/glint/crystal.png");
    public static final Identifier DEBRIS    = res("textures/glint/debris.png");
    public static final Identifier DIAMONDS  = res("textures/glint/diamonds.png");
    public static final Identifier DUNES     = res("textures/glint/dunes.png");
    public static final Identifier EMBER     = res("textures/glint/ember.png");
    public static final Identifier FEATHER   = res("textures/glint/feather.png");
    public static final Identifier FIRE      = res("textures/glint/fire.png");
    public static final Identifier FROST     = res("textures/glint/frost.png");
    public static final Identifier GLITCH    = res("textures/glint/glitch.png");
    public static final Identifier GLOW      = res("textures/glint/glow.png");
    public static final Identifier GRID      = res("textures/glint/grid.png");
    public static final Identifier HALO      = res("textures/glint/halo.png");
    public static final Identifier HEXAGON   = res("textures/glint/hexagon.png");
    public static final Identifier LIGHTNING = res("textures/glint/lightning.png");
    public static final Identifier MARBLE    = res("textures/glint/marble.png");
    public static final Identifier MATRIX    = res("textures/glint/matrix.png");
    public static final Identifier MESH      = res("textures/glint/mesh.png");
    public static final Identifier MOSAIC    = res("textures/glint/mosaic.png");
    public static final Identifier NET       = res("textures/glint/net.png");
    public static final Identifier OIL       = res("textures/glint/oil.png");
    public static final Identifier PETAL     = res("textures/glint/petal.png");
    public static final Identifier PLASMA    = res("textures/glint/plasma.png");
    public static final Identifier PLATE     = res("textures/glint/plate.png");
    public static final Identifier PRISM     = res("textures/glint/prism.png");
    public static final Identifier PULSE     = res("textures/glint/pulse.png");
    public static final Identifier RIPPLE    = res("textures/glint/ripple.png");
    public static final Identifier SAND      = res("textures/glint/sand.png");
    public static final Identifier SCALES    = res("textures/glint/scales.png");
    public static final Identifier SHEEN     = res("textures/glint/sheen.png");
    public static final Identifier SHIMMER   = res("textures/glint/shimmer.png");
    public static final Identifier SILK      = res("textures/glint/silk.png");
    public static final Identifier SLASH     = res("textures/glint/slash.png");
    public static final Identifier SMOKE     = res("textures/glint/smoke.png");
    public static final Identifier SOLID     = res("textures/glint/solid.png");
    public static final Identifier SPARKLE   = res("textures/glint/sparkle.png");
    public static final Identifier STARS     = res("textures/glint/stars.png");
    public static final Identifier STATIC    = res("textures/glint/static.png");
    public static final Identifier STRIPES   = res("textures/glint/stripes.png");
    public static final Identifier SWIRL     = res("textures/glint/swirl.png");
    public static final Identifier TIDE      = res("textures/glint/tide.png");
    public static final Identifier TILE      = res("textures/glint/tile.png");
    public static final Identifier VEIN      = res("textures/glint/vein.png");
    public static final Identifier WAVE      = res("textures/glint/wave.png");
    public static final Identifier WEAVE     = res("textures/glint/weave.png");
    public static final Identifier ZIGZAG    = res("textures/glint/zigzag.png");

    public static final Identifier[] PATTERNS = {
            VANILLA, CHROMATIC,
            ARCS, AURORA, BLOBS, CASCADE, CHECKER, CHEVRON, CORAL, CRACKS,
            CROSSHATCH, CRYSTAL, DEBRIS, DIAMONDS, DUNES, EMBER, FEATHER, FIRE,
            FROST, GLITCH, GLOW, GRID, HALO, HEXAGON, LIGHTNING, MARBLE,
            MATRIX, MESH, MOSAIC, NET, OIL, PETAL, PLASMA, PLATE,
            PRISM, PULSE, RIPPLE, SAND, SCALES, SHEEN, SHIMMER, SILK,
            SLASH, SMOKE, SOLID, SPARKLE, STARS, STATIC, STRIPES, SWIRL,
            TIDE, TILE, VEIN, WAVE, WEAVE, ZIGZAG
    };

    // Saturated colors only.
    public static final int[] VIBRANT_COLORS = {
            RED, ORANGE, YELLOW, LIME, GREEN, CYAN, LIGHT_BLUE, BLUE, PURPLE, MAGENTA, PINK
    };

    public static final int[] ALL_COLORS = {
            RED, ORANGE, YELLOW, LIME, GREEN, CYAN, LIGHT_BLUE, BLUE, PURPLE, MAGENTA, PINK,
            BROWN, WHITE, LIGHT_GRAY, GRAY, BLACK
    };

    // Never 0, which means unseeded.
    public static int randomChromaticSeed() {
        int s;
        do { s = ThreadLocalRandom.current().nextInt(); } while (s == 0);
        return s;
    }

    public static boolean isChromatic(Identifier design) { return CHROMATIC.equals(design); }
    public static boolean isChromatic(Layer layer) { return layer != null && CHROMATIC.equals(layer.design()); }

    // Call server-side where layers are committed (packet handlers, the Glint Table): the editor and wire paths
    // build chromatic layers without a seed. The same array comes back when none needed one.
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

    // A design name as stored on a trim, typed in a command or shown in the picker. "vanilla" and "chromatic" are
    // sentinels and namespace:name is allowed. A malformed name gives VANILLA.
    public static Identifier designFromName(@Nullable String name) {
        if (name == null) return VANILLA;
        if ("vanilla".equals(name)) return VANILLA;
        if ("chromatic".equals(name)) return CHROMATIC;
        // tryParse (not the throwing fromNamespaceAndPath), this runs server-side on remote-controlled
        // strings (e.g. GlintGiveDesignPacket), so a malformed name must fall back, never crash the tick.
        int c = name.indexOf(':');
        Identifier id = c >= 0
                ? Identifier.tryParse(name.substring(0, c) + ":" + DESIGN_PATH_PREFIX + name.substring(c + 1) + DESIGN_PATH_SUFFIX)
                : Identifier.tryParse(MOD_ID + ":" + DESIGN_PATH_PREFIX + name + DESIGN_PATH_SUFFIX);
        return id != null ? id : VANILLA;
    }

    private static final String DESIGN_PATH_PREFIX = "textures/glint/";
    private static final String DESIGN_PATH_SUFFIX = ".png";

    // Inverse of designFromName. Store, compare and send designs by name only through this pair, on both
    // sides, so a namespaced design is the same string everywhere.
    public static String designName(Identifier design) {
        if (VANILLA.equals(design)) return "vanilla";
        if (CHROMATIC.equals(design)) return "chromatic";
        String path = design.getPath();
        String name = path.startsWith(DESIGN_PATH_PREFIX) && path.endsWith(DESIGN_PATH_SUFFIX)
                ? path.substring(DESIGN_PATH_PREFIX.length(), path.length() - DESIGN_PATH_SUFFIX.length())
                : path;
        return MOD_ID.equals(design.getNamespace()) ? name : design.getNamespace() + ":" + name;
    }
    //endregion

    //region Item glint
    // Item glint state is a typed GlintState data component (see GLINT); field names live in the
    // codecs (Layer.CODEC / Data.CODEC / GlintState.MAP_CODEC), no loose NBT keys. These accessors
    // keep their old signatures so callers (recipes, GUI, packets, trim items, renderer) are
    // unaffected by the storage change.

    private static GlintState itemState(ItemStack stack) {
        GlintProfiler.count(GlintProfiler.Stat.READ);
        if (stack.isEmpty()) return GlintState.EMPTY;
        GlintState s = stack.get(CustomGlintComponents.GLINT.get());
        return s == null ? GlintState.EMPTY : s;
    }

    private static void setItemState(ItemStack stack, GlintState state) {
        // ItemStack.EMPTY is one shared instance: a component written to it shows on every empty stack in the game.
        if (stack.isEmpty()) return;
        GlintProfiler.count(GlintProfiler.Stat.WRITE);
        if (state.isEmpty()) stack.remove(CustomGlintComponents.GLINT.get());
        else stack.set(CustomGlintComponents.GLINT.get(), state);
    }

    // The trim glint is drawn only on the texels of the piece's vanilla armor trim, and the piece's own glint stays off them.
    // Does nothing on a piece with no trim. Never filled in from a type-wide glint.
    @Nullable
    public static Data readTrim(ItemStack stack) {
        return stack.isEmpty() ? null : stack.get(CustomGlintComponents.TRIM_GLINT.get());
    }
    public static boolean hasTrim(ItemStack stack) {
        return readTrim(stack) != null;
    }
    public static void writeTrim(ItemStack stack, Layer[] layers) {
        if (stack.isEmpty()) return; // the shared ItemStack.EMPTY, as in setItemState
        if (layers == null || layers.length == 0) { removeTrim(stack); return; }
        stack.set(CustomGlintComponents.TRIM_GLINT.get(), new Data(layers.clone()));
    }
    public static void removeTrim(ItemStack stack) {
        stack.remove(CustomGlintComponents.TRIM_GLINT.get());
    }

    // Never null. A GlintState is an immutable value, so handing it to writeState or writeEntityState copies a
    // glint with no serialization.
    public static GlintState readState(ItemStack stack) {
        return itemState(stack);
    }

    public static void writeState(ItemStack stack, GlintState state) {
        setItemState(stack, state);
    }

    @Nullable
    public static Data read(ItemStack stack) {
        return itemState(stack).data();
    }

    // The stack's own state, with its layers filled in from the type-wide glint (getItemGlint) when it has none.
    // Glow stays the stack's own. Only the render paths call this: server logic uses readState and read, which
    // never fall back, so a type-wide glint is never written to the component, copied by a recipe or counted by
    // the Glint Table.
    public static GlintState readStateForRender(ItemStack stack) {
        GlintProfiler.count(GlintProfiler.Stat.READ_FOR_RENDER);
        GlintState own = itemState(stack);
        if (own.data() != null) return own;
        Data type = getItemGlint(stack.getItem());
        return type == null ? own : own.withData(type);
    }

    @Nullable
    public static Data readForRender(ItemStack stack) {
        return readStateForRender(stack).data();
    }

    public static boolean has(ItemStack stack) {
        return !itemState(stack).isEmpty();
    }

    // Keeps the stack's glow.
    public static void write(ItemStack stack, Layer[] layers) {
        setItemState(stack, itemState(stack).withData(new Data(layers)));
    }

    public static void write(ItemStack stack, Identifier design, int[] colors, float speed, boolean interpolate, float patternScale, boolean simultaneous) {
        write(stack, design, colors, speed, interpolate, patternScale, simultaneous, SCROLL_E, 0.0f);
    }

    public static void write(ItemStack stack, Identifier design, int[] colors, float speed, boolean interpolate,
                             float patternScale, boolean simultaneous, int scrollDir, float scrollOffset) {
        write(stack, design, colors, speed, interpolate, patternScale, simultaneous, scrollDir, scrollOffset, 0);
    }

    public static void write(ItemStack stack, Identifier design, int[] colors, float speed, boolean interpolate,
                             float patternScale, boolean simultaneous, int scrollDir, float scrollOffset, int seed) {
        write(stack, new Layer[]{ new Layer(design, colors, speed, interpolate, patternScale, simultaneous, scrollDir, scrollOffset, seed) });
    }

    public static void write(ItemStack stack, Identifier design, int[] colors) {
        write(stack, design, colors, 1.0f, true, 1.0f, true);
    }

    public static void write(ItemStack stack, Identifier design, int color) {
        write(stack, design, new int[]{color}, 1.0f, true, 1.0f, true);
    }

    public static void remove(ItemStack stack) {
        stack.remove(CustomGlintComponents.GLINT.get());
    }

    public static boolean isGlowing(ItemStack stack) {
        return itemState(stack).glowing();
    }

    public static void setGlowing(ItemStack stack, boolean glowing) {
        GlintState cur = itemState(stack);
        setItemState(stack, cur.withGlow(glowing, cur.glowColors()));
    }

    public static int[] getGlowColors(ItemStack stack) {
        return itemState(stack).glowColors();
    }

    public static boolean hasGlowColors(ItemStack stack) {
        return getGlowColors(stack).length > 0;
    }

    // Also turns glowing on.
    public static void setGlowColors(ItemStack stack, @Nullable int[] colors) {
        if (colors == null) { clearGlowColors(stack); return; }
        setItemState(stack, itemState(stack).withGlow(true, colors));
    }

    public static void clearGlowColors(ItemStack stack) {
        GlintState cur = itemState(stack);
        if (cur.glowColors().length == 0) return;
        setItemState(stack, cur.withGlow(cur.glowing(), NO_COLORS));
    }

    public static float getGlowSpeed(ItemStack stack) {
        return itemState(stack).glowSpeed();
    }

    public static boolean getGlowInterpolate(ItemStack stack) {
        return itemState(stack).glowInterp();
    }

    // Stores nothing on a stack with no glint and no glow: GlintState.isEmpty ignores these two.
    public static void setGlowAnim(ItemStack stack, float speed, boolean interpolate) {
        setItemState(stack, itemState(stack).withGlowAnim(speed, interpolate));
    }

    public static ItemStack glinted(Item item, Identifier design, int[] colors, float speed, boolean interpolate, float patternScale, boolean simultaneous) {
        ItemStack stack = new ItemStack(item);
        write(stack, design, colors, speed, interpolate, patternScale, simultaneous);
        return stack;
    }

    public static ItemStack glinted(Item item, Identifier design, int[] colors) {
        return glinted(item, design, colors, 1.0f, true, 1.0f, true);
    }

    public static ItemStack glinted(Item item, Identifier design, int color) {
        return glinted(item, design, new int[]{color}, 1.0f, true, 1.0f, true);
    }
    //endregion

    //region Auto-apply registries
    //
    // CRAFT / FISHING / MOB_DROP share one shape: a per-Item Data map with register/apply helpers. The
    // public registerX/applyX names are thin wrappers over the shared helpers so the API is unchanged.

    private static Data oneLayer(Identifier design, int[] colors, float speed, boolean interpolate, float patternScale, boolean simultaneous) {
        return new Data(new Layer[]{ new Layer(design, colors, speed, interpolate, patternScale, simultaneous) });
    }

    private static void registerGlint(Map<Item, Data> registry, Item item, Identifier design, int[] colors, float speed, boolean interpolate, float patternScale, boolean simultaneous) {
        registry.put(item, oneLayer(design, colors, speed, interpolate, patternScale, simultaneous));
    }

    private static void applyGlint(Map<Item, Data> registry, ItemStack stack) {
        Data data = registry.get(stack.getItem());
        if (data != null) write(stack, data.layers());
    }

    public static final Map<Item, Data> CRAFT_GLINTS = new ConcurrentHashMap<>();

    public static void registerCraftGlint(Item item, Identifier design, int[] colors, float speed, boolean interpolate, float patternScale, boolean simultaneous) {
        registerGlint(CRAFT_GLINTS, item, design, colors, speed, interpolate, patternScale, simultaneous);
    }

    public static void registerCraftGlint(Item item, Identifier design, int[] colors) {
        registerCraftGlint(item, design, colors, 1.0f, true, 1.0f, true);
    }

    public static void applyCraftGlint(ItemStack stack) {
        applyGlint(CRAFT_GLINTS, stack);
    }

    public static final Map<Item, Data> FISHING_GLINTS = new ConcurrentHashMap<>();

    public static void registerFishingGlint(Item item, Identifier design, int[] colors, float speed, boolean interpolate, float patternScale, boolean simultaneous) {
        registerGlint(FISHING_GLINTS, item, design, colors, speed, interpolate, patternScale, simultaneous);
    }

    public static void registerFishingGlint(Item item, Identifier design, int[] colors) {
        registerFishingGlint(item, design, colors, 1.0f, true, 1.0f, true);
    }

    public static void applyFishingGlint(ItemStack stack) {
        applyGlint(FISHING_GLINTS, stack);
    }

    public static final Map<Item, Data> MOB_DROP_GLINTS = new ConcurrentHashMap<>();

    public static void registerMobDropGlint(Item item, Identifier design, int[] colors, float speed, boolean interpolate, float patternScale, boolean simultaneous) {
        registerGlint(MOB_DROP_GLINTS, item, design, colors, speed, interpolate, patternScale, simultaneous);
    }

    public static void registerMobDropGlint(Item item, Identifier design, int[] colors) {
        registerMobDropGlint(item, design, colors, 1.0f, true, 1.0f, true);
    }

    public static void applyMobDropGlint(ItemStack stack) {
        applyGlint(MOB_DROP_GLINTS, stack);
    }

    // Loot glints key on the loot table first, so they get their own nested map rather than the shared
    // per-Item helpers above. The loot modifier walks the inner map itself.
    public static final Map<Identifier, Map<Item, Data>> LOOT_GLINTS = new ConcurrentHashMap<>();

    public static void registerLootGlint(Identifier lootTable, Item item, Identifier design, int[] colors, float speed, boolean interpolate, float patternScale, boolean simultaneous) {
        LOOT_GLINTS.computeIfAbsent(lootTable, k -> new ConcurrentHashMap<>()).put(item, oneLayer(design, colors, speed, interpolate, patternScale, simultaneous));
    }

    public static void registerLootGlint(Identifier lootTable, Item item, Identifier design, int[] colors) {
        registerLootGlint(lootTable, item, design, colors, 1.0f, true, 1.0f, true);
    }
    //endregion

    //region Item-type glints
    //
    // Every stack of a registered item renders with its glint, with nothing written to the component: /give,
    // creative, other mods' loot and items that existed before the registration all show it. A stack's own
    // glint always wins. Read only through readForRender / readStateForRender, so it is render-side only
    // (layers, no glow outline).
    //
    // Two sources. ITEM_GLINTS is the public registry for mods, filled from code at load. The rule map is
    // owned by the full mod's /glint rule item command: the server syncs it to each client, which replaces it
    // wholesale through setRuleItemGlints. Rules take precedence, so a pack author can override a mod.

    public static final Map<Item, Data> ITEM_GLINTS = new ConcurrentHashMap<>();

    public static void registerItemGlint(Item item, Data data) {
        ITEM_GLINTS.put(item, data);
    }

    public static void registerItemGlint(Item item, Identifier design, int[] colors) {
        registerItemGlint(item, oneLayer(design, colors, 1.0f, true, 1.0f, true));
    }

    // Replaced, never mutated, so the render thread can read it while a sync lands without locking.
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
    //
    // Per-instance state is the synced {@link CustomGlintComponents#ENTITY_GLINT} attachment; writing it
    // server-side auto-syncs to tracking clients and the renderer reads it directly. Type-wide defaults
    // live in ENTITY_GLINTS, consulted as a fallback when an entity has no per-instance state.

    private static GlintState entityState(LivingEntity entity) {
        GlintState s = entity.getExistingDataOrNull(CustomGlintComponents.ENTITY_GLINT);
        return s == null ? GlintState.EMPTY : s;
    }

    private static void setEntityState(LivingEntity entity, GlintState state) {
        if (state.isEmpty()) entity.removeData(CustomGlintComponents.ENTITY_GLINT);
        else entity.setData(CustomGlintComponents.ENTITY_GLINT, state);
    }

    public static GlintState readEntityState(LivingEntity entity) {
        return entityState(entity);
    }

    public static void writeEntityState(LivingEntity entity, GlintState state) {
        setEntityState(entity, state);
    }

    public static final Map<EntityType<?>, Data> ENTITY_GLINTS = new ConcurrentHashMap<>();

    public static void registerEntityGlint(EntityType<?> type, Data data) {
        ENTITY_GLINTS.put(type, data);
    }

    public static void registerEntityGlint(EntityType<?> type, Identifier design, int[] colors) {
        registerEntityGlint(type, oneLayer(design, colors, 1.0f, true, 1.0f, true));
    }

    @Nullable
    public static Data getEntityGlint(EntityType<?> type) {
        return ENTITY_GLINTS.get(type);
    }

    @Nullable
    public static Data readEntity(LivingEntity entity) {
        return entityState(entity).data();
    }

    public static boolean hasEntity(LivingEntity entity) {
        return !entityState(entity).isEmpty();
    }

    // Keeps the entity's glow.
    public static void writeEntity(LivingEntity entity, Layer[] layers) {
        setEntityState(entity, entityState(entity).withData(new Data(layers)));
    }

    public static void removeEntity(LivingEntity entity) {
        entity.removeData(CustomGlintComponents.ENTITY_GLINT);
    }

    public static boolean isEntityGlowing(LivingEntity entity) {
        return entityState(entity).glowing();
    }

    public static void setEntityGlowing(LivingEntity entity, boolean glowing) {
        GlintState cur = entityState(entity);
        setEntityState(entity, cur.withGlow(glowing, cur.glowColors()));
    }

    public static int[] getEntityGlowColors(LivingEntity entity) {
        return entityState(entity).glowColors();
    }

    public static boolean hasEntityGlowColors(LivingEntity entity) {
        return getEntityGlowColors(entity).length > 0;
    }

    // Also turns glowing on.
    public static void setEntityGlowColors(LivingEntity entity, @Nullable int[] colors) {
        if (colors == null) { clearEntityGlowColors(entity); return; }
        setEntityState(entity, entityState(entity).withGlow(true, colors));
    }

    public static void clearEntityGlowColors(LivingEntity entity) {
        GlintState cur = entityState(entity);
        if (cur.glowColors().length == 0) return;
        setEntityState(entity, cur.withGlow(cur.glowing(), NO_COLORS));
    }
    //endregion

    //region CompoundTag bridge
    // The GlintState codec driven through NbtOps, for what needs a serialized form: a stored snapshot, give NBT,
    // /data, a custom packet. To copy between an item and an entity in memory use readState and writeState, which
    // skip the encode and decode. An item tag and an entity tag share one shape.

    private static CompoundTag stateToTag(GlintState state) {
        if (state.isEmpty()) return new CompoundTag();
        return (CompoundTag) GlintState.CODEC.encodeStart(NbtOps.INSTANCE, state).getOrThrow();
    }

    private static GlintState stateFromTag(@Nullable CompoundTag tag) {
        if (tag == null || tag.isEmpty()) return GlintState.EMPTY;
        return GlintState.CODEC.parse(NbtOps.INSTANCE, tag).result().orElse(GlintState.EMPTY);
    }

    // Empty when the stack has none.
    public static CompoundTag itemGlintTag(ItemStack stack) {
        return stateToTag(itemState(stack));
    }

    public static CompoundTag entityGlintTag(LivingEntity entity) {
        return stateToTag(entityState(entity));
    }

    // An empty or null tag clears it.
    public static void writeEntityTag(LivingEntity entity, CompoundTag glintTag) {
        setEntityState(entity, stateFromTag(glintTag));
    }

    // An empty or null tag clears it.
    public static void writeItemTag(ItemStack stack, CompoundTag glintTag) {
        setItemState(stack, stateFromTag(glintTag));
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

    // No glow.
    public static CompoundTag toTag(Layer[] layers) {
        return stateToTag(GlintState.EMPTY.withData(new Data(layers)));
    }
    //endregion
}
