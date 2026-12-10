package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.resources.ResourceLocation;

/**
 * Passes on only the quads of a model walk whose texels hold something opaque in the texture the model was drawn
 * with. For a model that is more than the thing shown: Ice and Fire's troll weapon model holds the boxes of every
 * weapon and each weapon's texture leaves the others' transparent. The base draw discards those per fragment; a
 * glint has no such texture, and its EQUAL depth test passes wherever a hidden box shares a face with a shown one,
 * so that face takes a second, differently mapped glint in patches (the pillar weapons).
 *
 * <p>One shared instance, aimed by {@link #wrap}: render thread only, and a walk must finish before the next wrap.
 * A model that writes whole vertices (the full vertex call, as Citadel's and vanilla's model parts do) is filtered;
 * element-by-element calls go straight through.
 */
public final class OpaqueQuadFilter implements VertexConsumer {
    private static final OpaqueQuadFilter SHARED = new OpaqueQuadFilter();
    private static final int FLOATS = 12, INTS = 2;

    private VertexConsumer delegate;
    private ResourceLocation tex;
    private final float[] f = new float[4 * FLOATS]; // x, y, z, r, g, b, a, u, v, nx, ny, nz
    private final int[] n = new int[4 * INTS];       // overlay, light
    private int held;

    private OpaqueQuadFilter() {}

    public static VertexConsumer wrap(VertexConsumer delegate, ResourceLocation tex) {
        SHARED.delegate = delegate;
        SHARED.tex = tex;
        SHARED.held = 0;
        return SHARED;
    }

    @Override
    public void vertex(float x, float y, float z, float red, float green, float blue, float alpha, float u, float v,
                       int overlay, int light, float nx, float ny, float nz) {
        int i = held * FLOATS, k = held * INTS;
        f[i] = x; f[i + 1] = y; f[i + 2] = z; f[i + 3] = red; f[i + 4] = green; f[i + 5] = blue; f[i + 6] = alpha;
        f[i + 7] = u; f[i + 8] = v; f[i + 9] = nx; f[i + 10] = ny; f[i + 11] = nz;
        n[k] = overlay; n[k + 1] = light;
        if (++held < 4) return;
        held = 0;
        float u0 = f[7], u1 = f[7], v0 = f[8], v1 = f[8];
        for (int q = FLOATS; q < 4 * FLOATS; q += FLOATS) {
            u0 = Math.min(u0, f[q + 7]);
            u1 = Math.max(u1, f[q + 7]);
            v0 = Math.min(v0, f[q + 8]);
            v1 = Math.max(v1, f[q + 8]);
        }
        if (!GlowOutlineRenderer.anyOpaqueTexel(tex, u0, v0, u1, v1)) return;
        for (int q = 0; q < 4; q++) {
            i = q * FLOATS;
            k = q * INTS;
            delegate.vertex(f[i], f[i + 1], f[i + 2], f[i + 3], f[i + 4], f[i + 5], f[i + 6], f[i + 7], f[i + 8],
                    n[k], n[k + 1], f[i + 9], f[i + 10], f[i + 11]);
        }
    }

    @Override public VertexConsumer vertex(double x, double y, double z) { delegate.vertex(x, y, z); return this; }
    @Override public VertexConsumer color(int r, int g, int b, int a) { delegate.color(r, g, b, a); return this; }
    @Override public VertexConsumer uv(float u, float v) { delegate.uv(u, v); return this; }
    @Override public VertexConsumer overlayCoords(int u, int v) { delegate.overlayCoords(u, v); return this; }
    @Override public VertexConsumer uv2(int u, int v) { delegate.uv2(u, v); return this; }
    @Override public VertexConsumer normal(float nx, float ny, float nz) { delegate.normal(nx, ny, nz); return this; }
    @Override public void endVertex() { delegate.endVertex(); }
    @Override public void defaultColor(int r, int g, int b, int a) { delegate.defaultColor(r, g, b, a); }
    @Override public void unsetDefaultColor() { delegate.unsetDefaultColor(); }
}
