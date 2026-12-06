package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.resources.ResourceLocation;

/**
 * Passes on only the quads of a model walk whose texels hold something opaque in the texture the model was drawn
 * with. For a model that is more than the thing shown: Ice and Fire's troll weapon model holds the boxes of every
 * weapon and each weapon's texture leaves the others' transparent. The base draw discards those per fragment; a
 * glint has no such texture, and its EQUAL depth test passed wherever a hidden box shares a face with a shown one,
 * so that face took a second, differently mapped glint in patches (the pillar weapons).
 *
 * <p>One shared instance, aimed by {@link #wrap}: render thread only, and a walk must finish before the next wrap.
 * A model that writes whole vertices (the 11-argument addVertex, as Uranus and vanilla model parts do) is filtered;
 * element-by-element calls go straight through.
 */
public final class OpaqueQuadFilter implements VertexConsumer {
    private static final OpaqueQuadFilter SHARED = new OpaqueQuadFilter();
    private static final int FLOATS = 8, INTS = 3;

    private VertexConsumer delegate;
    private ResourceLocation tex;
    private final float[] f = new float[4 * FLOATS]; // x, y, z, u, v, nx, ny, nz
    private final int[] n = new int[4 * INTS];       // color, overlay, light
    private int held;

    private OpaqueQuadFilter() {}

    public static VertexConsumer wrap(VertexConsumer delegate, ResourceLocation tex) {
        SHARED.delegate = delegate;
        SHARED.tex = tex;
        SHARED.held = 0;
        return SHARED;
    }

    @Override
    public void addVertex(float x, float y, float z, int color, float u, float v, int overlay, int light,
                          float nx, float ny, float nz) {
        int i = held * FLOATS, k = held * INTS;
        f[i] = x; f[i + 1] = y; f[i + 2] = z; f[i + 3] = u; f[i + 4] = v; f[i + 5] = nx; f[i + 6] = ny; f[i + 7] = nz;
        n[k] = color; n[k + 1] = overlay; n[k + 2] = light;
        if (++held < 4) return;
        held = 0;
        float u0 = f[3], u1 = f[3], v0 = f[4], v1 = f[4];
        for (int q = FLOATS; q < 4 * FLOATS; q += FLOATS) {
            u0 = Math.min(u0, f[q + 3]);
            u1 = Math.max(u1, f[q + 3]);
            v0 = Math.min(v0, f[q + 4]);
            v1 = Math.max(v1, f[q + 4]);
        }
        if (!GlowOutlineRenderer.anyOpaqueTexel(tex, u0, v0, u1, v1)) return;
        for (int q = 0; q < 4; q++) {
            i = q * FLOATS;
            k = q * INTS;
            delegate.addVertex(f[i], f[i + 1], f[i + 2], n[k], f[i + 3], f[i + 4], n[k + 1], n[k + 2],
                    f[i + 5], f[i + 6], f[i + 7]);
        }
    }

    @Override public VertexConsumer addVertex(float x, float y, float z) { delegate.addVertex(x, y, z); return this; }
    @Override public VertexConsumer setColor(int r, int g, int b, int a) { delegate.setColor(r, g, b, a); return this; }
    @Override public VertexConsumer setUv(float u, float v) { delegate.setUv(u, v); return this; }
    @Override public VertexConsumer setUv1(int u, int v) { delegate.setUv1(u, v); return this; }
    @Override public VertexConsumer setUv2(int u, int v) { delegate.setUv2(u, v); return this; }
    @Override public VertexConsumer setNormal(float nx, float ny, float nz) { delegate.setNormal(nx, ny, nz); return this; }
}
