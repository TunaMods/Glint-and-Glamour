package net.tunamods.customglint.module.item;

import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.CustomModelData;
import net.minecraft.world.item.component.TooltipDisplay;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLEnvironment;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.client.ClientInput;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

public class GlintTrimItem extends Item {
    // ARGB per DyeColor ordinal: WHITE ORANGE MAGENTA LIGHT_BLUE YELLOW LIME PINK
    //                             GRAY  LIGHT_GRAY CYAN PURPLE BLUE BROWN GREEN RED BLACK
    public static final int[] DYE_COLORS = {
        0xFFF9FFFE, 0xFFFF8000, 0xFFFF00FF, 0xFF00AAFF, 0xFFFFFF00, 0xFF00FF00, 0xFFFF80A0,
        0xFF808080, 0xFFAAAAAA, 0xFF00FFFF, 0xFF8800CC, 0xFF0000FF, 0xFF885522, 0xFF008800,
        0xFFFF0000, 0xFF000000
    };

    public static final List<String> PATTERNS = new ArrayList<>(List.of(
        "arcs", "aurora", "blobs", "cascade", "checker", "chevron", "coral", "cracks",
        "crosshatch", "crystal", "debris", "diamonds", "dunes", "ember", "feather", "fire",
        "frost", "glitch", "glow", "grid", "halo", "hexagon", "lightning", "marble",
        "matrix", "mesh", "mosaic", "net", "oil", "petal", "plasma", "plate",
        "prism", "pulse", "ripple", "sand", "scales", "sheen", "shimmer", "silk",
        "slash", "smoke", "solid", "sparkle", "stars", "static", "stripes", "swirl",
        "tide", "tile", "vanilla", "vein", "wave", "weave", "zigzag", "chromatic"
    ));

    public GlintTrimItem(Properties pProperties) {
        super(pProperties);
    }

    // The Trim's editable config (pattern/colors/speed/scale/glowing) is a typed data component
    // (ModComponents.TRIM), independent of the preview glint CustomGlint stores in its own glint
    // component. CustomModelData (set in setPattern) is vanilla's own component.

    private static ModComponents.TrimConfig cfg(ItemStack stack) {
        ModComponents.TrimConfig c = stack.get(ModComponents.TRIM.get());
        return c == null ? ModComponents.TrimConfig.EMPTY : c;
    }

    private static void setCfg(ItemStack stack, ModComponents.TrimConfig c) {
        stack.set(ModComponents.TRIM.get(), c);
    }

    /** Procedural-chromatic seed (0 = not a chromatic trim / not yet rolled). */
    public static int getSeed(ItemStack stack) {
        return cfg(stack).seed();
    }

    /** Forces the trim's stored seed (keeps the TrimConfig in sync with a glint Data written separately,
     *  e.g. the give-trim packet that overwrites the Data with seeded layers). */
    public static void setSeed(ItemStack stack, int seed) {
        ModComponents.TrimConfig c = cfg(stack);
        setCfg(stack, new ModComponents.TrimConfig(c.pattern(), c.colors(), c.speed(), c.scale(), c.scroll(), c.offset(), c.glowing(), seed));
    }

    /** The color array to bake into the preview glint: chromatic passes the raw list (an empty list renders
     *  with the white/grey/dark-grey "empty" palette, see {@code CustomGlintRenderer.CHROMATIC_EMPTY_PALETTE}),
     *  every other design needs at least one color. */
    public static int[] writeColors(Identifier pattern, int[] colors) {
        if (CustomGlint.isChromatic(pattern)) return colors;
        return colors.length > 0 ? colors : new int[]{0xFFFFFFFF};
    }

    @Nullable
    public static Identifier getPattern(ItemStack stack) {
        return cfg(stack).pattern().orElse(null);
    }

    public static void setPattern(ItemStack stack, Identifier pattern) {
        ModComponents.TrimConfig c = cfg(stack);
        // Roll a stable per-trim seed the first time a trim becomes chromatic; keep it on later edits so the
        // oil-slick pattern doesn't reshuffle every time the player dyes / re-speeds the trim.
        int seed = c.seed();
        if (CustomGlint.isChromatic(pattern) && seed == 0) seed = CustomGlint.randomChromaticSeed();
        setCfg(stack, new ModComponents.TrimConfig(Optional.of(pattern), c.colors(), c.speed(), c.scale(), c.scroll(), c.offset(), c.glowing(), seed));
        applyModelData(stack, pattern);
        rewritePreview(stack);
    }

