package net.tunamods.customglint.module.item;

import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;

import javax.annotation.Nullable;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The craftable transfer item: it carries a glint config in its own NBT (design, colors, speed, scale, scroll)
 * and hands it to a target item at a smithing table. Naming convention: {@code getX}/{@code setX} read and write
 * that NBT, and every setter re-emits the single-layer preview glint through {@link #rewritePreview} so the item
 * in hand looks like what it will apply.
 */
public class GlintTrimItem extends Item {
    public static final String PATTERN_TAG  = "pattern";
    public static final String COLORS_TAG   = "colors";
    public static final String SPEED_TAG    = "speed";
    public static final String SCALE_TAG    = "scale";
    public static final String GLOWING_TAG  = "glowing";
    public static final String SCROLL_TAG   = "scroll";
    public static final String OFFSET_TAG   = "offset";
    public static final String SEED_TAG     = "seed";

    // ARGB per DyeColor ordinal: WHITE ORANGE MAGENTA LIGHT_BLUE YELLOW LIME PINK
    //                             GRAY  LIGHT_GRAY CYAN PURPLE BLUE BROWN GREEN RED BLACK
    public static final int[] DYE_COLORS = {
        0xFFF9FFFE, 0xFFFF8000, 0xFFFF00FF, 0xFF00AAFF, 0xFFFFFF00, 0xFF00FF00, 0xFFFF80A0,
        0xFF808080, 0xFFAAAAAA, 0xFF00FFFF, 0xFF8800CC, 0xFF0000FF, 0xFF885522, 0xFF008800,
        0xFFFF0000, 0xFF000000
    };

    /** Synthetic colour a non-chromatic empty layer carries so it stays renderable (read() rejects a
     *  zero-colour non-chromatic layer). It is NOT a player-chosen colour: alpha 0xFE sits outside the
     *  discrete opacity-step alphas any real colour carries, so it stays distinguishable from a genuine
     *  full-opacity white (0xFFFFFFFF) the player picks via hex, which must survive on printed/imported
     *  trims. Renders as plain white (254/255 brightness). Tested exactly, never by RGB alone. */
    public static final int EMPTY_FILL = 0xFEFFFFFF;

    // CopyOnWriteArrayList: the datapack reload listener (CustomGlintMod) mutates this on the server
    // thread while the client thread iterates it (creative-tab build) in single-player/LAN. A plain
    // ArrayList would throw ConcurrentModificationException on the timing overlap.
    public static final List<String> PATTERNS = new CopyOnWriteArrayList<>(List.of(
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

    @Nullable
    public static ResourceLocation getPattern(ItemStack stack) {
        if (!stack.hasTag() || !stack.getTag().contains(PATTERN_TAG)) return null;
        return ResourceLocation.tryParse(stack.getTag().getString(PATTERN_TAG));
    }

    /** The color array to bake into the preview glint: chromatic passes the raw list (an empty list renders
     *  with the white/grey/dark-grey "empty" palette), every other design needs at least one color. */
    public static int[] writeColors(ResourceLocation pattern, int[] colors) {
        if (CustomGlint.isChromatic(pattern)) return colors;
        return colors.length > 0 ? colors : new int[]{EMPTY_FILL};
    }

    // A multi-layer trim's Data is authoritative; its flat tags hold only the layer being edited at print. Nothing
    // rebuilds that Data from them, and recipes that change one flat property refuse such a trim.
    public static boolean isMultiLayer(ItemStack stack) {
        CustomGlint.Data data = CustomGlint.read(stack);
        return data != null && data.layers().length > 1;
    }

    private static void rewritePreview(ItemStack stack) {
        CustomGlint.Data preview = CustomGlint.read(stack);
        if (preview != null && preview.layers().length > 1) return;
        ResourceLocation pattern = getPattern(stack);
        if (pattern == null) return;
        writePreview(stack, pattern, preview);
    }

    // The one-layer preview from the flat tags. Smooth or stepped, and simultaneous or sequential, are not flat
    // tags: they live on the layer alone, so they are taken from the layer being replaced. Writing the
    // defaults here turned a simultaneous or stepped table-printed trim back into a smooth sequential one the
    // first time a crafting recipe touched it.
    private static void writePreview(ItemStack stack, ResourceLocation pattern, @Nullable CustomGlint.Data existing) {
        boolean interpolate = true, simultaneous = false;
        if (existing != null && existing.layers().length == 1) {
            interpolate = existing.layers()[0].interpolate();
            simultaneous = existing.layers()[0].simultaneous();
        }
        CustomGlint.write(stack, pattern, writeColors(pattern, getColors(stack)), getSpeed(stack), interpolate,
                getScale(stack), simultaneous, getScrollDir(stack), getScrollOffset(stack), getSeed(stack));
    }

    // CustomModelData picks the trim's icon: glowing variants sit in the +1000 band; +1 keeps 0 meaning
    // "no override". Left alone for a design that is not in PATTERNS.
    private static void putModelData(ItemStack stack, ResourceLocation pattern, boolean glowing) {
        int idx = PATTERNS.indexOf(CustomGlint.designName(pattern));
        if (idx >= 0) stack.getOrCreateTag().putInt("CustomModelData", (glowing ? 1000 : 0) + idx + 1);
    }

    public static void setPattern(ItemStack stack, ResourceLocation pattern) {
        stack.getOrCreateTag().putString(PATTERN_TAG, pattern.toString());
        // Roll a stable per-trim seed the first time a trim becomes chromatic; keep it on later edits so the
        // oil-slick pattern doesn't reshuffle every time the player dyes / re-speeds the trim.
        if (CustomGlint.isChromatic(pattern) && getSeed(stack) == 0)
            stack.getOrCreateTag().putInt(SEED_TAG, CustomGlint.randomChromaticSeed());
        putModelData(stack, pattern, isGlowing(stack));
        writePreview(stack, pattern, CustomGlint.read(stack));
    }

    // Sets every flat build tag at once and leaves the glint alone, for a caller that writes the glint itself
    // straight after. The Glint Table's live preview does that every frame, and going through the six setters
    // meant six parses and six rewrites of a glint the next line replaced.
    public static void setBuild(ItemStack stack, int[] colors, float speed, float scale, int scrollDir,
                                float scrollOffset, boolean glowing) {
        if (colors.length > CustomGlint.MAX_COLORS_PER_LAYER)
            colors = Arrays.copyOf(colors, CustomGlint.MAX_COLORS_PER_LAYER);
        CompoundTag tag = stack.getOrCreateTag();
        tag.put(COLORS_TAG, new IntArrayTag(colors));
        tag.putFloat(SPEED_TAG, speed);
        tag.putFloat(SCALE_TAG, scale);
        tag.putInt(SCROLL_TAG, scrollDir);
        tag.putFloat(OFFSET_TAG, scrollOffset);
        tag.putBoolean(GLOWING_TAG, glowing);
        ResourceLocation pattern = getPattern(stack);
        if (pattern != null) putModelData(stack, pattern, glowing);
    }

    public static void setColors(ItemStack stack, int[] colors) {
        if (colors.length > CustomGlint.MAX_COLORS_PER_LAYER)
            colors = Arrays.copyOf(colors, CustomGlint.MAX_COLORS_PER_LAYER);
        stack.getOrCreateTag().put(COLORS_TAG, new IntArrayTag(colors));
        rewritePreview(stack);
    }

    public static ItemStack example(ResourceLocation pattern, int... colors) {
        ItemStack stack = new ItemStack(ModItems.GLINT_TRIM.get());
        // Colors in place first, so setPattern writes the preview once with all of them.
        if (colors.length > 0) {
            stack.getOrCreateTag().put(COLORS_TAG, new IntArrayTag(
                    colors.length > CustomGlint.MAX_COLORS_PER_LAYER ? Arrays.copyOf(colors, CustomGlint.MAX_COLORS_PER_LAYER) : colors));
        }
        setPattern(stack, pattern);
        return stack;
    }

    /** Procedural-chromatic seed (0 = not chromatic / not yet rolled). */
    public static int getSeed(ItemStack stack) {
        if (!stack.hasTag() || !stack.getTag().contains(SEED_TAG)) return 0;
        return stack.getTag().getInt(SEED_TAG);
    }

    public static int getScrollDir(ItemStack stack) {
        if (!stack.hasTag() || !stack.getTag().contains(SCROLL_TAG)) return CustomGlint.SCROLL_E;
        return stack.getTag().getInt(SCROLL_TAG);
    }

    public static void setScrollDir(ItemStack stack, int scrollDir) {
        stack.getOrCreateTag().putInt(SCROLL_TAG, scrollDir);
        rewritePreview(stack);
    }

    public static float getScrollOffset(ItemStack stack) {
        if (!stack.hasTag() || !stack.getTag().contains(OFFSET_TAG)) return 0.0f;
        return stack.getTag().getFloat(OFFSET_TAG);
    }

    public static void setScrollOffset(ItemStack stack, float offset) {
        stack.getOrCreateTag().putFloat(OFFSET_TAG, offset);
        rewritePreview(stack);
    }

    /** Stable internal name for a {@code SCROLL_*} value, for tooltips/commands/JSON. */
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

    /** Localized direction label for GUI buttons, keyed on the stable {@link #scrollName} code. */
    public static Component scrollLabel(int scroll) {
        return Component.translatable("screen.customglint.scroll." + scrollName(scroll));
    }

    public static int[] getColors(ItemStack stack) {
        if (!stack.hasTag() || !stack.getTag().contains(COLORS_TAG)) return new int[0];
        return stack.getTag().getIntArray(COLORS_TAG);
    }

    // Render thread. The item tint handler asks once per tinted quad, and the plain read allocates each time.
    public static int[] getBaseLayerColorsCached(ItemStack stack) {
        CustomGlint.Data data = CustomGlint.readCached(stack);
        if (data != null && data.layers().length > 0) return data.layers()[0].colors();
        return getColors(stack);
    }

    // A finished trim carrying every layer as given, named in nameRgb (0xRRGGBB) when name is set. With no
    // layers it is a blank trim, still named. Unseeded chromatic layers roll their own seed here.
    public static ItemStack finishedTrim(CustomGlint.Layer[] layers, boolean glowing, int[] glowColors,
                                         String name, int nameRgb) {
        ItemStack trim = new ItemStack(ModItems.GLINT_TRIM.get());
        if (layers.length > 0) {
            GlintProfiler.count(GlintProfiler.Stat.TRIM_BUILD);
            CustomGlint.Layer[] seeded = CustomGlint.ensureChromaticSeeds(layers);
            CustomGlint.Layer l0 = seeded[0];
            // The flat tags mirror layer 0. They go straight into the tag: each setter parses the stack's glint
            // and writes it back, and one trim took about a dozen of those before the write below replaced
            // every one of them.
            CompoundTag tag = trim.getOrCreateTag();
            int[] colors = l0.colors();
            if (colors.length > CustomGlint.MAX_COLORS_PER_LAYER) colors = Arrays.copyOf(colors, CustomGlint.MAX_COLORS_PER_LAYER);
            if (colors.length > 0) tag.put(COLORS_TAG, new IntArrayTag(colors));
            tag.putFloat(SPEED_TAG, l0.speed());
            tag.putFloat(SCALE_TAG, l0.patternScale());
            tag.putInt(SCROLL_TAG, l0.scrollDir());
            tag.putFloat(OFFSET_TAG, l0.scrollOffset());
            tag.putString(PATTERN_TAG, l0.design().toString());
            tag.putInt(SEED_TAG, l0.seed());
            tag.putBoolean(GLOWING_TAG, glowing);
            putModelData(trim, l0.design(), glowing);
            CustomGlint.write(trim, seeded);
            CustomGlint.setGlowing(trim, glowing);
            if (glowColors.length > 0) CustomGlint.setGlowColors(trim, glowColors);
        }
        if (!name.isEmpty()) trim.setHoverName(coloredName(name, nameRgb));
        return trim;
    }

    public static boolean addColor(ItemStack stack, int color) {
        int[] current = getColors(stack);
        if (current.length >= CustomGlint.MAX_COLORS_PER_LAYER) return false;
        int[] next = Arrays.copyOf(current, current.length + 1);
        next[current.length] = color;
        stack.getOrCreateTag().put(COLORS_TAG, new IntArrayTag(next));
        rewritePreview(stack);
        return true;
    }

    public static ItemStack mergeColors(ItemStack first, ItemStack second) {
        ItemStack result = first.copy();
        result.setCount(1);
        result.getOrCreateTag().put(COLORS_TAG, new IntArrayTag(mergedColors(getColors(first), getColors(second))));
        rewritePreview(result);
        return result;
    }

    /** {@code a} then as much of {@code b} as fits under the per-layer colour cap. Shared with
     *  {@link GlowTrimItem#mergeColors}, which merges the same way into its own tag. */
    static int[] mergedColors(int[] a, int[] b) {
        int total = Math.min(CustomGlint.MAX_COLORS_PER_LAYER, a.length + b.length);
        int[] merged = new int[total];
        System.arraycopy(a, 0, merged, 0, Math.min(a.length, total));
        int bCount = total - a.length;
        if (bCount > 0) System.arraycopy(b, 0, merged, a.length, bCount);
        return merged;
    }

    public static float getSpeed(ItemStack stack) {
        if (!stack.hasTag() || !stack.getTag().contains(SPEED_TAG)) return 1.0f;
        return stack.getTag().getFloat(SPEED_TAG);
    }

    public static void setSpeed(ItemStack stack, float speed) {
        stack.getOrCreateTag().putFloat(SPEED_TAG, speed);
        rewritePreview(stack);
    }

    public static boolean isGlowing(ItemStack stack) {
        if (!stack.hasTag()) return false;
        return stack.getTag().getBoolean(GLOWING_TAG);
    }

    public static void setGlowing(ItemStack stack, boolean glowing) {
        stack.getOrCreateTag().putBoolean(GLOWING_TAG, glowing);
        ResourceLocation pattern = getPattern(stack);
        if (pattern == null) return;
        // A multi-layer trim's glint Data is authoritative (from /glint extract or the Glint Table).
        // setPattern re-emits a SINGLE-layer preview, which would silently drop the extra layers, so for
        // multi-layer trims only refresh the CustomModelData glow offset and leave the Data intact.
        CustomGlint.Data data = CustomGlint.read(stack);
        if (data != null && data.layers().length > 1) {
            putModelData(stack, pattern, glowing);
        } else {
            setPattern(stack, pattern);
        }
    }

    public static float getScale(ItemStack stack) {
        if (!stack.hasTag() || !stack.getTag().contains(SCALE_TAG)) return 1.0f;
        return stack.getTag().getFloat(SCALE_TAG);
    }

    public static void setScale(ItemStack stack, float scale) {
        stack.getOrCreateTag().putFloat(SCALE_TAG, scale);
        rewritePreview(stack);
    }

    @Override
    public Component getName(ItemStack pStack) {
        ResourceLocation pattern = getPattern(pStack);
        if (pattern == null) return super.getName(pStack);
        return Component.translatable(isGlowing(pStack) ? "item.customglint.glint_trim.named_glowing"
                : "item.customglint.glint_trim.named", designLabel(pattern));
    }

    @Override
    public void appendHoverText(ItemStack pStack, @Nullable Level pLevel, List<Component> pTooltipComponents, TooltipFlag pIsAdvanced) {
        int[] colors = getColors(pStack);
        if (isGlowing(pStack)) {
            pTooltipComponents.add(Component.translatable("item.customglint.glint_trim.glowing").withStyle(ChatFormatting.YELLOW));
        }
        if (colors.length == 0) {
            pTooltipComponents.add(Component.translatable("item.customglint.trim.no_color"));
            return;
        }
        CustomGlint.Data data = CustomGlint.read(pStack);
        if (data != null && data.layers().length > 1) {
            int n = data.layers().length;
            pTooltipComponents.add(Component.translatable("item.customglint.glint_trim.apply"));
            if (!Screen.hasShiftDown()) {
                pTooltipComponents.add(Component.translatable("item.customglint.glint_trim.layers", n).withStyle(ChatFormatting.DARK_AQUA));
                pTooltipComponents.add(Component.translatable("item.customglint.glint_trim.hold_shift").withStyle(ChatFormatting.GOLD));
            } else {
                for (int i = 0; i < n; i++) {
                    CustomGlint.Layer layer = data.layers()[i];
                    pTooltipComponents.add(Component.translatable("item.customglint.glint_trim.layer", i + 1).withStyle(ChatFormatting.WHITE));
                    pTooltipComponents.add(Component.literal("  ").append(designLabel(layer.design())).withStyle(ChatFormatting.GRAY));
                    if (layer.colors().length > 0)
                        pTooltipComponents.add(colorLine("  ", layer.colors()));
                }
            }
        } else {
            pTooltipComponents.add(colors.length == 1 ? Component.translatable("item.customglint.glint_trim.one_color")
                    : Component.translatable("item.customglint.glint_trim.colors_count", colors.length));
            float speed = getSpeed(pStack);
            float scale = getScale(pStack);
            if (speed != 1.0f) pTooltipComponents.add(Component.translatable("item.customglint.glint_trim.speed", multiple(speed)).withStyle(ChatFormatting.AQUA));
            if (scale != 1.0f) pTooltipComponents.add(Component.translatable("item.customglint.glint_trim.scale", multiple(scale)).withStyle(ChatFormatting.AQUA));
            int scroll = getScrollDir(pStack);
            if (scroll != CustomGlint.SCROLL_E)
                pTooltipComponents.add(Component.translatable("item.customglint.glint_trim.scroll", scrollLabel(scroll)).withStyle(ChatFormatting.AQUA));
            pTooltipComponents.add(colorLine("", colors));
        }
    }

    public static String extractPatternName(ResourceLocation pattern) {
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

    /** A named trim's hover name tinted to {@code rgb}, for wand / Glint Table prints and imports.
     *  Callers derive rgb themselves (the wire packs it as {@code (rgb << 8) | alpha}). */
    public static Component coloredName(String name, int rgb) {
        return Component.literal(name).withStyle(s -> s.withColor(TextColor.fromRgb(rgb)));
    }

    public static MutableComponent colorLine(String indent, int[] colors) {
        MutableComponent names = Component.empty();
        for (int i = 0; i < colors.length; i++) {
            int rgb = colors[i] & 0xFFFFFF;
            if (i > 0) names.append(Component.literal(", ").withStyle(ChatFormatting.GRAY));
            names.append(colorName(rgb).withStyle(Style.EMPTY.withColor(TextColor.fromRgb(rgb))));
        }
        return Component.literal(indent).append(Component.translatable("item.customglint.trim.colors", names))
                .withStyle(ChatFormatting.GRAY);
    }

    public static MutableComponent colorName(int argb) {
        int rgb = argb & 0xFFFFFF;
        for (int j = 0; j < DYE_COLORS.length; j++) {
            if ((DYE_COLORS[j] & 0xFFFFFF) == rgb) return Component.translatable("color.minecraft." + DyeColor.values()[j].getName());
        }
        return Component.literal("#" + String.format("%06X", rgb));
    }

    private static Component designLabel(ResourceLocation design) {
        return design.equals(CustomGlint.VANILLA) ? Component.translatable("item.customglint.glint_trim.design.vanilla")
                : Component.literal(capitalize(extractPatternName(design)));
    }

    // A speed or scale as the table steps it: 1.5 stays 1.5, 2.0 reads 2.
    private static String multiple(float v) {
        String s = String.format(Locale.ROOT, "%.2f", v);
        s = s.replaceAll("0+$", "");
        return s.endsWith(".") ? s.substring(0, s.length() - 1) : s;
    }
}
