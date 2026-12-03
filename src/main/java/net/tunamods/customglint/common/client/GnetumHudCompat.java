package net.tunamods.customglint.common.client;

import net.tunamods.customglint.common.GlintProfiler;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Gnetum caches the HUD offscreen and re-renders each element every few frames, which freezes an animated glint and
 * flickers the glow ring (no silhouette is captured on a cached frame). disableCachingForCurrentElement drops the
 * element being drawn from the cache for the session, unless the player set that element's caching by hand.
 * Reflective; a no-op without Gnetum.
 */
public final class GnetumHudCompat {
    private GnetumHudCompat() {}

    private static volatile boolean lookupDone = false;
    private static volatile Method disableCaching = null;

    /** Tell gnetum not to cache the HUD element it is currently rendering (the hotbar, when a glinted /
     *  glowing item draws into it). No-op if gnetum isn't loaded, isn't mid-HUD-render, or already dropped
     *  that element. */
    public static void disableHudCachingForCurrentElement() {
        if (!lookupDone) {
            synchronized (GnetumHudCompat.class) {
                if (!lookupDone) {
                    try {
                        Class<?> gnetum = Class.forName("me.decce.gnetum.Gnetum");
                        disableCaching = gnetum.getMethod("disableCachingForCurrentElement", String.class);
                    } catch (Throwable ignored) {
                        // Gnetum absent or API renamed → stay a no-op for the session.
                        disableCaching = null;
                    }
                    lookupDone = true;
                }
            }
        }
        if (disableCaching == null) return;
        try {
            disableCaching.invoke(null, "customglint: animated glint / glow outline");
        } catch (Throwable ignored) {
            // A throwing gnetum internal must not break item rendering.
        }
    }
}
