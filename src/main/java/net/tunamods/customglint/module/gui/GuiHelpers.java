package net.tunamods.customglint.module.gui;

import net.minecraft.client.gui.GuiGraphicsExtractor;

import java.util.Locale;

/** Drawing and value-formatting helpers shared by the Glint Table and wand editor screens. */
final class GuiHelpers {
    private GuiHelpers() {}

    // 0.10 steps below 1x, 0.5 above, capped at 8.
    static float stepUp(float v) {
        float nv = v < 1.0f ? v + 0.10f : v + 0.5f;
        return Math.min(8.0f, Math.round(nv * 100f) / 100f);
    }

    // 0.5 steps above 1x, 0.10 below, floored at 0.10.
    static float stepDown(float v) {
        float nv = v <= 1.0f ? v - 0.10f : v - 0.5f;
        return Math.max(0.10f, Math.round(nv * 100f) / 100f);
    }

    // A stepper caption: 2.0 reads "2" and 1.50 reads "1.5".
    static String fmtVal(float v) {
        // Locale.ROOT: a comma-decimal locale would render 1.5 as "1,5" and the trailing-zero trim below
        // (and the GUI's fixed-width value fields) both assume a '.' separator.
        return v == Math.rint(v) ? String.valueOf((int) v)
                : String.format(Locale.ROOT, "%.2f", v).replaceAll("0+$", "");
    }

    // 7x8, drawn with fills: the font has no trash glyph. (x, y) is its top-left.
    // Mouse Y to row for a scrollbar drag: the grab point is the thumb's centre, and the travel is the track
    // minus the thumb, so the last row lands exactly when the thumb bottoms out.
    static int rowFromTrack(double my, int trackY, int trackH, int thumbH, int maxRow) {
        float f = (float) ((my - trackY - thumbH / 2.0) / Math.max(1, trackH - thumbH));
        return Math.round(Math.max(0f, Math.min(1f, f)) * maxRow);
    }

    static void drawTrashIcon(GuiGraphicsExtractor g, int x, int y, int color) {
        g.fill(x + 2, y, x + 5, y + 1, color);          // handle nub
        g.fill(x, y + 1, x + 7, y + 2, color);          // lid
        g.fill(x + 1, y + 3, x + 6, y + 8, color);      // can body
        int slot = 0xEE111111;                          // stripes cut back to the panel colour
        g.fill(x + 2, y + 4, x + 3, y + 7, slot);
        g.fill(x + 4, y + 4, x + 5, y + 7, slot);
    }
}
