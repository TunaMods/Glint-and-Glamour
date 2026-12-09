package net.tunamods.customglint.module.item;

import net.tunamods.customglint.common.CustomGlint;

import java.util.ArrayList;
import java.util.List;

final class TrimColors {
    private TrimColors() {}

    static int[] toIntArray(List<Integer> colors) {
        int[] out = new int[colors.size()];
        for (int i = 0; i < out.length; i++) out[i] = colors.get(i);
        return out;
    }

    // Boxed copy for the component, cut to the cap its codec refuses to encode past. The loop is deliberate:
    // List.of(int[]) would produce a one-element List<int[]>.
    static List<Integer> toList(int[] colors) {
        int n = Math.min(colors.length, CustomGlint.MAX_COLORS_PER_LAYER);
        List<Integer> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add(colors[i]);
        return out;
    }

    // All of a, then as much of b as fits under cap.
    static int[] merge(int[] a, int[] b, int cap) {
        int total = Math.min(cap, a.length + b.length);
        int[] merged = new int[total];
        System.arraycopy(a, 0, merged, 0, Math.min(a.length, total));
        int fromB = total - a.length;
        if (fromB > 0) System.arraycopy(b, 0, merged, a.length, fromB);
        return merged;
    }
}
