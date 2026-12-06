package net.tunamods.customglint.module.menu;

import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;

import java.util.List;

/**
 * The materials a Glint Table print takes, worked out once for both sides: the screen shows and gates on it,
 * {@link GlintTableMenu#print} charges it. Server-safe.
 *
 * <p>One redstone / slime per speed / scale step off 1x and one glass per opacity level, on the active layer
 * and every committed one. One glowstone per layer when glow is newly added. One layer tear per committed
 * layer. One mode tear per layer with two or more colors, matching how that layer animates (a single-color
 * layer looks the same either way, so it costs none). Dyes are counted separately: the active layer's come
 * from the shard selection, which each side resolves its own way, and the committed layers' from
 * {@link #tallyLayerDyes}.
 */
public record PrintCost(int redstone, int slime, int glass, int glowstone, int layerTears, int simTears, int seqTears) {

    // activeMulti: the active layer ends up with two or more colors. glowAdded: glow is on and the base trim
    // wasn't already glowing.
    public static PrintCost glint(float speed, float scale, int opacity, boolean simultaneous, boolean activeMulti,
                                  boolean glowAdded, List<CustomGlint.Layer> below, List<CustomGlint.Layer> above) {
        int red = CustomGlint.stepCost(speed);
        int slime = CustomGlint.stepCost(scale);
        int glass = opacity;
        int sim = activeMulti && simultaneous ? 1 : 0;
        int seq = activeMulti && !simultaneous ? 1 : 0;
        for (List<CustomGlint.Layer> group : List.of(below, above)) {
            for (CustomGlint.Layer l : group) {
                red += CustomGlint.stepCost(l.speed());
                slime += CustomGlint.stepCost(l.patternScale());
                glass += layerGlass(l);
                if (l.colors().length >= 2) {
                    if (l.simultaneous()) sim++; else seq++;
                }
            }
        }
        int extra = below.size() + above.size();
        return new PrintCost(red, slime, glass, glowAdded ? extra + 1 : 0, extra, sim, seq);
    }

    // A Glow Trim has no layers, scale or opacity, so only its glow speed costs.
    public static PrintCost glowTrim(float speed) {
        return new PrintCost(CustomGlint.stepCost(speed), 0, 0, 0, 0, 0, 0);
    }

    // From the alpha baked into the layer's first colour.
    public static int layerGlass(CustomGlint.Layer l) {
        int[] c = l.colors();
        return c.length > 0 ? CustomGlint.glassCost((c[0] >>> 24) & 0xFF) : 0;
    }

    // No de-duplication. Returns how many colours need a rainbow dye instead; the empty-layer fill costs nothing.
    public static int tallyLayerDyes(CustomGlint.Layer l, int[] counts) {
        int rainbow = 0;
        for (int color : l.colors()) {
            if (color == GlintTrimItem.EMPTY_FILL) continue;
            int idx = dyeIndexForRgb(color);
            if (idx >= 0) counts[idx]++; else rainbow++;
        }
        return rainbow;
    }

    // -1 for a mix or custom colour, which costs a rainbow dye.
    public static int dyeIndexForRgb(int color) {
        int rgb = color & 0xFFFFFF;
        for (int i = 0; i < GlintTrimItem.DYE_COLORS.length; i++)
            if ((GlintTrimItem.DYE_COLORS[i] & 0xFFFFFF) == rgb) return i;
        return -1;
    }
}
