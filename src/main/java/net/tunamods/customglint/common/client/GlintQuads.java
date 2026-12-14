package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import net.minecraftforge.client.model.IQuadTransformer;
import net.tunamods.customglint.common.mixin.BufferBuilderAccessor;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import javax.annotation.Nullable;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;

/**
 * Baked quads transformed once and written straight into glint layer buffers. A glint builder is POSITION_TEX, which
 * Embeddium's putBulkData intrinsic doesn't take, so putBulkData falls through to vanilla's, which allocates per quad
 * and per vertex and repeats the transform for every layer. Render thread only.
 */
public final class GlintQuads {
    private GlintQuads() {}

    // transformed x, y, z, then u, v, then the transformed face normal
    public static final int VERT_FLOATS = 8;

    private static float[] verts = new float[64 * 4 * VERT_FLOATS];
    private static final Vector3f POS = new Vector3f();
    private static final Vector3f NORMAL = new Vector3f();

    // Bumped by every transform: the staged block below belongs to the scratch of one generation.
    private static int generation;

    // Both transforms fill the scratch and return how many floats they used.
    public static int transform(List<BakedQuad> quads, PoseStack.Pose pose) {
        int needed = 0;
        for (int q = 0; q < quads.size(); q++) needed += floats(quads.get(q));
        ensure(needed);
        generation++;
        int o = 0;
        for (int q = 0; q < quads.size(); q++) o = put(pose, quads.get(q), o);
        return o;
    }

    public static int transform(PoseStack.Pose pose, BakedQuad quad) {
        ensure(floats(quad));
        generation++;
        return put(pose, quad, 0);
    }

    // Through Embeddium's bulk writer when the buffer has one, as one block copy into a plain POSITION_TEX builder
    // without it, else one full vertex call each (what putBulkData ends in, so a consumer that wants every element
    // gets it). White: a glint takes its colour from the RenderType.
    //
    // A plain builder took the full vertex call before. In POSITION_TEX that is vanilla's seven element calls a
    // vertex, four of them for elements the format doesn't have: with no Embeddium, 2.7 ms a frame for 90 glinted
    // backpacks in a screen, where 1.21.1 spent 0.76 (2026-12-10).
    public static void write(VertexConsumer vc, int end, int light) {
        int total = end / VERT_FLOATS;
        if (total == 0) return;
        Object writer = SodiumBridge.writer(vc);
        if (writer != null) {
            if (push(writer, total)) return;
        } else if (plainBuilder(vc, DefaultVertexFormat.POSITION_TEX)) {
            stagePositionTex(total);
            ((BufferBuilder) vc).putBulkData(stageView.position(0).limit(total * TEX_STRIDE));
            return;
        }
        float[] v = verts;
        for (int k = 0; k < end; k += VERT_FLOATS) {
            vc.vertex(v[k], v[k + 1], v[k + 2], 1.0f, 1.0f, 1.0f, 1.0f, v[k + 3], v[k + 4],
                    OverlayTexture.NO_OVERLAY, light, v[k + 5], v[k + 6], v[k + 7]);
        }
    }

    private static final RandomSource MODEL_RANDOM = new SingleThreadedRandomSource(42L);
    private static final Direction[] FACES = Direction.values();

    // A baked model's quads into glint layers (glintOnly's, through forVertexWrites), a putBulkData each, in the
    // order ItemRenderer.renderModelLists draws them. Not renderModelLists itself: Embeddium replaces it for any
    // consumer it can push to, encodes each quad as entity vertices and converts those again for every layer, which
    // for 90 two-layer backpacks in a screen was 1.52 ms where 1.21.1 spent 0.97 (2026-12-10).
    public static void drawModel(BakedModel model, PoseStack.Pose pose, VertexConsumer layers, int light) {
        for (Direction face : FACES) {
            MODEL_RANDOM.setSeed(42L);
            drawQuads(model.getQuads(null, face, MODEL_RANDOM), pose, layers, light);
        }
        MODEL_RANDOM.setSeed(42L);
        drawQuads(model.getQuads(null, null, MODEL_RANDOM), pose, layers, light);
    }

    public static void drawQuads(List<BakedQuad> quads, PoseStack.Pose pose, VertexConsumer vc, int light) {
        boolean base = canWriteBase(vc);
        for (int q = 0; q < quads.size(); q++) {
            if (base) {
                writeBase(vc, pose, quads.get(q), null, 1.0f, 1.0f, 1.0f, 1.0f, null, light,
                        OverlayTexture.NO_OVERLAY, false);
            } else {
                vc.putBulkData(pose, quads.get(q), 1.0f, 1.0f, 1.0f, light, OverlayTexture.NO_OVERLAY);
            }
        }
    }

    // No Embeddium, and vc a plain BufferBuilder building in format (a subclass keeps its own writes): one that
    // takes a staged block through Forge's putBulkData(ByteBuffer).
    static boolean plainBuilder(VertexConsumer vc, VertexFormat format) {
        return !SodiumBridge.present() && builderIn(vc, format);
    }

