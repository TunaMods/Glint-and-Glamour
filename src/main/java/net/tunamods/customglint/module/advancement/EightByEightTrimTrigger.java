package net.tunamods.customglint.module.advancement;

import net.tunamods.customglint.common.CustomGlint;

public class EightByEightTrimTrigger extends PlayerOnlyTrigger {

    public static boolean matches(CustomGlint.Data data) {
        if (data == null || data.layers().length < CustomGlint.MAX_LAYERS) return false;
        for (CustomGlint.Layer l : data.layers())
            if (l.colors().length < CustomGlint.MAX_COLORS_PER_LAYER) return false;
        return true;
    }
}
