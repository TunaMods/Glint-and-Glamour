package net.tunamods.customglint.module.advancement;

import net.tunamods.customglint.common.CustomGlint;

/**
 * Fires when a player finishes a Glint Trim with all 8 layers, each carrying all 8 colors. See
 * {@link SimpleFlagTrigger}; the {@link #matches} helper is what the producing paths test before firing.
 */
public class EightByEightTrimTrigger extends SimpleFlagTrigger {
    public EightByEightTrimTrigger() {
        super(CustomGlint.res("eight_by_eight_trim"));
    }

    public static boolean matches(CustomGlint.Data data) {
        if (data == null || data.layers().length < CustomGlint.MAX_LAYERS) return false;
        for (CustomGlint.Layer l : data.layers())
            if (l.colors().length < CustomGlint.MAX_COLORS_PER_LAYER) return false;
        return true;
    }
}