    /** Sets the vanilla CustomModelData index from the trim's design + current glowing flag (the glowing
     *  variant sits at +1000). Shared by {@link #setPattern} and {@link #setGlowing}'s multi-layer branch,
     *  which must update the model index WITHOUT rewriting the (possibly multi-layer) preview glint Data. */
    private static void applyModelData(ItemStack stack, Identifier pattern) {
        String name = pattern.equals(CustomGlint.VANILLA) ? "vanilla" : extractPatternName(pattern);
        int idx = PATTERNS.indexOf(name);
        // +1 because CustomModelData 0 is the plain, patternless trim model.
        if (idx >= 0) stack.set(DataComponents.CUSTOM_MODEL_DATA, new CustomModelData(
                List.of((float) ((isGlowing(stack) ? 1000 : 0) + idx + 1)),
                List.of(), List.of(), List.of()));
    }

    public static int[] getColors(ItemStack stack) {
        return TrimColors.toIntArray(cfg(stack).colors());
    }

    /** Replaces the color list (and refreshes the preview glint). Used by the dye and alpha recipes. */
    public static void setColors(ItemStack stack, int[] colors) {
        ModComponents.TrimConfig c = cfg(stack);
        setCfg(stack, new ModComponents.TrimConfig(c.pattern(), TrimColors.toList(colors), c.speed(), c.scale(), c.scroll(), c.offset(), c.glowing(), c.seed()));
        rewritePreview(stack);
    }

    /** Sets the display config (pattern/speed/scale/glowing) directly, preserving the current colors and
     *  WITHOUT rewriting the preview glint, for {@code /glint extract} on a multi-layer glint, where the
     *  full multi-layer tag is copied separately and must not be clobbered by a single-layer write. */
    public static void setConfig(ItemStack stack, Identifier pattern, float speed, float scale, int scroll, float offset, boolean glowing) {
        ModComponents.TrimConfig c = cfg(stack);
        setCfg(stack, new ModComponents.TrimConfig(Optional.of(pattern), c.colors(), speed, scale, scroll, offset, glowing, c.seed()));
    }

    // A finished trim carrying every layer as given, named in nameRgb (0xRRGGBB) when name is set. With no
    // layers it is a blank trim, still named. Unseeded chromatic layers roll their own seed here.
    public static ItemStack finishedTrim(CustomGlint.Layer[] layers, boolean glowing, int[] glowColors,
                                         String name, int nameRgb) {
        ItemStack trim = new ItemStack(ModItems.GLINT_TRIM.get());
        if (layers.length > 0) {
            CustomGlint.Layer[] seeded = CustomGlint.ensureChromaticSeeds(layers);
            CustomGlint.Layer l0 = seeded[0];
            // These setters fill the TrimConfig and model index from layer 0, and each rewrites the preview as
            // one sequential layer. The full write below replaces that preview with every layer.
            for (int c : l0.colors()) addColor(trim, c);
            setSpeed(trim, l0.speed());
            setScale(trim, l0.patternScale());
            setScrollDir(trim, l0.scrollDir());
            setScrollOffset(trim, l0.scrollOffset());
            setPattern(trim, l0.design());
            setGlowing(trim, glowing);
            CustomGlint.setGlowing(trim, glowing);
            if (glowColors.length > 0) CustomGlint.setGlowColors(trim, glowColors);
            // write() keeps the glow flag and glow colours set above.
            CustomGlint.write(trim, seeded);
            // setPattern rolled its own seed for a chromatic layer 0; match it to the one just written.
            setSeed(trim, l0.seed());
        }
        if (!name.isEmpty()) {
            trim.set(DataComponents.CUSTOM_NAME,
                    Component.literal(name).withStyle(s -> s.withColor(TextColor.fromRgb(nameRgb))));
        }
        return trim;
    }

    public static boolean addColor(ItemStack stack, int color) {
        int[] current = getColors(stack);
        if (current.length >= CustomGlint.MAX_COLORS_PER_LAYER) return false;
        int[] next = Arrays.copyOf(current, current.length + 1);
        next[current.length] = color;
        setColors(stack, next);
        return true;
    }

    public static ItemStack mergeColors(ItemStack first, ItemStack second) {
        ItemStack result = first.copy();
        result.setCount(1);
        setColors(result, TrimColors.merge(getColors(first), getColors(second), CustomGlint.MAX_COLORS_PER_LAYER));
        return result;
    }

    /** Rewrites the single-layer preview glint from the stack's current TrimConfig. No-op with no pattern. */
    private static void rewritePreview(ItemStack stack) {
        Identifier pattern = getPattern(stack);
        if (pattern == null) return;
        CustomGlint.write(stack, pattern, writeColors(pattern, getColors(stack)), getSpeed(stack), true,
                getScale(stack), false, getScrollDir(stack), getScrollOffset(stack), getSeed(stack));
    }

    /** True while the stack holds at most a one-layer preview (the single-layer setters may rewrite it). */
    private static boolean isSingleLayerPreview(ItemStack stack) {
        CustomGlint.Data preview = CustomGlint.read(stack);
        return preview == null || preview.layers().length <= 1;
    }

