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
import net.minecraft.util.FastColor;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;
import net.neoforged.neoforge.client.model.IQuadTransformer;
import net.tunamods.customglint.common.mixin.BufferBuilderAccessor;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import javax.annotation.Nullable;
import java.nio.ByteOrder;
import java.util.List;

/**
 * Baked quads transformed once and written straight into glint layer buffers. Sodium wraps both of vanilla's
 * putBulkData and takes its own encoder only for a BufferBuilder in a format it knows; a glint builder is POSITION_TEX
 * and the rest (multi-consumers, wrappers) aren't builders, so every glint layer of every quad had its arguments boxed
 * and then ran vanilla's putBulkData, which allocates per quad and per vertex and repeats the transform per layer.
 * Render thread only.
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

    // As one block copy into a plain builder, through Sodium's bulk writer for any other buffer that has one, else
    // one full vertex call each (what putBulkData ends in, so a consumer that wants every element gets it). White: a
    // glint takes its colour from the RenderType. A model glint layer is NEW_ENTITY off a shader pack
    // (CustomGlintRenderer.modelGlintEntityFormat), the rest POSITION_TEX; Sodium's writer takes only the builder's
    // own format. Sodium's push into a builder in its own format is copyIn's reserve, copy and counters, so a plain
    // builder gets the copy with Sodium installed too, without a writer lookup and a stack frame for every quad.
    public static void write(VertexConsumer vc, int end, int light) {
        int total = end / VERT_FLOATS;
        if (total == 0) return;
        if (builderIn(vc, DefaultVertexFormat.POSITION_TEX)) {
            copyIn((BufferBuilder) vc, stagePositionTex(total), total, TEX_STRIDE);
            return;
        }
        if (LITTLE_ENDIAN && builderIn(vc, DefaultVertexFormat.NEW_ENTITY)) {
            copyIn((BufferBuilder) vc, stageEntity(total, light), total, ENTITY_STRIDE);
            return;
        }
        Object writer = SodiumBridge.writer(vc, DefaultVertexFormat.POSITION_TEX);
        if (writer != null) {
            if (push(writer, stagePositionTex(total), total, DefaultVertexFormat.POSITION_TEX)) return;
        } else if (LITTLE_ENDIAN && (writer = SodiumBridge.writer(vc, DefaultVertexFormat.NEW_ENTITY)) != null) {
            if (push(writer, stageEntity(total, light), total, DefaultVertexFormat.NEW_ENTITY)) return;
        }
        float[] v = verts;
        for (int k = 0; k < end; k += VERT_FLOATS) {
            vc.addVertex(v[k], v[k + 1], v[k + 2], 0xFFFFFFFF, v[k + 3], v[k + 4],
                    OverlayTexture.NO_OVERLAY, light, v[k + 5], v[k + 6], v[k + 7]);
        }
    }

    private static final RandomSource MODEL_RANDOM = new SingleThreadedRandomSource(42L);
    private static final Direction[] FACES = Direction.values();

    // A baked model's quads into glint layers (CustomGlintRenderer.combineForQuads'), a putBulkData each, in the order
    // ItemRenderer.renderModelLists draws them. Not renderModelLists itself, which makes a RandomSource per call and
    // which Sodium wraps per quad list: an Operation and two boxed ints each time, for a consumer it then declines.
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
                vc.putBulkData(pose, quads.get(q), 1.0f, 1.0f, 1.0f, 1.0f, light, OverlayTexture.NO_OVERLAY);
            }
        }
    }

    // No Sodium, and vc a plain BufferBuilder building in format (a subclass keeps its own writes): one that takes a
    // staged block through copyIn. Without Sodium there is no shader mod either, so nothing extends the format.
    static boolean plainBuilder(VertexConsumer vc, VertexFormat format) {
        return !SodiumBridge.present() && builderIn(vc, format);
    }

    // A plain BufferBuilder building in format, with or without Sodium, whose mixins leave the class what it is.
    private static boolean builderIn(VertexConsumer vc, VertexFormat format) {
        return vc.getClass() == BufferBuilder.class && ((BufferBuilder) vc).building
                && ((BufferBuilderAccessor) vc).cg$format() == format;
    }

    // A builder vertex below can write.
    static boolean positionTexBuilder(VertexConsumer vc) {
        return builderIn(vc, DefaultVertexFormat.POSITION_TEX);
    }

    // One model vertex into a POSITION_TEX builder (positionTexBuilder). A model that writes a vertex at a time
    // (vanilla's parts without Sodium, Uranus's boxes always, anything drawn through a recorder) uses the full vertex
    // call, which a builder in any format but NEW_ENTITY and BLOCK takes apart into six element calls, each with its
    // missing-element bookkeeping. On 1.20.1 six glinted dragons spent 60% of the render thread there (JFR,
    // 2026-12-10). Written as Sodium's push writes a vertex: room for it, the bytes, the counters. The shader mod's
    // end-of-vertex hook only fills the formats it extends, and this isn't one.
    static void vertex(BufferBuilder bb, float x, float y, float z, float u, float v) {
        BufferBuilderAccessor at = (BufferBuilderAccessor) bb;
        long p = at.cg$buffer().reserve(TEX_STRIDE);
        MemoryUtil.memPutFloat(p, x);
        MemoryUtil.memPutFloat(p + 4, y);
        MemoryUtil.memPutFloat(p + 8, z);
        MemoryUtil.memPutFloat(p + 12, u);
        MemoryUtil.memPutFloat(p + 16, v);
        at.cg$setVertices(at.cg$vertices() + 1);
        at.cg$setVertexPointer(p);
        at.cg$setElementsToFill(0);
    }

    // count staged vertices of stride bytes each into a plain builder (builderIn), as Sodium's push copies a block.
    static void copyIn(BufferBuilder bb, long src, int count, int stride) {
        BufferBuilderAccessor at = (BufferBuilderAccessor) bb;
        int bytes = count * stride;
        long dst = at.cg$buffer().reserve(bytes);
        MemoryUtil.memCopy(src, dst, bytes);
        at.cg$setVertices(at.cg$vertices() + count);
        at.cg$setVertexPointer(dst + bytes - stride);
        at.cg$setElementsToFill(0);
    }

    //region The draw's own quad, without Sodium
    // Vanilla's putBulkData (NeoForge 21.1's) allocates per quad: two arrays, a MemoryStack buffer view and two
    // Vector3f. Sodium replaces it for a builder in a format it knows, so this only stands in when Sodium is absent and
    // the end is a plain BufferBuilder, whose putBulkData is that default. Same arithmetic, in the same order, with the
    // scratch below and the quad's ints read in place.

    private static final Vector3f BASE_NORMAL = new Vector3f();
    private static final Vector3f BASE_POS = new Vector3f();
    // the quad's ints read as BLOCK-format bytes, as vanilla's native-order buffer reads them
    private static final boolean LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;

    // No Sodium, and vc a plain BufferBuilder (a subclass, a recorder or another link keeps its own putBulkData).
    static boolean canWriteBase(VertexConsumer vc) {
        return LITTLE_ENDIAN && !SodiumBridge.present() && vc.getClass() == BufferBuilder.class;
    }

    // null brightness means all 1, null lights means all light.
    static void writeBase(VertexConsumer vc, PoseStack.Pose pose, BakedQuad quad, @Nullable float[] brightness,
                          float r, float g, float b, float a, @Nullable int[] lights, int light, int overlay,
                          boolean readAlpha) {
        int[] data = quad.getVertices();
        int stride = IQuadTransformer.STRIDE;
        Vec3i dir = quad.getDirection().getNormal();
        Matrix4f m = pose.pose();
        // one normal for the quad, which a vertex with a baked normal overwrites for the ones after it, as NeoForge's does
        Vector3f n = pose.transformNormal(dir.getX(), dir.getY(), dir.getZ(), BASE_NORMAL);
        int alpha = (int) (a * 255.0f);
        int count = data.length / stride;
        for (int k = 0; k < count; k++) {
            int base = k * stride;
            float x = Float.intBitsToFloat(data[base + IQuadTransformer.POSITION]);
            float y = Float.intBitsToFloat(data[base + IQuadTransformer.POSITION + 1]);
            float z = Float.intBitsToFloat(data[base + IQuadTransformer.POSITION + 2]);
            int color = data[base + IQuadTransformer.COLOR];
            float mul = brightness != null ? brightness[k] : 1.0f;
            float cr, cg, cb;
            if (readAlpha) {
                cr = (color & 255) * mul * r;
                cg = (color >> 8 & 255) * mul * g;
                cb = (color >> 16 & 255) * mul * b;
            } else {
                cr = mul * r * 255.0f;
                cg = mul * g * 255.0f;
                cb = mul * b * 255.0f;
            }
            int vertexAlpha = readAlpha ? (int) ((a * (color >>> 24 & 255) / 255.0f) * 255) : alpha;
            int argb = FastColor.ARGB32.color(vertexAlpha, (int) cr, (int) cg, (int) cb);
            int packed = lights != null ? lights[k] : light;
            int baked = data[base + IQuadTransformer.UV2];
            int lightmap = Math.max(packed & 0xFFFF, baked & 0xFFFF) | (Math.max(packed >> 16 & 0xFFFF, baked >>> 16) << 16);
            float u = Float.intBitsToFloat(data[base + IQuadTransformer.UV0]);
            float v = Float.intBitsToFloat(data[base + IQuadTransformer.UV0 + 1]);
            m.transformPosition(x, y, z, BASE_POS);
            int normal = data[base + IQuadTransformer.NORMAL];
            byte nx = (byte) normal, ny = (byte) (normal >> 8), nz = (byte) (normal >> 16);
            if (nx != 0 || ny != 0 || nz != 0) n.set(nx / 127f, ny / 127f, nz / 127f).mul(pose.normal());
            vc.addVertex(BASE_POS.x(), BASE_POS.y(), BASE_POS.z(), argb, u, v, overlay, lightmap, n.x(), n.y(), n.z());
        }
    }
    //endregion

    // POSITION_TEX: x, y, z, u, v as floats
    private static final int TEX_STRIDE = 20;

    // The scratch staged as vertices, kept for the generation it was built from: every glint end of one quad (a
    // GlintLink chain, writeGlintQuads' layers) takes the same bytes, so it is built once and pushed to each. Built
    // per end before, which on MekaSuits (2-3 glint layers a piece, NEW_ENTITY) put the staging loop in 13 of 33
    // render-thread CPU samples. Native memory of its own, grown and never freed (as the scratch array).
    private static long stage;
    private static int stageBytes;
    private static int stagedGeneration = -1, stagedLight;
    @Nullable private static VertexFormat stagedFormat;

    private static long stage(int bytes) {
        if (bytes > stageBytes) {
            int cap = Math.max(bytes, stageBytes * 2);
            long grown = stage == 0L ? MemoryUtil.nmemAlloc(cap) : MemoryUtil.nmemRealloc(stage, cap);
            if (grown == 0L) throw new OutOfMemoryError("GlintQuads staging, " + cap + " bytes");
            stage = grown;
            stageBytes = cap;
            stagedGeneration = -1;
        }
        return stage;
    }

    // False when the push failed and write puts the vertices in the vanilla way.
    private static boolean push(Object writer, long ptr, int total, VertexFormat format) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            return SodiumBridge.push(writer, stack, ptr, total, format);
        }
    }

    // The scratch's first total vertices as POSITION_TEX in the staging block.
    private static long stagePositionTex(int total) {
        long ptr = stage(total * TEX_STRIDE);
        if (stagedGeneration != generation || stagedFormat != DefaultVertexFormat.POSITION_TEX) {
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
            stagedFormat = DefaultVertexFormat.POSITION_TEX;
        }
        return ptr;
    }

    // NEW_ENTITY: position, color, uv, overlay, light, normal (padded), laid out as vanilla's little-endian byte
    // writes land (the same layout GlowOutlineRenderer.SilhouetteConsumer.push writes)
    private static final int ENTITY_STRIDE = 36;

    // stagePositionTex for a NEW_ENTITY builder: white, no overlay, the draw's light, the transformed face normal. A
    // quad's four vertices carry one normal (put), so it is packed once per run of equal normals.
    private static long stageEntity(int total, int light) {
        long ptr = stage(total * ENTITY_STRIDE);
        if (stagedGeneration != generation || stagedFormat != DefaultVertexFormat.NEW_ENTITY || stagedLight != light) {
            float[] v = verts;
            float nx = Float.NaN, ny = 0.0f, nz = 0.0f;
            int packed = 0;
            for (int i = 0; i < total; i++) {
                int k = i * VERT_FLOATS;
                long p = ptr + (long) i * ENTITY_STRIDE;
                MemoryUtil.memPutFloat(p, v[k]);
                MemoryUtil.memPutFloat(p + 4, v[k + 1]);
                MemoryUtil.memPutFloat(p + 8, v[k + 2]);
                MemoryUtil.memPutInt(p + 12, 0xFFFFFFFF);
                MemoryUtil.memPutFloat(p + 16, v[k + 3]);
                MemoryUtil.memPutFloat(p + 20, v[k + 4]);
                MemoryUtil.memPutInt(p + 24, OverlayTexture.NO_OVERLAY);
                MemoryUtil.memPutInt(p + 28, light);
                if (v[k + 5] != nx || v[k + 6] != ny || v[k + 7] != nz) {
                    nx = v[k + 5]; ny = v[k + 6]; nz = v[k + 7];
                    packed = normalByte(nx) | normalByte(ny) << 8 | normalByte(nz) << 16;
                }
                MemoryUtil.memPutInt(p + 32, packed);
            }
            stagedGeneration = generation;
            stagedFormat = DefaultVertexFormat.NEW_ENTITY;
            stagedLight = light;
        }
        return ptr;
    }

    // as BufferBuilder.setNormal packs one component
    private static int normalByte(float f) {
        return ((byte) ((int) (Mth.clamp(f, -1.0f, 1.0f) * 127.0f))) & 0xFF;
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
        pose.transformNormal(dir.getX(), dir.getY(), dir.getZ(), NORMAL);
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
