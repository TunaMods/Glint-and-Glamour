package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.renderer.block.model.BakedQuad;

import javax.annotation.Nullable;

/**
 * One link of CustomGlintRenderer.combine's chain. Vanilla's two-way consumer for vertex calls, so Embeddium still
 * treats the chain as a fast writer. putBulkData goes per end instead of through vanilla's allocating default: a
 * glint end gets the quad transformed once (GlintQuads), shared down the chain; a plain BufferBuilder end without
 * Embeddium gets GlintQuads.writeBase; any other end gets the overload this link was called with, so a consumer
 * that overrides only one keeps working. A model vertex goes to a plain POSITION_TEX glint end as position and uv alone
 * (GlintQuads.vertex).
 */
final class GlintLink extends VertexMultiConsumer.Double {
    private final VertexConsumer first, second;
    private final boolean firstGlint, secondGlint;
    // a glint end GlintQuads.vertex can write
    private final boolean firstPlain, secondPlain;

    // A quad on its way down a chain: the outermost link with a glint end transforms it, links inside reuse it.
    // Render thread only.
    private static int depth, floats;

    GlintLink(VertexConsumer first, boolean firstGlint, VertexConsumer second, boolean secondGlint) {
        super(first, second);
        this.first = first;
        this.second = second;
        this.firstGlint = firstGlint;
        this.secondGlint = secondGlint;
        this.firstPlain = firstGlint && GlintQuads.positionTexBuilder(first);
        this.secondPlain = secondGlint && GlintQuads.positionTexBuilder(second);
    }

    @Override
    public void vertex(float x, float y, float z, float red, float green, float blue, float alpha, float u, float v,
                       int overlay, int light, float nx, float ny, float nz) {
        if (firstPlain) GlintQuads.vertex((BufferBuilder) first, x, y, z, u, v);
        else first.vertex(x, y, z, red, green, blue, alpha, u, v, overlay, light, nx, ny, nz);
        if (secondPlain) GlintQuads.vertex((BufferBuilder) second, x, y, z, u, v);
        else second.vertex(x, y, z, red, green, blue, alpha, u, v, overlay, light, nx, ny, nz);
    }

    private boolean anyGlint() {
        return firstGlint || secondGlint;
    }

    private static void enter(PoseStack.Pose pose, BakedQuad quad) {
        if (depth++ == 0) floats = GlintQuads.transform(pose, quad);
    }

    // True when the end was written here: a glint end takes the transformed quad, a plain BufferBuilder without
    // Embeddium takes writeBase. False leaves it to the overload this link was called with.
    private static boolean wrote(VertexConsumer end, boolean glintEnd, PoseStack.Pose pose, BakedQuad quad,
                                 @Nullable float[] brightness, float r, float g, float b, float a,
                                 @Nullable int[] lights, int light, int overlay, boolean mulColor) {
        if (glintEnd) {
            GlintQuads.write(end, floats, light);
            return true;
        }
        if (!GlintQuads.canWriteBase(end)) return false;
        GlintQuads.writeBase(end, pose, quad, brightness, r, g, b, a, lights, light, overlay, mulColor);
        return true;
    }

    @Override
    public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float r, float g, float b, int light, int overlay) {
        boolean glint = anyGlint();
        try {
            if (glint) enter(pose, quad);
            if (!wrote(first, firstGlint, pose, quad, null, r, g, b, 1.0f, null, light, overlay, false))
                first.putBulkData(pose, quad, r, g, b, light, overlay);
            if (!wrote(second, secondGlint, pose, quad, null, r, g, b, 1.0f, null, light, overlay, false))
                second.putBulkData(pose, quad, r, g, b, light, overlay);
        } finally {
            if (glint) depth--;
        }
    }

    @Override
    public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float r, float g, float b, float a, int light,
                            int overlay, boolean readExistingColor) {
        boolean glint = anyGlint();
        try {
            if (glint) enter(pose, quad);
            if (!wrote(first, firstGlint, pose, quad, null, r, g, b, a, null, light, overlay, readExistingColor))
                first.putBulkData(pose, quad, r, g, b, a, light, overlay, readExistingColor);
            if (!wrote(second, secondGlint, pose, quad, null, r, g, b, a, null, light, overlay, readExistingColor))
                second.putBulkData(pose, quad, r, g, b, a, light, overlay, readExistingColor);
        } finally {
            if (glint) depth--;
        }
    }

    @Override
    public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float[] brightness, float r, float g, float b,
                            int[] lights, int overlay, boolean mulColor) {
        boolean glint = anyGlint();
        int light = lights.length > 0 ? lights[0] : 0;
        try {
            if (glint) enter(pose, quad);
            if (!wrote(first, firstGlint, pose, quad, brightness, r, g, b, 1.0f, lights, light, overlay, mulColor))
                first.putBulkData(pose, quad, brightness, r, g, b, lights, overlay, mulColor);
            if (!wrote(second, secondGlint, pose, quad, brightness, r, g, b, 1.0f, lights, light, overlay, mulColor))
                second.putBulkData(pose, quad, brightness, r, g, b, lights, overlay, mulColor);
        } finally {
            if (glint) depth--;
        }
    }

    @Override
    public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float[] brightness, float r, float g, float b,
                            float a, int[] lights, int overlay, boolean mulColor) {
        boolean glint = anyGlint();
        int light = lights.length > 0 ? lights[0] : 0;
        try {
            if (glint) enter(pose, quad);
            if (!wrote(first, firstGlint, pose, quad, brightness, r, g, b, a, lights, light, overlay, mulColor))
                first.putBulkData(pose, quad, brightness, r, g, b, a, lights, overlay, mulColor);
            if (!wrote(second, secondGlint, pose, quad, brightness, r, g, b, a, lights, light, overlay, mulColor))
                second.putBulkData(pose, quad, brightness, r, g, b, a, lights, overlay, mulColor);
        } finally {
            if (glint) depth--;
        }
    }
}