    public static float getSpeed(ItemStack stack) {
        return cfg(stack).speed();
    }

    public static void setSpeed(ItemStack stack, float speed) {
        ModComponents.TrimConfig c = cfg(stack);
        setCfg(stack, new ModComponents.TrimConfig(c.pattern(), c.colors(), speed, c.scale(), c.scroll(), c.offset(), c.glowing(), c.seed()));
        if (isSingleLayerPreview(stack)) rewritePreview(stack);
    }

    public static boolean isGlowing(ItemStack stack) {
        return cfg(stack).glowing();
    }

    public static void setGlowing(ItemStack stack, boolean glowing) {
        ModComponents.TrimConfig c = cfg(stack);
        setCfg(stack, new ModComponents.TrimConfig(c.pattern(), c.colors(), c.speed(), c.scale(), c.scroll(), c.offset(), glowing, c.seed()));
        Identifier pattern = getPattern(stack);
        if (pattern == null) return;
        if (isSingleLayerPreview(stack)) {
            setPattern(stack, pattern); // single-layer: full rewrite (model index + preview Data)
        } else {
            // Multi-layer preview: only flip the model index; a full setPattern rewrite would drop layers 1..n.
            applyModelData(stack, pattern);
        }
    }

    public static float getScale(ItemStack stack) {
        return cfg(stack).scale();
    }

    public static void setScale(ItemStack stack, float scale) {
        ModComponents.TrimConfig c = cfg(stack);
        setCfg(stack, new ModComponents.TrimConfig(c.pattern(), c.colors(), c.speed(), scale, c.scroll(), c.offset(), c.glowing(), c.seed()));
        if (isSingleLayerPreview(stack)) rewritePreview(stack);
    }

    public static int getScrollDir(ItemStack stack) {
        return cfg(stack).scroll();
    }

    public static void setScrollDir(ItemStack stack, int scroll) {
        ModComponents.TrimConfig c = cfg(stack);
        setCfg(stack, new ModComponents.TrimConfig(c.pattern(), c.colors(), c.speed(), c.scale(), scroll, c.offset(), c.glowing(), c.seed()));
        if (isSingleLayerPreview(stack)) rewritePreview(stack);
    }

    public static float getScrollOffset(ItemStack stack) {
        return cfg(stack).offset();
    }

    public static void setScrollOffset(ItemStack stack, float offset) {
        ModComponents.TrimConfig c = cfg(stack);
        setCfg(stack, new ModComponents.TrimConfig(c.pattern(), c.colors(), c.speed(), c.scale(), c.scroll(), offset, c.glowing(), c.seed()));
        if (isSingleLayerPreview(stack)) rewritePreview(stack);
    }

    @Override
    public Component getName(ItemStack pStack) {
        Identifier pattern = getPattern(pStack);
        if (pattern == null) return super.getName(pStack);
        String prefix = isGlowing(pStack) ? "Glowing " : "";
        return Component.literal(prefix + designLabel(pattern) + " Glint Trim");
    }

    /** Display name for a design: the sentinel vanilla glint has no texture path to derive one from. */
    private static String designLabel(Identifier design) {
        return design.equals(CustomGlint.VANILLA) ? "Vanilla" : capitalize(extractPatternName(design));
    }

    @Override
    public void appendHoverText(ItemStack pStack, Item.TooltipContext pContext, TooltipDisplay pDisplay, Consumer<Component> pTooltipComponents, TooltipFlag pIsAdvanced) {
        int[] colors = getColors(pStack);
        if (isGlowing(pStack)) {
            pTooltipComponents.accept(Component.literal("Glowing, wear full set for player outline; held items glow").withStyle(ChatFormatting.YELLOW));
        }
        if (colors.length == 0) {
            pTooltipComponents.accept(Component.literal("No color, craft with a dye to add one"));
            return;
        }
        CustomGlint.Data data = CustomGlint.read(pStack);
        if (data != null && data.layers().length > 1) {
            int n = data.layers().length;
            pTooltipComponents.accept(Component.literal("Apply with Glowstone Dust at a smithing table"));
            // Dist-gate the client-only ClientInput ref so this stays server-safe.
            boolean shift = FMLEnvironment.getDist() == Dist.CLIENT && ClientInput.hasShiftDown();
            if (!shift) {
                pTooltipComponents.accept(Component.literal(n + " layers").withStyle(ChatFormatting.DARK_AQUA));
                pTooltipComponents.accept(Component.literal("Hold Shift").withStyle(ChatFormatting.GOLD));
            } else {
                for (int i = 0; i < n; i++) {
                    CustomGlint.Layer layer = data.layers()[i];
                    pTooltipComponents.accept(Component.literal("Layer " + (i + 1)).withStyle(ChatFormatting.WHITE));
                    pTooltipComponents.accept(Component.literal("  " + designLabel(layer.design())).withStyle(ChatFormatting.GRAY));
                    if (layer.colors().length > 0) pTooltipComponents.accept(colorLine("  Colors: ", layer.colors()));
                }
            }
        } else {
            pTooltipComponents.accept(Component.literal(colors.length + " color" + (colors.length > 1 ? "s" : "") + ", apply with Glowstone Dust at a smithing table"));
            float speed = getSpeed(pStack);
            float scale = getScale(pStack);
            if (speed != 1.0f) pTooltipComponents.accept(Component.literal("Speed: " + (int) speed + "×").withStyle(ChatFormatting.AQUA));
            if (scale != 1.0f) pTooltipComponents.accept(Component.literal("Scale: " + scale + "×").withStyle(ChatFormatting.AQUA));
            int scroll = getScrollDir(pStack);
            if (scroll != CustomGlint.SCROLL_E) pTooltipComponents.accept(Component.literal("Scroll: " + scrollName(scroll)).withStyle(ChatFormatting.AQUA));
            pTooltipComponents.accept(colorLine("Colors: ", colors));
        }
    }

