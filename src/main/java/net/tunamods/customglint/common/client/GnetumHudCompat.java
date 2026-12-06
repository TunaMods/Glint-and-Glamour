package net.tunamods.customglint.common.client;

import net.tunamods.customglint.common.GlintProfiler;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Gnetum caches the HUD offscreen and re-renders each element every few frames, which freezes an animated glint and
 * flickers the glow ring (no silhouette is captured on a cached frame, and the ring drains into the main target, not
 * Gnetum's). disableCachingForCurrentElement drops the element being drawn from the cache for the session, unless
 * the player set that element's caching by hand. Reflective; a no-op without Gnetum.
 */
public final class GnetumHudCompat {
    private GnetumHudCompat() {}

    // null without Gnetum, or with its API renamed
    private static final MethodHandle DISABLE_CACHING = lookup();

    private static MethodHandle lookup() {
        try {
            Class<?> gnetum = Class.forName("me.decce.gnetum.Gnetum");
            return MethodHandles.lookup().unreflect(gnetum.getMethod("disableCachingForCurrentElement", String.class))
                    .asType(MethodType.methodType(void.class, String.class));
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static void disableHudCachingForCurrentElement() {
        if (DISABLE_CACHING == null) return;
        GlintProfiler.count(GlintProfiler.Stat.GNETUM_CALL);
        try {
            DISABLE_CACHING.invokeExact("customglint: animated glint / glow outline");
        } catch (Throwable ignored) {}
    }
}
