package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.systems.RenderSystem;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.joml.Vector4f;

/**
 * Scratch vectors for a model walk that makes a new Vector3f per face and a new Vector4f per vertex and reads them
 * straight back (Uranus's model boxes, which Ice and Fire draws every dragon and mount with). One of each on the
 * render thread; any other thread gets new ones, as the walk would have made.
 */
public final class ModelVectors {
    private ModelVectors() {}

    private static final Vector4f POS = new Vector4f();
    private static final Vector3f NORMAL = new Vector3f();

    public static Vector4f pos(float x, float y, float z, float w) {
        return RenderSystem.isOnRenderThread() ? POS.set(x, y, z, w) : new Vector4f(x, y, z, w);
    }

    public static Vector3f normal(Vector3fc normal) {
        return RenderSystem.isOnRenderThread() ? NORMAL.set(normal) : new Vector3f(normal);
    }
}
