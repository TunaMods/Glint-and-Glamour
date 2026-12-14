package net.tunamods.customglint.common.client;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;

/**
 * Reads Gnetum's HUD pass flag for {@code /glintprofile}. Gnetum draws HUD elements into its own framebuffers
 * over several frames and blits those every frame, so a glint on a hotbar icon is redrawn only on its element's
 * pass. Reflective; false without Gnetum or with the field renamed.
 */
public final class GnetumProbe {
    private GnetumProbe() {}

    // Set around the HUD's extraction and the flush that draws the pass. Gnetum 4.4.1 never writes its flushing field.
    @Nullable private static final MethodHandle RENDERING = renderingFlag();

    @Nullable
    private static MethodHandle renderingFlag() {
        try {
            Class<?> gnetum = Class.forName("me.decce.gnetum.Gnetum");
            return MethodHandles.lookup().unreflectGetter(gnetum.getField("rendering"));
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean inHudPass() {
        if (RENDERING == null) return false;
        try {
            return (boolean) RENDERING.invokeExact();
        } catch (Throwable ignored) {
            return false;
        }
    }
}
