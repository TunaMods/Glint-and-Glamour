package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.neoforged.neoforge.client.extensions.IVertexConsumerExtension;

import javax.annotation.Nullable;

/**
 * One link of CustomGlintRenderer.combine's chain. Vanilla's two-way consumer for vertex calls, so Sodium still
 * treats the chain as a bulk writer when every end is one. putBulkData goes per end instead of through the interface
 * default (which Sodium boxes and vanilla allocates in): a glint end gets the quad transformed once (GlintQuads),
 * shared down the chain; a plain BufferBuilder end gets GlintQuads.writeBase without Sodium, and Sodium's own encoder
 * (SodiumBridge) when Sodium encodes its format; any other end gets the overload this link was called with, so a
 * consumer that overrides only one keeps working. A model vertex goes to a POSITION_TEX glint end as position and uv
 * alone (GlintQuads.vertex).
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
    public void addVertex(float x, float y, float z, int color, float u, float v, int overlay, int light, float nx,
                          float ny, float nz) {
        if (firstPlain) GlintQuads.vertex((BufferBuilder) first, x, y, z, u, v);
        else first.addVertex(x, y, z, color, u, v, overlay, light, nx, ny, nz);
        if (secondPlain) GlintQuads.vertex((BufferBuilder) second, x, y, z, u, v);
        else second.addVertex(x, y, z, color, u, v, overlay, light, nx, ny, nz);
    }

    // Built from these same ends (CustomGlintRenderer.combine's reuse).
    boolean joins(VertexConsumer first, boolean firstGlint, VertexConsumer second, boolean secondGlint) {
        return this.first == first && this.second == second && this.firstGlint == firstGlint
                && this.secondGlint == secondGlint;
    }

    private static final int PLAIN = 0, NEOFORGE = 1, ARRAYS = 2;

    private static void enter(PoseStack.Pose pose, BakedQuad quad) {
        if (depth++ == 0) floats = GlintQuads.transform(pose, quad);
    }

    @Override
    public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float r, float g, float b, float a, int light,
                            int overlay) {
        both(PLAIN, pose, quad, null, r, g, b, a, null, light, overlay, false);
    }

    // NeoForge's overload, the one ItemRenderer.renderQuadList calls
    @Override
    public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float r, float g, float b, float a, int light,
                            int overlay, boolean readExistingColor) {
        both(NEOFORGE, pose, quad, null, r, g, b, a, null, light, overlay, readExistingColor);
    }

    @Override
    public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float[] brightness, float r, float g, float b,
                            float a, int[] lights, int overlay, boolean readAlpha) {
        both(ARRAYS, pose, quad, brightness, r, g, b, a, lights, lights.length > 0 ? lights[0] : 0, overlay, readAlpha);
    }

    private void both(int form, PoseStack.Pose pose, BakedQuad quad, @Nullable float[] brightness, float r, float g,
                      float b, float a, @Nullable int[] lights, int light, int overlay, boolean readColor) {
        boolean glint = firstGlint || secondGlint;
        try {
            if (glint) enter(pose, quad);
            end(first, firstGlint, form, pose, quad, brightness, r, g, b, a, lights, light, overlay, readColor);
            end(second, secondGlint, form, pose, quad, brightness, r, g, b, a, lights, light, overlay, readColor);
        } finally {
            if (glint) depth--;
        }
    }

    // An end that is neither a glint nor a plain builder gets the overload the link was called with (form).
    private static void end(VertexConsumer end, boolean glintEnd, int form, PoseStack.Pose pose, BakedQuad quad,
                            @Nullable float[] brightness, float r, float g, float b, float a, @Nullable int[] lights,
                            int light, int overlay, boolean readColor) {
        if (glintEnd) GlintQuads.write(end, floats, light);
        else if (GlintQuads.canWriteBase(end)) GlintQuads.writeBase(end, pose, quad, brightness, r, g, b, a, lights, light, overlay, readColor);
        else if (form == ARRAYS) put(end, pose, quad, brightness, r, g, b, a, lights, overlay, readColor);
        else if (form == NEOFORGE) putBulk(end, pose, quad, r, g, b, a, light, overlay, readColor);
        else put(end, pose, quad, r, g, b, a, light, overlay);
    }

    // NeoForge's overload is a default that makes a float[4] of ones and an int[4] of the light per quad and passes
    // them to vanilla's array overload, the one Sodium encodes. For an end that keeps that default, make the same call
    // with arrays of our own: 150 KB a frame for a screen of glinted icons (JFR). An end that overrides it gets it.
    private static final float[] ONES = {1.0f, 1.0f, 1.0f, 1.0f};
    private static final int[] LIGHTS = new int[4];
    private static final ClassValue<Boolean> OVERRIDES_EXTENSION = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("putBulkData", PoseStack.Pose.class, BakedQuad.class, float.class, float.class,
                        float.class, float.class, int.class, int.class, boolean.class).getDeclaringClass()
                        != IVertexConsumerExtension.class;
            } catch (NoSuchMethodException e) {
                return true;
            }
        }
    };

    private static void putBulk(VertexConsumer end, PoseStack.Pose pose, BakedQuad quad, float r, float g, float b,
                                float a, int light, int overlay, boolean readExistingColor) {
        if (OVERRIDES_EXTENSION.get(end.getClass())) {
            end.putBulkData(pose, quad, r, g, b, a, light, overlay, readExistingColor);
            return;
        }
        int[] lights = LIGHTS;
        lights[0] = light; lights[1] = light; lights[2] = light; lights[3] = light;
        put(end, pose, quad, ONES, r, g, b, a, lights, overlay, readExistingColor);
    }

    // A builder Sodium encodes gets Sodium's encoder straight from SodiumBridge: its putBulkData wrapper allocates an
    // Operation per quad, 78 KB a frame for a screen of glinted icons (JFR).
    private static void put(VertexConsumer end, PoseStack.Pose pose, BakedQuad quad, float r, float g, float b, float a,
                            int light, int overlay) {
        if (SodiumBridge.encodes(end)) SodiumBridge.encode(end, pose, quad, r, g, b, a, light, overlay);
        else end.putBulkData(pose, quad, r, g, b, a, light, overlay);
    }

    private static void put(VertexConsumer end, PoseStack.Pose pose, BakedQuad quad, float[] brightness, float r,
                            float g, float b, float a, int[] lights, int overlay, boolean readAlpha) {
        if (SodiumBridge.encodes(end)) SodiumBridge.encode(end, pose, quad, brightness, r, g, b, a, lights, overlay, readAlpha);
        else end.putBulkData(pose, quad, brightness, r, g, b, a, lights, overlay, readAlpha);
    }

    /**
     * A lone glint layer for a baked-quad draw (CustomGlintRenderer.combineForQuads) or a model that writes a vertex
     * at a time (CustomGlintRenderer.forVertexWrites): putBulkData through GlintQuads, a model vertex as a link
     * writes one, every other call passed on. Not for a vanilla model walk, which wants the bare builder so Sodium
     * writes it in bulk.
     */
    static final class Single implements VertexConsumer {
        private final VertexConsumer glint;
        private final boolean plain;

        Single(VertexConsumer glint) {
            this.glint = glint;
            this.plain = GlintQuads.positionTexBuilder(glint);
        }

        private void quad(PoseStack.Pose pose, BakedQuad quad, int light) {
            GlintQuads.write(glint, GlintQuads.transform(pose, quad), light);
        }

        @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float r, float g, float b, float a, int light, int overlay) { quad(pose, quad, light); }
        @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float r, float g, float b, float a, int light, int overlay, boolean readExistingColor) { quad(pose, quad, light); }
        @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float[] brightness, float r, float g, float b, float a, int[] lights, int overlay, boolean readAlpha) { quad(pose, quad, lights.length > 0 ? lights[0] : 0); }
        @Override public VertexConsumer addVertex(float x, float y, float z) { glint.addVertex(x, y, z); return this; }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { glint.setColor(r, g, b, a); return this; }
        @Override public VertexConsumer setUv(float u, float v) { glint.setUv(u, v); return this; }
        @Override public VertexConsumer setUv1(int u, int v) { glint.setUv1(u, v); return this; }
        @Override public VertexConsumer setUv2(int u, int v) { glint.setUv2(u, v); return this; }
        @Override public VertexConsumer setNormal(float nx, float ny, float nz) { glint.setNormal(nx, ny, nz); return this; }
        @Override public void addVertex(float x, float y, float z, int color, float u, float v, int overlay, int light,
                                        float nx, float ny, float nz) {
            if (plain) GlintQuads.vertex((BufferBuilder) glint, x, y, z, u, v);
            else glint.addVertex(x, y, z, color, u, v, overlay, light, nx, ny, nz);
        }
    }
}