    // A plain BufferBuilder building in format, with or without Embeddium, whose mixins leave the class what it is.
    private static boolean builderIn(VertexConsumer vc, VertexFormat format) {
        return vc.getClass() == BufferBuilder.class && ((BufferBuilder) vc).building()
                && ((BufferBuilderAccessor) vc).customglint$format() == format;
    }

    // A builder vertex below can write.
    static boolean positionTexBuilder(VertexConsumer vc) {
        return builderIn(vc, DefaultVertexFormat.POSITION_TEX);
    }

    // One model vertex into a POSITION_TEX builder (positionTexBuilder). A model that writes a vertex at a time
    // (vanilla's parts without Embeddium, Citadel's boxes always, anything drawn through a recorder) uses the full
    // vertex call, which a builder in any format but NEW_ENTITY and BLOCK takes apart into the seven element calls, and
    // with Oculus installed Iris hooks each of those: six glinted dragons spent 60% of the render thread there (JFR,
    // 2026-12-10). Written as Embeddium's push writes a vertex: room for it and the next one, the bytes, the counters.
    // No endVertex, so nothing that hooks it runs; Iris's hook only fills the formats it extends, and this isn't one.
    static void vertex(BufferBuilder bb, float x, float y, float z, float u, float v) {
        BufferBuilderAccessor at = (BufferBuilderAccessor) bb;
        at.customglint$ensureCapacity(2 * TEX_STRIDE);
        int p = at.customglint$nextElementByte();
        ByteBuffer buf = bb.buffer;
        buf.putFloat(p, x);
        buf.putFloat(p + 4, y);
        buf.putFloat(p + 8, z);
        buf.putFloat(p + 12, u);
        buf.putFloat(p + 16, v);
        at.customglint$nextElementByte(p + TEX_STRIDE);
        at.customglint$vertices(at.customglint$vertices() + 1);
    }

    //region The draw's own quad, without Embeddium
    // Vanilla's putBulkData (Forge's 47.x copy) allocates per quad: two arrays, a MemoryStack buffer view and a
    // Vector3f, and a Vector4f per vertex. Called straight from ItemRenderer the JIT inlines it and sees none of them
    // escape, so a plain icon pays nothing; reached through a GlintLink, one call deeper, it doesn't, and every glinted
    // GUI icon cost about 3 KB a frame (JFR, Embeddium removed). Embeddium replaces that putBulkData with its own, so
    // this only stands in when Embeddium is absent and the end is a plain BufferBuilder, whose putBulkData is that
    // default. Same arithmetic, in the same order, with the scratch below and the quad's ints read in place.

    private static final Vector3f BASE_NORMAL = new Vector3f();
    private static final Vector4f BASE_POS = new Vector4f();
    // the quad's ints read as BLOCK-format bytes, as vanilla's native-order buffer reads them
    private static final boolean LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;

    // No Embeddium, and vc a plain BufferBuilder (a subclass, a recorder or another link keeps its own putBulkData).
    static boolean canWriteBase(VertexConsumer vc) {
        return LITTLE_ENDIAN && !SodiumBridge.present() && vc.getClass() == BufferBuilder.class;
    }

    // null colorMuls means all 1, null lights means all light.
    static void writeBase(VertexConsumer vc, PoseStack.Pose pose, BakedQuad quad, @Nullable float[] colorMuls,
                          float r, float g, float b, float a, @Nullable int[] lights, int light, int overlay,
                          boolean mulColor) {
        int[] data = quad.getVertices();
        Vec3i dir = quad.getDirection().getNormal();
        Matrix4f m = pose.pose();
        Matrix3f nm = pose.normal();
        // one normal for the quad, which a vertex with a baked normal overwrites for the ones after it, as Forge's does
        Vector3f n = nm.transform(BASE_NORMAL.set(dir.getX(), dir.getY(), dir.getZ()));
        int count = data.length / 8;
        for (int k = 0; k < count; k++) {
            int base = k * 8;
            float x = Float.intBitsToFloat(data[base]), y = Float.intBitsToFloat(data[base + 1]), z = Float.intBitsToFloat(data[base + 2]);
            int color = data[base + 3];
            float mul = colorMuls != null ? colorMuls[k] : 1.0f;
            float cr, cg, cb;
            if (mulColor) {
                cr = (color & 255) / 255.0f * mul * r;
                cg = (color >> 8 & 255) / 255.0f * mul * g;
                cb = (color >> 16 & 255) / 255.0f * mul * b;
            } else {
                cr = mul * r;
                cg = mul * g;
                cb = mul * b;
            }
            int packed = lights != null ? lights[k] : light;
            int baked = data[base + 6];
            int lightmap = Math.max(packed & 0xFFFF, baked & 0xFFFF) | (Math.max(packed >> 16 & 0xFFFF, baked >>> 16 & 0xFFFF) << 16);
            float u = Float.intBitsToFloat(data[base + 4]), v = Float.intBitsToFloat(data[base + 5]);
            m.transform(BASE_POS.set(x, y, z, 1.0f));
            int normal = data[base + 7];
            byte nx = (byte) normal, ny = (byte) (normal >> 8), nz = (byte) (normal >> 16);
            if (nx != 0 || ny != 0 || nz != 0) n.set(nx / 127f, ny / 127f, nz / 127f).mul(nm);
            float alpha = mulColor ? a * (color >>> 24 & 255) / 255.0f : a;
            vc.vertex(BASE_POS.x(), BASE_POS.y(), BASE_POS.z(), cr, cg, cb, alpha, u, v, overlay, lightmap, n.x(), n.y(), n.z());
        }
    }
    //endregion

