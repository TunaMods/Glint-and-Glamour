package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.renderer.block.model.BakedQuad;

/**
 * One link of CustomGlintRenderer.combine's chain. Vanilla's two-way consumer for vertex calls, so Embeddium still
 * treats the chain as a fast writer. putBulkData goes per end instead of through vanilla's allocating default: a
 * glint end gets the quad transformed once (GlintQuads), shared down the chain; a plain BufferBuilder end without
 * Embeddium gets GlintQuads.writeBase; any other end gets the overload this link was called with, so a consumer
 * that overrides only one keeps working.
 */
final class GlintLink extends VertexMultiConsumer.Double {
    private final VertexConsumer first, second;
    private final boolean firstGlint, secondGlint;

    // A quad on its way down a chain: the outermost link with a glint end transforms it, links inside reuse it.
    // Render thread only.
    private static int depth, floats;

    GlintLink(VertexConsumer first, boolean firstGlint, VertexConsumer second, boolean secondGlint) {
        super(first, second);
        this.first = first;
        this.second = second;
        this.firstGlint = firstGlint;
        this.secondGlint = secondGlint;
    }

    private boolean anyGlint() {
        return firstGlint || secondGlint;
    }

    private static void enter(PoseStack.Pose pose, BakedQuad quad) {
        if (depth++ == 0) floats = GlintQuads.transform(pose, quad);
    }

    @Override
    public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float r, float g, float b, int light, int overlay) {
        boolean glint = anyGlint();
        try {
            if (glint) enter(pose, quad);
            if (firstGlint) GlintQuads.write(first, floats, light);
            else if (GlintQuads.canWriteBase(first)) GlintQuads.writeBase(first, pose, quad, null, r, g, b, 1.0f, null, light, overlay, false);
            else first.putBulkData(pose, quad, r, g, b, light, overlay);
            if (secondGlint) GlintQuads.write(second, floats, light);
            else if (GlintQuads.canWriteBase(second)) GlintQuads.writeBase(second, pose, quad, null, r, g, b, 1.0f, null, light, overlay, false);
            else second.putBulkData(pose, quad, r, g, b, light, overlay);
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
            if (firstGlint) GlintQuads.write(first, floats, light);
            else if (GlintQuads.canWriteBase(first)) GlintQuads.writeBase(first, pose, quad, null, r, g, b, a, null, light, overlay, readExistingColor);
            else first.putBulkData(pose, quad, r, g, b, a, light, overlay, readExistingColor);
            if (secondGlint) GlintQuads.write(second, floats, light);
            else if (GlintQuads.canWriteBase(second)) GlintQuads.writeBase(second, pose, quad, null, r, g, b, a, null, light, overlay, readExistingColor);
            else second.putBulkData(pose, quad, r, g, b, a, light, overlay, readExistingColor);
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
            if (firstGlint) GlintQuads.write(first, floats, light);
            else if (GlintQuads.canWriteBase(first)) GlintQuads.writeBase(first, pose, quad, brightness, r, g, b, 1.0f, lights, light, overlay, mulColor);
            else first.putBulkData(pose, quad, brightness, r, g, b, lights, overlay, mulColor);
            if (secondGlint) GlintQuads.write(second, floats, light);
            else if (GlintQuads.canWriteBase(second)) GlintQuads.writeBase(second, pose, quad, brightness, r, g, b, 1.0f, lights, light, overlay, mulColor);
            else second.putBulkData(pose, quad, brightness, r, g, b, lights, overlay, mulColor);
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
            if (firstGlint) GlintQuads.write(first, floats, light);
            else if (GlintQuads.canWriteBase(first)) GlintQuads.writeBase(first, pose, quad, brightness, r, g, b, a, lights, light, overlay, mulColor);
            else first.putBulkData(pose, quad, brightness, r, g, b, a, lights, overlay, mulColor);
            if (secondGlint) GlintQuads.write(second, floats, light);
            else if (GlintQuads.canWriteBase(second)) GlintQuads.writeBase(second, pose, quad, brightness, r, g, b, a, lights, light, overlay, mulColor);
            else second.putBulkData(pose, quad, brightness, r, g, b, a, lights, overlay, mulColor);
        } finally {
            if (glint) depth--;
        }
    }
}
