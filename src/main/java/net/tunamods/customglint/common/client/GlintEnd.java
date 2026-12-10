package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.block.model.BakedQuad;

/**
 * A glint drawn through one layer and nothing else, where CustomGlintRenderer.combine has no chain to build: what a
 * GlintLink does for a glint end, for a plain POSITION_TEX builder on its own (combine without Embeddium,
 * CustomGlintRenderer.forVertexWrites with it). A model vertex is written as position and uv, a baked quad through
 * GlintQuads.
 */
final class GlintEnd implements VertexConsumer {
    private final BufferBuilder builder;

    GlintEnd(BufferBuilder builder) {
        this.builder = builder;
    }

    @Override
    public void vertex(float x, float y, float z, float red, float green, float blue, float alpha, float u, float v,
                       int overlay, int light, float nx, float ny, float nz) {
        GlintQuads.vertex(builder, x, y, z, u, v);
    }

    private void put(PoseStack.Pose pose, BakedQuad quad, int light) {
        GlintQuads.write(builder, GlintQuads.transform(pose, quad), light);
    }

    @Override
    public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float r, float g, float b, int light, int overlay) {
        put(pose, quad, light);
    }

    @Override
    public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float r, float g, float b, float a, int light,
                            int overlay, boolean readExistingColor) {
        put(pose, quad, light);
    }

    @Override
    public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float[] brightness, float r, float g, float b,
                            int[] lights, int overlay, boolean mulColor) {
        put(pose, quad, lights.length > 0 ? lights[0] : 0);
    }

    @Override
    public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float[] brightness, float r, float g, float b,
                            float a, int[] lights, int overlay, boolean mulColor) {
        put(pose, quad, lights.length > 0 ? lights[0] : 0);
    }

    @Override public VertexConsumer vertex(double x, double y, double z) { builder.vertex(x, y, z); return this; }
    @Override public VertexConsumer color(int r, int g, int b, int a) { builder.color(r, g, b, a); return this; }
    @Override public VertexConsumer uv(float u, float v) { builder.uv(u, v); return this; }
    @Override public VertexConsumer overlayCoords(int u, int v) { builder.overlayCoords(u, v); return this; }
    @Override public VertexConsumer uv2(int u, int v) { builder.uv2(u, v); return this; }
    @Override public VertexConsumer normal(float x, float y, float z) { builder.normal(x, y, z); return this; }
    @Override public void endVertex() { builder.endVertex(); }
    @Override public void defaultColor(int r, int g, int b, int a) { builder.defaultColor(r, g, b, a); }
    @Override public void unsetDefaultColor() { builder.unsetDefaultColor(); }
}