    // POSITION_TEX: x, y, z, u, v as floats
    private static final int TEX_STRIDE = 20;

    // The scratch staged as POSITION_TEX vertices, kept for the generation it was built from: every glint end of one
    // quad (a GlintLink chain, cg_drawGlintUnderPack's layers) takes the same bytes, so it is built once and pushed to each.
    // Built per end before, which on 1.21.1's MekaSuits (2-3 glint layers a piece) put the staging loop in 13 of 33
    // render-thread CPU samples. Embeddium's BufferBuilder push only reads the source (copyMemory or copySlow into its
    // own buffer), so one block serves every end. Native memory of its own, grown and never freed (as the scratch
    // array). Pushed in one call: the 1024-vertex chunks only existed for the MemoryStack's size. stageView is the
    // same block as a buffer, for a plain builder's putBulkData.
    private static long stage;
    private static int stageBytes;
    private static int stagedGeneration = -1;
    private static ByteBuffer stageView;

    private static long stage(int bytes) {
        if (bytes > stageBytes) {
            int cap = Math.max(bytes, stageBytes * 2);
            long grown = stage == 0L ? MemoryUtil.nmemAlloc(cap) : MemoryUtil.nmemRealloc(stage, cap);
            if (grown == 0L) throw new OutOfMemoryError("GlintQuads staging, " + cap + " bytes");
            stage = grown;
            stageBytes = cap;
            stageView = MemoryUtil.memByteBuffer(grown, cap);
            stagedGeneration = -1;
        }
        return stage;
    }

    // The scratch's first total vertices as POSITION_TEX in the staging block, built once per generation.
    private static long stagePositionTex(int total) {
        long ptr = stage(total * TEX_STRIDE);
        if (stagedGeneration != generation) {
            float[] v = verts;
            for (int i = 0; i < total; i++) {
                int k = i * VERT_FLOATS;
                long p = ptr + (long) i * TEX_STRIDE;
                MemoryUtil.memPutFloat(p, v[k]);
                MemoryUtil.memPutFloat(p + 4, v[k + 1]);
                MemoryUtil.memPutFloat(p + 8, v[k + 2]);
                MemoryUtil.memPutFloat(p + 12, v[k + 3]);
                MemoryUtil.memPutFloat(p + 16, v[k + 4]);
            }
            stagedGeneration = generation;
        }
        return ptr;
    }

    // False when the push failed and write puts the vertices in the vanilla way.
    private static boolean push(Object writer, int total) {
        long ptr = stagePositionTex(total);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            return SodiumBridge.pushPositionTex(writer, stack, ptr, total);
        }
    }

    private static int floats(BakedQuad quad) {
        return quad.getVertices().length / IQuadTransformer.STRIDE * VERT_FLOATS;
    }

    private static void ensure(int needed) {
        if (verts.length < needed) verts = new float[Math.max(needed, verts.length * 2)];
    }

    private static int put(PoseStack.Pose pose, BakedQuad quad, int o) {
        int stride = IQuadTransformer.STRIDE, posAt = IQuadTransformer.POSITION, uvAt = IQuadTransformer.UV0;
        float[] out = verts;
        Matrix4f m = pose.pose();
        int[] data = quad.getVertices();
        Vec3i dir = quad.getDirection().getNormal();
        pose.normal().transform(dir.getX(), dir.getY(), dir.getZ(), NORMAL);
        for (int base = 0; base + stride <= data.length; base += stride) {
            m.transformPosition(Float.intBitsToFloat(data[base + posAt]), Float.intBitsToFloat(data[base + posAt + 1]),
                    Float.intBitsToFloat(data[base + posAt + 2]), POS);
            out[o]     = POS.x;
            out[o + 1] = POS.y;
            out[o + 2] = POS.z;
            out[o + 3] = Float.intBitsToFloat(data[base + uvAt]);
            out[o + 4] = Float.intBitsToFloat(data[base + uvAt + 1]);
            out[o + 5] = NORMAL.x;
            out[o + 6] = NORMAL.y;
            out[o + 7] = NORMAL.z;
            o += VERT_FLOATS;
        }
        return o;
    }
}