    /** A "Colors: red, lime, ..." tooltip line, each name drawn in its own colour. Shared with
     *  {@link GlowTrimItem} and the per-layer breakdown above. */
    public static MutableComponent colorLine(String prefix, int[] colors) {
        MutableComponent line = Component.literal(prefix).withStyle(ChatFormatting.GRAY);
        for (int i = 0; i < colors.length; i++) {
            int rgb = colors[i] & 0xFFFFFF;
            if (i > 0) line = line.append(Component.literal(", ").withStyle(ChatFormatting.GRAY));
            line = line.append(Component.literal(dyeName(rgb)).withStyle(Style.EMPTY.withColor(TextColor.fromRgb(rgb))));
        }
        return line;
    }

    /** Tooltip colour name for an RGB: the mod-palette dye name if it matches one, else the {@code #RRGGBB} hex. */
    public static String dyeName(int rgb) {
        rgb &= 0xFFFFFF;
        for (int j = 0; j < DYE_COLORS.length; j++)
            if ((DYE_COLORS[j] & 0xFFFFFF) == rgb) return capitalize(DyeColor.values()[j].getName().replace("_", " "));
        return "#" + String.format("%06X", rgb);
    }

    /** Human-readable name for a {@link CustomGlint} {@code SCROLL_*} value, for tooltips/commands. */
    public static String scrollName(int scroll) {
        return switch (scroll) {
            case CustomGlint.SCROLL_STATIC -> "static";
            case CustomGlint.SCROLL_E  -> "east";
            case CustomGlint.SCROLL_NE -> "northeast";
            case CustomGlint.SCROLL_N  -> "north";
            case CustomGlint.SCROLL_NW -> "northwest";
            case CustomGlint.SCROLL_W  -> "west";
            case CustomGlint.SCROLL_SW -> "southwest";
            case CustomGlint.SCROLL_S  -> "south";
            case CustomGlint.SCROLL_SE -> "southeast";
            default -> "east";
        };
    }

    /** Localized direction name for a {@code SCROLL_*} value, for GUI labels. Keyed on the stable
     *  {@link #scrollName} code so the lang key and the command/parse name stay in lockstep. */
    public static Component scrollLabel(int scroll) {
        return Component.translatable("screen.customglint.scroll." + scrollName(scroll));
    }

    /** Inverse of {@link #scrollName}: parses a direction name to a {@code SCROLL_*} value (default East). */
    public static int scrollFromName(String name) {
        return switch (name.toLowerCase()) {
            case "static" -> CustomGlint.SCROLL_STATIC;
            case "ne", "northeast" -> CustomGlint.SCROLL_NE;
            case "n", "north" -> CustomGlint.SCROLL_N;
            case "nw", "northwest" -> CustomGlint.SCROLL_NW;
            case "w", "west" -> CustomGlint.SCROLL_W;
            case "sw", "southwest" -> CustomGlint.SCROLL_SW;
            case "s", "south" -> CustomGlint.SCROLL_S;
            case "se", "southeast" -> CustomGlint.SCROLL_SE;
            default -> CustomGlint.SCROLL_E;
        };
    }

    public static String extractPatternName(Identifier pattern) {
        String path = pattern.getPath();
        int slash = path.lastIndexOf('/');
        int dot   = path.lastIndexOf('.');
        if (dot < 0) dot = path.length();
        return path.substring(slash + 1, dot);
    }

    private static String capitalize(String s) {
        if (s.isEmpty()) return s;
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
