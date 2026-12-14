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
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.module.client.ClientInput;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Glint Trim: carries a design plus its colors and timing, and applies them to an item at a smithing table.
 * The editable state is the {@link ModComponents#TRIM} component; the glint written alongside it is only the
 * preview the trim itself renders with. Every mutator here re-emits that preview, except on a multi-layer
 * trim, whose glint data is authoritative and must not be flattened back to one layer.
 */
public class GlintTrimItem extends Item {
    // ARGB per DyeColor ordinal: WHITE ORANGE MAGENTA LIGHT_BLUE YELLOW LIME PINK
    //                             GRAY  LIGHT_GRAY CYAN PURPLE BLUE BROWN GREEN RED BLACK
    public static final int[] DYE_COLORS = {
        0xFFF9FFFE, 0xFFFF8000, 0xFFFF00FF, 0xFF00AAFF, 0xFFFFFF00, 0xFF00FF00, 0xFFFF80A0,
        0xFF808080, 0xFFAAAAAA, 0xFF00FFFF, 0xFF8800CC, 0xFF0000FF, 0xFF885522, 0xFF008800,
        0xFFFF0000, 0xFF000000
    };

    // Copy-on-write: the server's data-pack reload and the client's design sync add and remove designs on their own
    // threads while the render thread and loot rolls read it, and in single-player all of them share this one list.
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

    //region Config
    private static ModComponents.TrimConfig cfg(ItemStack stack) {
        ModComponents.TrimConfig c = stack.get(ModComponents.TRIM.get());
        return c == null ? ModComponents.TrimConfig.EMPTY : c;
    }

    private static void setCfg(ItemStack stack, ModComponents.TrimConfig c) {
        stack.set(ModComponents.TRIM.get(), c);
    }

    // Back to a trim with no design, colors or timing, so a stripped trim stacks with a fresh one.
    public static void clear(ItemStack stack) {
        stack.remove(ModComponents.TRIM.get());
        stack.remove(DataComponents.CUSTOM_MODEL_DATA);
    }

    // 0 on a trim that is not chromatic or has not rolled one yet.
    public static int getSeed(ItemStack stack) {
        return cfg(stack).seed();
    }

    // For a caller that writes seeded layers itself and needs the config to agree with them.
    public static void setSeed(ItemStack stack, int seed) {
        setCfg(stack, cfg(stack).withSeed(seed));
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
        setCfg(stack, c.withPattern(pattern).withSeed(seed));
        putModelData(stack, pattern, isGlowing(stack));
        writePreview(stack, pattern, CustomGlint.read(stack));
    }

    // Sets the whole config at once and leaves the glint alone, for a caller that writes the glint itself straight
    // after. The Glint Table's live preview does that every frame, and going through the six setters meant six
    // rewrites of a glint the next line replaced.
    public static void setBuild(ItemStack stack, int[] colors, float speed, float scale, int scrollDir,
                                float scrollOffset, boolean glowing) {
        ModComponents.TrimConfig c = cfg(stack);
        setCfg(stack, new ModComponents.TrimConfig(c.pattern(), TrimColors.toList(colors), speed, scale, scrollDir,
                scrollOffset, glowing, c.seed()));
        Identifier pattern = getPattern(stack);
        if (pattern != null) putModelData(stack, pattern, glowing);
    }

    public static int[] getColors(ItemStack stack) {
        return TrimColors.toIntArray(cfg(stack).colors());
    }

    public static void setColors(ItemStack stack, int[] colors) {
        setCfg(stack, cfg(stack).withColors(colors));
        rewritePreview(stack);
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

    public static float getSpeed(ItemStack stack) {
        return cfg(stack).speed();
    }

    public static void setSpeed(ItemStack stack, float speed) {
        setCfg(stack, cfg(stack).withSpeed(speed));
        rewritePreview(stack);
    }

    public static float getScale(ItemStack stack) {
        return cfg(stack).scale();
    }

    public static void setScale(ItemStack stack, float scale) {
        setCfg(stack, cfg(stack).withScale(scale));
        rewritePreview(stack);
    }

    public static int getScrollDir(ItemStack stack) {
        return cfg(stack).scroll();
    }

    public static void setScrollDir(ItemStack stack, int scroll) {
        setCfg(stack, cfg(stack).withScroll(scroll));
        rewritePreview(stack);
    }

    public static float getScrollOffset(ItemStack stack) {
        return cfg(stack).offset();
    }

    public static void setScrollOffset(ItemStack stack, float offset) {
        setCfg(stack, cfg(stack).withOffset(offset));
        rewritePreview(stack);
    }

    public static boolean isGlowing(ItemStack stack) {
        return cfg(stack).glowing();
    }

    public static void setGlowing(ItemStack stack, boolean glowing) {
        setCfg(stack, cfg(stack).withGlowing(glowing));
        Identifier pattern = getPattern(stack);
        if (pattern == null) return;
        // setPattern re-emits a single-layer preview, which would drop a multi-layer trim's other layers.
        if (isMultiLayer(stack)) putModelData(stack, pattern, glowing);
        else setPattern(stack, pattern);
    }
    //endregion

    //region Preview
    // What a colorless layer of a non-chromatic design carries so it stays renderable (read() rejects it with no
    // colors). Alpha 0xFE is none of the opacity steps a real color has, so a white the player picked (0xFFFFFFFF
    // by hex) is told apart from it. Tested exactly, never by RGB alone.
    public static final int EMPTY_FILL = 0xFEFFFFFF;

    // Chromatic passes the raw list: an empty one renders with the white/grey/dark-grey "empty" palette, see
    // CustomGlintRenderer.CHROMATIC_EMPTY_PALETTE.
    public static int[] writeColors(Identifier pattern, int[] colors) {
        if (CustomGlint.isChromatic(pattern)) return colors;
        return colors.length > 0 ? colors : new int[]{EMPTY_FILL};
    }

    // A multi-layer trim's Data is authoritative; its config holds only the layer being edited at print. Nothing
    // rebuilds that Data from it, and recipes that change one config value refuse such a trim.
    public static boolean isMultiLayer(ItemStack stack) {
        CustomGlint.Data data = CustomGlint.read(stack);
        return data != null && data.layers().length > 1;
    }

    private static void rewritePreview(ItemStack stack) {
        CustomGlint.Data preview = CustomGlint.read(stack);
        if (preview != null && preview.layers().length > 1) return;
        Identifier pattern = getPattern(stack);
        if (pattern == null) return;
        writePreview(stack, pattern, preview);
    }

    // The one-layer preview from the config. Smooth or stepped, and simultaneous or sequential, are not in it:
    // they live on the layer alone, so they are taken from the layer being replaced. Writing the defaults here
    // turned a simultaneous or stepped table-printed trim back into a smooth sequential one the first time a
    // crafting recipe touched it.
    private static void writePreview(ItemStack stack, Identifier pattern, @Nullable CustomGlint.Data existing) {
        boolean interpolate = true, simultaneous = false;
        if (existing != null && existing.layers().length == 1) {
            interpolate = existing.layers()[0].interpolate();
            simultaneous = existing.layers()[0].simultaneous();
        }
        CustomGlint.write(stack, pattern, writeColors(pattern, getColors(stack)), getSpeed(stack), interpolate,
                getScale(stack), simultaneous, getScrollDir(stack), getScrollOffset(stack), getSeed(stack));
    }

    // CustomModelData picks the trim's icon: glowing variants sit in the +1000 band; +1 keeps 0 meaning the plain,
    // patternless trim model. Left alone for a design that is not in PATTERNS.
    private static void putModelData(ItemStack stack, Identifier pattern, boolean glowing) {
        int idx = PATTERNS.indexOf(CustomGlint.designName(pattern));
        if (idx >= 0) stack.set(DataComponents.CUSTOM_MODEL_DATA, new CustomModelData(
                List.of((float) ((glowing ? 1000 : 0) + idx + 1)), List.of(), List.of(), List.of()));
    }
    //endregion

    //region Built trims
    // A display trim for recipe results and the guide.
    public static ItemStack example(Identifier pattern, int... colors) {
        ItemStack stack = new ItemStack(ModItems.GLINT_TRIM.get());
        // Colors in place first, so setPattern writes the preview once with all of them.
        if (colors.length > 0) setCfg(stack, ModComponents.TrimConfig.EMPTY.withColors(colors));
        setPattern(stack, pattern);
        return stack;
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
            // The config mirrors layer 0, set in one go: each setter reads the stack's glint and writes it back,
            // and the write below replaces every one of those previews.
            setCfg(trim, new ModComponents.TrimConfig(Optional.of(l0.design()), TrimColors.toList(l0.colors()),
                    l0.speed(), l0.patternScale(), l0.scrollDir(), l0.scrollOffset(), glowing, l0.seed()));
            putModelData(trim, l0.design(), glowing);
            CustomGlint.write(trim, seeded);
            CustomGlint.setGlowing(trim, glowing);
            if (glowColors.length > 0) CustomGlint.setGlowColors(trim, glowColors);
        }
        if (!name.isEmpty()) trim.set(DataComponents.CUSTOM_NAME, coloredName(name, nameRgb));
        return trim;
    }

    public static Component coloredName(String name, int rgb) {
        return Component.literal(name).withStyle(s -> s.withColor(TextColor.fromRgb(rgb)));
    }
    //endregion

    //region Text
    @Override
    public Component getName(ItemStack pStack) {
        Identifier pattern = getPattern(pStack);
        if (pattern == null) return super.getName(pStack);
        return Component.translatable(isGlowing(pStack) ? "item.customglint.glint_trim.named_glowing"
                : "item.customglint.glint_trim.named", designLabel(pattern));
    }

    @Override
    public void appendHoverText(ItemStack pStack, Item.TooltipContext pContext, TooltipDisplay pDisplay, Consumer<Component> pTooltipComponents, TooltipFlag pIsAdvanced) {
        int[] colors = getColors(pStack);
        if (isGlowing(pStack)) {
            pTooltipComponents.accept(Component.translatable("item.customglint.glint_trim.glowing").withStyle(ChatFormatting.YELLOW));
        }
        if (colors.length == 0) {
            pTooltipComponents.accept(Component.translatable("item.customglint.trim.no_color"));
            return;
        }
        CustomGlint.Data data = CustomGlint.read(pStack);
        if (data != null && data.layers().length > 1) {
            int n = data.layers().length;
            pTooltipComponents.accept(Component.translatable("item.customglint.glint_trim.apply"));
            // Dist-gate the client-only ClientInput ref so this stays server-safe.
            boolean shift = FMLEnvironment.getDist() == Dist.CLIENT && ClientInput.hasShiftDown();
            if (!shift) {
                pTooltipComponents.accept(Component.translatable("item.customglint.glint_trim.layers", n).withStyle(ChatFormatting.DARK_AQUA));
                pTooltipComponents.accept(Component.translatable("item.customglint.glint_trim.hold_shift").withStyle(ChatFormatting.GOLD));
            } else {
                for (int i = 0; i < n; i++) {
                    CustomGlint.Layer layer = data.layers()[i];
                    pTooltipComponents.accept(Component.translatable("item.customglint.glint_trim.layer", i + 1).withStyle(ChatFormatting.WHITE));
                    pTooltipComponents.accept(Component.literal("  ").append(designLabel(layer.design())).withStyle(ChatFormatting.GRAY));
                    if (layer.colors().length > 0) pTooltipComponents.accept(colorLine("  ", layer.colors()));
                }
            }
        } else {
            pTooltipComponents.accept(colors.length == 1 ? Component.translatable("item.customglint.glint_trim.one_color")
                    : Component.translatable("item.customglint.glint_trim.colors_count", colors.length));
            float speed = getSpeed(pStack);
            float scale = getScale(pStack);
            if (speed != 1.0f) pTooltipComponents.accept(Component.translatable("item.customglint.glint_trim.speed", multiple(speed)).withStyle(ChatFormatting.AQUA));
            if (scale != 1.0f) pTooltipComponents.accept(Component.translatable("item.customglint.glint_trim.scale", multiple(scale)).withStyle(ChatFormatting.AQUA));
            int scroll = getScrollDir(pStack);
            if (scroll != CustomGlint.SCROLL_E)
                pTooltipComponents.accept(Component.translatable("item.customglint.glint_trim.scroll", scrollLabel(scroll)).withStyle(ChatFormatting.AQUA));
            pTooltipComponents.accept(colorLine("", colors));
        }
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

    // The dye's name when the color is one of DYE_COLORS, else its hex.
    public static MutableComponent colorName(int argb) {
        int rgb = argb & 0xFFFFFF;
        for (int j = 0; j < DYE_COLORS.length; j++) {
            if ((DYE_COLORS[j] & 0xFFFFFF) == rgb) return Component.translatable("color.minecraft." + DyeColor.values()[j].getName());
        }
        return Component.literal(String.format("#%06X", rgb));
    }

    public static Component designLabel(Identifier design) {
        return design.equals(CustomGlint.VANILLA) ? Component.translatable("item.customglint.glint_trim.design.vanilla")
                : Component.literal(capitalize(extractPatternName(design)));
    }

    // A speed or scale as the table steps it: 1.5 stays 1.5, 2.0 reads 2.
    private static String multiple(float v) {
        String s = String.format(Locale.ROOT, "%.2f", v);
        s = s.replaceAll("0+$", "");
        return s.endsWith(".") ? s.substring(0, s.length() - 1) : s;
    }

    // The name commands, JSON and lang keys use for a SCROLL_* value.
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

    public static Component scrollLabel(int scroll) {
        return Component.translatable("screen.customglint.scroll." + scrollName(scroll));
    }

    public static int scrollFromName(String name) {
        return switch (name.toLowerCase(Locale.ROOT)) {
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
        // A path may hold a '.' before its last '/' ("tex.png/x"), which would put dot before slash.
        if (dot <= slash) dot = path.length();
        return path.substring(slash + 1, dot);
    }

    private static String capitalize(String s) {
        if (s.isEmpty()) return s;
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
    //endregion
}
