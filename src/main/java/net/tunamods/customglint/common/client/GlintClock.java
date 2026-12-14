package net.tunamods.customglint.common.client;

import net.minecraft.Util;
import net.minecraft.client.Minecraft;

/**
 * The time every glint animation reads: the wall clock for scroll, chromatic flow and the guide's spins, the level's
 * game time for colour cycling. A recording holds it, so each frame shows the moment it was meant to however long
 * the frame took to draw.
 */
public final class GlintClock {
    private GlintClock() {}

    private static final double MILLIS_PER_TICK = 50.0;

    private static boolean held;
    private static long heldMillis;

    public static long millis() {
        return held ? heldMillis : Util.getMillis();
    }

    public static double ticks() {
        if (held) return heldMillis / MILLIS_PER_TICK;
        Minecraft mc = Minecraft.getInstance();
        return mc.level != null ? mc.level.getGameTime() : 0;
    }

    public static void hold(long millis) {
        held = true;
        heldMillis = millis;
    }

    public static void release() {
        held = false;
    }
}
