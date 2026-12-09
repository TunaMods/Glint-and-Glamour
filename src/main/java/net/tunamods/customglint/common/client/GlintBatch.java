package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.IndexType;
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.ScissorState;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.DynamicUniforms;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import net.tunamods.customglint.common.GlintProfiler;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import javax.annotation.Nullable;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Consumer;

/**
 * Our own deferred vertex batch for the passes that draw outside vanilla's feature dispatch: the glow mask,
 * the post-shader glint/chromatic overlays and the translucent-shell glint. 26.2 removed the immediate
 * {@code MultiBufferSource.BufferSource} these used to accumulate into; this is the same idea on top of the
 * {@link StagedVertexBuffer} vanilla's feature renderers now use. One {@code Draw} per {@link RenderType},
 * which {@link #flush} uploads once and draws in one render pass per target ({@link Run}), so
 * {@code RenderSystem.outputColor/DepthTextureOverride} still redirects the draws into an isolated target.
 *
 * <p>A staged buffer builds one draw at a time on its one staging buffer: a vertex for another draw finishes
 * the mesh being built and makes a new builder. The drains write an object's layers in turn, each a draw, so
 * every type gets a builder on a buffer of its own here, as 26.1.2's fixed buffers per type were, and its
 * mesh is handed to the staged draw whole at flush. Written through the staged builder, 24 glinting backpacks
 * cost 3.5 MB and 2.4 ms a frame in the overlay drain under a pack (suite 045741).
 *
 * <p>A type of {@code ENTITY} quads, which the masks and the glint overlays are, is written straight into its
 * buffer with no {@code BufferBuilder} ({@link DrawConsumer}).
 */
public final class GlintBatch implements AutoCloseable {
    private static final int INITIAL_CAPACITY = 262144;
    // A type's own buffer starts at vanilla's size for a transient type and grows with what is written.
    private static final int TYPE_BUFFER_BYTES = RenderType.TRANSIENT_BUFFER_SIZE;
    private static final Vector4f WHITE = new Vector4f(1.0f, 1.0f, 1.0f, 1.0f);
    private static final Vector3f NO_OFFSET = new Vector3f();
    private static final VertexFormat ENTITY = DefaultVertexFormat.ENTITY;
    private static final int ENTITY_BYTES = ENTITY.getVertexSize();
    private static final int COLOR = ENTITY.getElement("Color").offset(), UV0 = ENTITY.getElement("UV0").offset(),
            UV1 = ENTITY.getElement("UV1").offset(), UV2 = ENTITY.getElement("UV2").offset(),
            NORMAL = ENTITY.getElement("Normal").offset();
    private static final boolean LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
    private static final int FULL_BRIGHT = 0x00F000F0;
    // Far more than a type holds. A view only gives addresses a bound, so it may run past what is reserved.
    private static final int VIEW_BYTES = 1 << 24;

    private final StagedVertexBuffer staged;
    private final Map<RenderType, DrawConsumer> consumers = new LinkedHashMap<>();
    private final ArrayDeque<Buffer> spare = new ArrayDeque<>();
    // The most buffers in use at once this frame and since the last trim, and the frames counted toward the next.
    private int framePeak, windowPeak, windowFrames;
    // The draws of the flush in progress, in draw order.
    private final List<DrawConsumer> order = new ArrayList<>();
    private final List<StagedVertexBuffer.ExecuteInfo> infos = new ArrayList<>();
    private DynamicUniforms.Transform[] transforms = new DynamicUniforms.Transform[0];

    public GlintBatch(String label) {
        this.staged = new StagedVertexBuffer(() -> label, INITIAL_CAPACITY);
    }

    // Appends to rt's draw in this batch. Safe to hold alongside others.
    public VertexConsumer getBuffer(RenderType rt) {
        return draw(rt);
    }

    // One object's silhouette in rt's draw: each vertex is given argb and widens box, which is
    // {minX, minY, minZ, maxX, maxY, maxZ}. The type must be of ENTITY quads, as the mask types are.
    public VertexConsumer mask(RenderType rt, int argb, float[] box) {
        DrawConsumer draw = draw(rt);
        if (!draw.direct) throw new IllegalArgumentException("mask type is not of ENTITY quads: " + rt);
        return new MaskConsumer(draw, colorBytes(argb), box);
    }

    private DrawConsumer draw(RenderType rt) {
        // get first: computeIfAbsent's lambda captures this batch, a fresh object on every call, and this runs
        // per glowing body, per item atlas and per overlay quad every frame.
        DrawConsumer consumer = consumers.get(rt);
        if (consumer != null) return consumer;
        // Read with Iris's level switch off: while a pack renders the level it swaps ENTITY for its wide format
        // in RenderType.format() and in the pipeline's own binding, and a draw laid out wide is read at the wrong
        // stride once the level is over, which is when every batch draws. It was lines off every body ring,
        // whose mask is taken in phase.
        VertexFormat format;
        boolean wasLevel = IrisCompat.beginPlainBuilders();
        try {
            format = rt.format();
        } finally {
            IrisCompat.endPlainBuilders(wasLevel);
        }
        StagedVertexBuffer.Draw draw = staged.appendDraw(format, rt.primitiveTopology(),
                rt.sortOnUpload() ? RenderSystem.getProjectionType().vertexSorting() : null);
        Buffer buffer = spare.poll();
        consumer = new DrawConsumer(rt, draw, format, buffer != null ? buffer : new Buffer());
        consumers.put(rt, consumer);
        framePeak = Math.max(framePeak, consumers.size());
        return consumer;
    }

    public boolean isEmpty() {
        return consumers.isEmpty();
    }

    // The first types draw before the rest, each in the order it was first asked for. The batch is empty after,
    // whether or not the draw threw.
    public void flush(Iterable<RenderType> first) {
        if (!consumers.isEmpty()) run(first, this, null, null, null, 0.0);
    }

    public void flush() {
        flush(List.of());
    }

    public void flushClearing(RenderTarget target, Vector4fc color, double depth, Iterable<RenderType> first) {
        flushClearing(target, color, depth, first, this, null);
    }

    /**
     * Clears {@code target}, then draws {@code a} and {@code b} into it, in that order, in one render pass.
     *
     * <p>A clear and a flush on their own each bind the target's framebuffer. A glowing figure in a screen cleared
     * its mask, drew its armor silhouettes and drew its body silhouette as three binds, twelve figures a frame:
     * the clear alone was a third of the figure drain (JFR jfr-20261208-075507, entity_armor_glint_glow). The clear
     * rides the pass only when the first draw lands on {@code target}; otherwise it is issued on its own first.
     */
    public static void flushClearing(RenderTarget target, Vector4fc color, double depth, GlintBatch a,
                                     @Nullable GlintBatch b) {
        flushClearing(target, color, depth, List.of(), a, b);
    }

    private static void flushClearing(RenderTarget target, Vector4fc color, double depth, Iterable<RenderType> first,
                                      GlintBatch a, @Nullable GlintBatch b) {
        if (a.consumers.isEmpty() && (b == null || b.consumers.isEmpty())) Run.clear(target, color, depth);
        else run(first, a, b, target, color, depth);
    }

    // Draws a, then b, as one run, a's first types leading. A target given is cleared by the run.
    private static void run(Iterable<RenderType> first, GlintBatch a, @Nullable GlintBatch b,
                            @Nullable RenderTarget target, @Nullable Vector4fc color, double depth) {
        boolean drawA = !a.consumers.isEmpty(), drawB = b != null && !b.consumers.isEmpty();
        long started = GlintProfiler.begin();
        int query = GlintGpuTimer.begin();
        try {
            if (drawA) a.stage(first);
            if (drawB) b.stage(List.of());
            if (target != null) Run.flushClearing(target, color, depth);
            else Run.flush();
        } finally {
            Run.discard();
            if (drawA) a.endFlush();
            if (drawB) b.endFlush();
            GlintGpuTimer.end(query, GlintProfiler.Stat.GPU_GLINT_DRAW);
            GlintProfiler.end(GlintProfiler.Stat.GLINT_BATCH, started);
        }
    }

    private void stage(Iterable<RenderType> first) {
        for (DrawConsumer consumer : consumers.values()) consumer.finish();
        staged.upload();
        for (RenderType rt : first) queue(consumers.remove(rt));
        for (DrawConsumer consumer : consumers.values()) queue(consumer);
        prepare();
    }

    private void endFlush() {
        staged.endDraw();
        recycle();
    }

    private void queue(@Nullable DrawConsumer consumer) {
        if (consumer == null) return;
        StagedVertexBuffer.ExecuteInfo info = staged.getExecuteInfo(consumer.draw);
        if (info == null) {
            release(consumer);
            return;
        }
        order.add(consumer);
        infos.add(info);
    }

    /**
     * Hands the queued draws to the {@link Run}, each as {@code RenderType.prepare()} would make it, with every
     * transform written in one mapping of the uniform buffer. {@code prepare()} maps it per type, and a glint
     * type has a texture matrix of its own, so that was a map and unmap per draw: 23% of the overlay drain with
     * a pack on (JFR jfr-20261208-061620, world_glint, 288 draws).
     */
    private void prepare() {
        int count = order.size();
        if (count == 0) return;
        if (transforms.length != count) transforms = new DynamicUniforms.Transform[count];
        // Draws with no layering share one copy of the model view; nothing writes to it after this.
        Matrix4f plainModelView = null;
        for (int i = 0; i < count; i++) {
            RenderSetup setup = order.get(i).type.state;
            Matrix4f modelView;
            Consumer<Matrix4f> layering = setup.layeringTransform.getModifier();
            if (layering != null) {
                modelView = RenderSystem.getModelViewMatrixCopy();
                layering.accept(modelView);
            } else {
                if (plainModelView == null) plainModelView = RenderSystem.getModelViewMatrixCopy();
                modelView = plainModelView;
            }
            transforms[i] = new DynamicUniforms.Transform(modelView, WHITE, NO_OFFSET, setup.textureTransform.createMatrix());
        }
        GpuBufferSlice[] slices = RenderSystem.getDynamicUniforms().writeTransforms(transforms);
        Minecraft mc = Minecraft.getInstance();
        ScissorState scissor = new ScissorState(RenderSystem.getScissorStateForRenderTypeDraws());
        for (int i = 0; i < count; i++) {
            RenderSetup setup = order.get(i).type.state;
            Run.add(new PreparedRenderType(setup.pipeline, setup.outputTarget, slices[i], scissor,
                    setup.prepareTextures(mc.getTextureManager(), RenderSystem.getSamplerCache(),
                            mc.gameRenderer.overlayTexture().getTextureView(), mc.gameRenderer.lightmap())), infos.get(i));
        }
    }

    // A mesh still being built or never uploaded is dropped with the buffer.
    private void release(DrawConsumer consumer) {
        Buffer buffer = consumer.buffer;
        if (buffer == null) return;
        consumer.abandon();
        buffer.bytes.discard();
        spare.add(buffer);
    }

    private void recycle() {
        for (DrawConsumer consumer : consumers.values()) release(consumer);
        for (DrawConsumer consumer : order) release(consumer);
        consumers.clear();
        order.clear();
        infos.clear();
        Arrays.fill(transforms, null);
    }

    /**
     * Consecutive draws issued inside one render pass per target.
     *
     * <p>{@code PreparedRenderType.drawFromBuffer} opens a render pass per draw, which binds the target's
     * framebuffer, and closing it binds framebuffer 0 again. A scene of distinct glints is a type per layer per
     * object, so 24 armored zombies and 24 drops were some 240 passes a frame: half the render thread, 39% of it
     * in glBindFramebuffer alone (JFR 004124, world_glint), with a GlRenderPass and its maps allocated for each.
     * Vanilla pays the same per type but has few types.
     *
     * <p>Draws are issued in the order they were added, so a run changes nothing but the pass count. Used by
     * {@link #flush} for a batch's draws and by {@code RenderTypeFeatureRendererMixin} for runs of our glint
     * draws inside a vanilla feature group. Render thread only.
     */
    public static final class Run {
        private Run() {}

        private static final List<PreparedRenderType> TYPES = new ArrayList<>();
        private static final List<StagedVertexBuffer.ExecuteInfo> INFOS = new ArrayList<>();
        // Set while flushClearing draws: the run's first pass opens with these clear values.
        @Nullable private static Vector4fc clearColor;
        private static double clearDepth;

        public static void add(PreparedRenderType type, StagedVertexBuffer.ExecuteInfo info) {
            TYPES.add(type);
            INFOS.add(info);
        }

        public static boolean isEmpty() {
            return TYPES.isEmpty();
        }

        public static void discard() {
            TYPES.clear();
            INFOS.clear();
        }

        static void clear(RenderTarget target, Vector4fc color, double depth) {
            RenderSystem.getDevice().createCommandEncoder().clearColorAndDepthTextures(
                    target.getColorTexture(), color, target.getDepthTexture(), depth);
        }

        // flush(), with the target cleared first: by the run's first pass when that opens on the target, which
        // costs no framebuffer bind of its own, and alone otherwise.
        static void flushClearing(RenderTarget target, Vector4fc color, double depth) {
            boolean onOpen = !TYPES.isEmpty() && color(TYPES.get(0)) == target.getColorTextureView()
                    && depth(TYPES.get(0)) == target.getDepthTextureView();
            if (!onOpen) {
                clear(target, color, depth);
                flush();
                return;
            }
            clearColor = color;
            clearDepth = depth;
            try {
                flush();
            } finally {
                clearColor = null;
            }
        }

        public static void flush() {
            int count = TYPES.size();
            if (count == 0) return;
            try {
                CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
                int i = 0;
                // A second pass appears only when the target changes between two draws of the run.
                while (i < count) {
                    PreparedRenderType first = TYPES.get(i);
                    GpuTextureView color = color(first), depth = depth(first);
                    boolean clear = i == 0 && clearColor != null;
                    try (RenderPass pass = encoder.createRenderPass(() -> "customglint glint run", color,
                            clear ? Optional.of(clearColor) : Optional.empty(), depth,
                            clear ? OptionalDouble.of(clearDepth) : OptionalDouble.empty())) {
                        RenderPipeline pipeline = null;
                        GpuBufferSlice transforms = null;
                        List<PreparedRenderType.Texture> textures = null;
                        GpuBuffer vertices = null, indices = null;
                        IndexType indexType = null;
                        boolean scissored = false;
                        for (; i < count; i++) {
                            PreparedRenderType type = TYPES.get(i);
                            if (type != first && (color(type) != color || depth(type) != depth)) break;
                            StagedVertexBuffer.ExecuteInfo info = INFOS.get(i);
                            if (type.pipeline() != pipeline) {
                                pass.setPipeline(type.pipeline());
                                if (pipeline == null) RenderSystem.bindDefaultUniforms(pass);
                                pipeline = type.pipeline();
                            }
                            ScissorState scissor = type.scissorState();
                            if (scissor.enabled()) {
                                pass.enableScissor(scissor.x(), scissor.y(), scissor.width(), scissor.height());
                                scissored = true;
                            } else if (scissored) {
                                pass.disableScissor();
                                scissored = false;
                            }
                            // Only what the draw before left differently: each set or bind allocates in the pass.
                            if (!type.dynamicTransforms().equals(transforms)) {
                                transforms = type.dynamicTransforms();
                                pass.setUniform("DynamicTransforms", transforms);
                            }
                            if (info.vertexBuffer() != vertices) {
                                vertices = info.vertexBuffer();
                                pass.setVertexBuffer(0, vertices.slice());
                            }
                            if (!type.textures().equals(textures)) {
                                textures = type.textures();
                                for (int t = 0; t < textures.size(); t++) {
                                    PreparedRenderType.Texture texture = textures.get(t);
                                    pass.bindTexture(texture.name(), texture.textureView(), texture.sampler());
                                }
                            }
                            if (info.indexBuffer() != indices || info.indexType() != indexType) {
                                indices = info.indexBuffer();
                                indexType = info.indexType();
                                pass.setIndexBuffer(indices, indexType);
                            }
                            pass.drawIndexed(info.indexCount(), 1, info.firstIndex(), info.baseVertex(), 0);
                        }
                    }
                }
            } finally {
                discard();
            }
        }

        // As drawFromBuffer resolves them, overrides included: an isolated target is drawn into through them.
        private static GpuTextureView color(PreparedRenderType type) {
            return RenderSystem.outputColorTextureOverride != null
                    ? RenderSystem.outputColorTextureOverride
                    : type.outputTarget().getRenderTarget().getColorTextureView();
        }

        @Nullable
        private static GpuTextureView depth(PreparedRenderType type) {
            RenderTarget target = type.outputTarget().getRenderTarget();
            if (!target.useDepth) return null;
            return RenderSystem.outputDepthTextureOverride != null
                    ? RenderSystem.outputDepthTextureOverride : target.getDepthTextureView();
        }
    }

    // For what was staged and never flushed: a frame that threw before its drain.
    public void discard() {
        if (consumers.isEmpty()) return;
        staged.endDraw();
        recycle();
    }

    // Once per frame: the GPU buffers this batch used go back once their frame has finished.
    public void endFrame() {
        discard();
        staged.endFrame();
        trimSpare();
    }

    // Spare buffers no frame of the last window (CustomGlintRenderer.POOL_TRIM_FRAMES) needed are freed.
    private void trimSpare() {
        windowPeak = Math.max(windowPeak, framePeak);
        framePeak = 0;
        if (++windowFrames < CustomGlintRenderer.POOL_TRIM_FRAMES) return;
        while (spare.size() > windowPeak) spare.poll().bytes.close();
        windowPeak = 0;
        windowFrames = 0;
    }

    @Override
    public void close() {
        recycle();
        for (Buffer buffer : spare) buffer.bytes.close();
        spare.clear();
        staged.close();
    }

    /**
     * A consumer's buffer and a kept view of its memory for the direct writes.
     *
     * <p>The view is a {@code ByteBuffer} because {@code MemoryUtil.memPutFloat} and its kin wrap the address in a
     * {@code MemorySegment} per call on LWJGL 3.4 unless the JIT inlines far enough (see {@link PushedVertices}).
     * It is remade only when a reserve lands outside it: the first one, and after the buffer grew and moved.
     */
    private static final class Buffer {
        final ByteBufferBuilder bytes = new ByteBufferBuilder(TYPE_BUFFER_BYTES);
        @Nullable ByteBuffer view;
        long base, end;

        // Room for size more bytes. Returns where they start in the view.
        int reserve(int size) {
            long address = bytes.reserve(size);
            if (address < base || address + size > end) {
                int length = Math.max(size, VIEW_BYTES);
                view = MemoryUtil.memByteBuffer(address, length);
                base = address;
                end = address + length;
            }
            return (int) (address - base);
        }
    }

    // Whether a vertex of the format begins with a whole ENTITY vertex: ENTITY itself, or a wider format a shader
    // mod pushes, whose first bytes are copied and the rest left behind. Render thread only.
    @Nullable private static VertexFormat checkedFormat;
    private static boolean checkedStartsAsEntity;

    private static boolean startsAsEntity(VertexFormat source) {
        if (source != checkedFormat) {
            boolean starts = source.getVertexSize() >= ENTITY_BYTES;
            for (VertexFormatElement element : ENTITY.getElements()) {
                starts = starts && offsetIn(source, element.name()) == element.offset();
            }
            checkedFormat = source;
            checkedStartsAsEntity = starts;
        }
        return checkedStartsAsEntity;
    }

    // Where the format keeps an ENTITY element, laid out as ENTITY lays it out. -1 when it has none such.
    private static int offsetIn(VertexFormat source, String name) {
        VertexFormatElement theirs = source.getElement(name), ours = ENTITY.getElement(name);
        return theirs != null && ours != null && theirs.format().equals(ours.format()) ? theirs.offset() : -1;
    }

    // A color as the four bytes R, G, B, A in memory, for putInt.
    private static int colorBytes(int argb) {
        int abgr = ARGB.toABGR(argb);
        return LITTLE_ENDIAN ? abgr : Integer.reverseBytes(abgr);
    }

    // Overlay or light coords as two shorts in memory, u first.
    private static void putPacked(ByteBuffer view, int at, int packed) {
        if (LITTLE_ENDIAN) {
            view.putInt(at, packed);
        } else {
            view.putShort(at, (short) (packed & 0xFFFF));
            view.putShort(at + 2, (short) (packed >> 16 & 0xFFFF));
        }
    }

    private static int getPacked(ByteBuffer view, int at) {
        return LITTLE_ENDIAN ? view.getInt(at) : (view.getShort(at) & 0xFFFF) | (view.getShort(at + 2) & 0xFFFF) << 16;
    }

    private static byte normalByte(float c) {
        return (byte) ((int) (Mth.clamp(c, -1.0f, 1.0f) * 127.0f) & 0xFF);
    }

    // One ENTITY vertex at a place in a view. The color is its four bytes as colorBytes gives them.
    private static void write(ByteBuffer view, int at, float x, float y, float z, int colorBytes, float u, float v,
                              int overlay, int light, float nx, float ny, float nz) {
        view.putFloat(at, x);
        view.putFloat(at + 4, y);
        view.putFloat(at + 8, z);
        view.putInt(at + COLOR, colorBytes);
        view.putFloat(at + UV0, u);
        view.putFloat(at + UV0 + 4, v);
        putPacked(view, at + UV1, overlay);
        putPacked(view, at + UV2, light);
        view.put(at + NORMAL, normalByte(nx));
        view.put(at + NORMAL + 1, normalByte(ny));
        view.put(at + NORMAL + 2, normalByte(nz));
    }

    /**
     * One object's silhouette into a mask draw: every vertex takes the object's color and widens its box.
     *
     * <p>These were three consumers, a box tracker over a color override over the draw's own, so a vertex crossed
     * three interface calls and its cost turned on what the JIT inlined in that session: the drain of 24 glowing
     * backpacks read 0.38 to 0.68 ms across sessions and two write paths (suites 105817 to 230253). Here a vertex
     * is one call and a baked quad is one reserve.
     *
     * <p>{@code MaskConsumerSodiumMixin} makes it a Sodium bulk writer through {@link #take}. Sodium draws a
     * ModelPart through its cuboid writer only when the consumer it is handed is one, and it asks every wrapper
     * down the chain, so without it a glowing body teed into the mask went down vanilla's per-vertex Cube.compile,
     * base and mask both, and Sodium logged the class as unsupported.
     */
    private static final class MaskConsumer implements VertexConsumer {
        // Render thread only, and a quad written here goes nowhere else.
        private static final Vector3f QUAD_POS = new Vector3f(), QUAD_NORMAL = new Vector3f();

        private final DrawConsumer draw;
        private final int colorBytes;
        private final float[] box;

        MaskConsumer(DrawConsumer draw, int colorBytes, float[] box) {
            this.draw = draw;
            this.colorBytes = colorBytes;
            this.box = box;
        }

        private void track(float x, float y, float z) {
            GlintProfiler.count(GlintProfiler.Stat.GLOW_VERTICES);
            float[] b = box;
            if (x < b[0]) b[0] = x;
            if (y < b[1]) b[1] = y;
            if (z < b[2]) b[2] = z;
            if (x > b[3]) b[3] = x;
            if (y > b[4]) b[4] = y;
            if (z > b[5]) b[5] = z;
        }

        @Override public void addVertex(float x, float y, float z, int color, float u, float v, int overlay, int light,
                                        float nx, float ny, float nz) {
            track(x, y, z);
            int at = draw.begin(1);
            write(draw.view(), at, x, y, z, colorBytes, u, v, overlay, light, nx, ny, nz);
        }

        // VertexConsumer.putBakedQuad with its vectors kept: the default allocates five per quad.
        @Override public void putBakedQuad(PoseStack.Pose pose, BakedQuad quad, QuadInstance instance) {
            Matrix4f matrix = pose.pose();
            Vector3f pos = QUAD_POS, normal = QUAD_NORMAL;
            pose.transformNormal(quad.direction().getUnitVec3f(), normal);
            int emission = quad.materialInfo().lightEmission();
            int overlay = instance.overlayCoords();
            int at = draw.begin(4);
            ByteBuffer view = draw.view();
            for (int vertex = 0; vertex < 4; vertex++, at += ENTITY_BYTES) {
                matrix.transformPosition(quad.position(vertex), pos);
                long uv = quad.packedUV(vertex);
                applyBakedNormals(normal, quad.bakedNormals(), vertex, pose.normal());
                track(pos.x, pos.y, pos.z);
                write(view, at, pos.x, pos.y, pos.z, colorBytes, UVPair.unpackU(uv), UVPair.unpackV(uv), overlay,
                        instance.getLightCoordsWithEmission(vertex, emission), normal.x, normal.y, normal.z);
            }
        }

        @Override public VertexConsumer addVertex(float x, float y, float z) {
            track(x, y, z);
            draw.start(x, y, z, colorBytes);
            return this;
        }
        // The default allocates the transformed position.
        @Override public VertexConsumer addVertex(Matrix4fc m, float x, float y, float z) {
            return addVertex(m.m00() * x + m.m10() * y + m.m20() * z + m.m30(),
                    m.m01() * x + m.m11() * y + m.m21() * z + m.m31(),
                    m.m02() * x + m.m12() * y + m.m22() * z + m.m32());
        }
        // The color is the object's, whatever the model asks for.
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { return this; }
        @Override public VertexConsumer setColor(int color) { return this; }
        @Override public VertexConsumer setUv(float u, float v) { draw.setUv(u, v); return this; }
        @Override public VertexConsumer setUv1(int u, int v) { draw.setUv1(u, v); return this; }
        @Override public VertexConsumer setUv2(int u, int v) { draw.setUv2(u, v); return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { draw.setNormal(x, y, z); return this; }
        @Override public VertexConsumer setLineWidth(float width) { return this; }

        // Vertices Sodium pushes in bulk. They are read and never changed, so a tee can push them on as they are.
        private void take(@Nullable MemoryStack stack, long ptr, int count, VertexFormat source) {
            if (count <= 0) return;
            int position = startsAsEntity(source) ? 0 : offsetIn(source, "Position");
            if (position < 0) return;
            int stride = source.getVertexSize();
            ByteBuffer from = PushedVertices.over(stack, ptr, (long) count * stride);
            int in = PushedVertices.at(ptr) + position;
            for (int v = 0; v < count; v++, in += stride) {
                track(from.getFloat(in), from.getFloat(in + 4), from.getFloat(in + 8));
            }
            draw.copy(stack, ptr, count, source, true, colorBytes);
        }
    }

    /**
     * One draw's vertices, written into the draw's own buffer. The batch's {@link #flush} hands the mesh to the
     * staged draw and takes the buffer back; written to after that, it throws.
     *
     * <p>A type of {@code ENTITY} quads is written directly, vertex by vertex as {@code BufferBuilder}'s own
     * {@code ENTITY} path lays one out. Any other type goes through a {@code BufferBuilder}. Sodium and Iris both mix
     * into {@code BufferBuilder}'s vertex path, and with both installed the 18720 mask vertices of 24 glowing
     * backpacks took 0.47 ms through it against 0.26 through the staged buffer's builder on the same machine
     * (suites 121040 and 044807, glow.drainWorld less its flush), half of it in Iris's handler in
     * {@code endLastVertex} and in {@code ByteBufferBuilder.reserve} (JFR jfr-20261208-121045). A direct write
     * also makes no builder per type per flush.
     */
    private static final class DrawConsumer implements VertexConsumer {
        final RenderType type;
        final StagedVertexBuffer.Draw draw;
        private final VertexFormat format;
        private final PrimitiveTopology topology;
        private final boolean direct;
        @Nullable Buffer buffer;
        @Nullable private BufferBuilder builder;
        // Direct writes: the vertices so far, and where the last one starts in the buffer's view.
        private int vertices, vertex = -1;

        DrawConsumer(RenderType type, StagedVertexBuffer.Draw draw, VertexFormat format, Buffer buffer) {
            this.type = type;
            this.draw = draw;
            this.format = format;
            this.buffer = buffer;
            this.topology = type.primitiveTopology();
            this.direct = topology == PrimitiveTopology.QUADS && format.equals(ENTITY);
        }

        private Buffer buffer() {
            Buffer b = buffer;
            if (b == null) throw new IllegalStateException("glint batch consumer written after its flush");
            return b;
        }

        private BufferBuilder builder() {
            BufferBuilder b = builder;
            if (b != null) return b;
            ByteBufferBuilder bytes = buffer().bytes;
            // Every draw of a batch runs a shader of ours, so its builder stays plain under a pack.
            boolean wasLevel = IrisCompat.beginPlainBuilders();
            try {
                return builder = new BufferBuilder(bytes, topology, format);
            } finally {
                IrisCompat.endPlainBuilders(wasLevel);
            }
        }

        // Room for count more vertices of a direct type. Returns where they start in view().
        private int begin(int count) {
            int at = buffer().reserve(count * ENTITY_BYTES);
            vertex = at + (count - 1) * ENTITY_BYTES;
            vertices += count;
            return at;
        }

        // The buffer's view, as the last begin left it.
        private ByteBuffer view() {
            return buffer().view;
        }

        // The last vertex started, for the element setters.
        private int vertex() {
            if (vertex < 0) throw new IllegalStateException("glint batch consumer given an element with no vertex started");
            return vertex;
        }

        @Override public VertexConsumer addVertex(float x, float y, float z) {
            if (!direct) {
                builder().addVertex(x, y, z);
                return this;
            }
            // What the setters leave unset is white, unlit and zero, never the bytes of an earlier frame.
            start(x, y, z, -1);
            return this;
        }
        // A vertex of a direct type with its position and color, the rest zero for the setters to fill.
        private void start(float x, float y, float z, int colorBytes) {
            int at = begin(1);
            ByteBuffer view = view();
            view.putFloat(at, x);
            view.putFloat(at + 4, y);
            view.putFloat(at + 8, z);
            view.putInt(at + COLOR, colorBytes);
            view.putFloat(at + UV0, 0.0f);
            view.putFloat(at + UV0 + 4, 0.0f);
            view.putInt(at + UV1, 0);
            view.putInt(at + UV2, 0);
            view.putInt(at + NORMAL, 0);
        }
        // The builder writes a whole vertex in one go; the default would come back through this consumer element
        // by element.
        @Override public void addVertex(float x, float y, float z, int color, float u, float v, int overlay, int light,
                                        float nx, float ny, float nz) {
            if (!direct) {
                builder().addVertex(x, y, z, color, u, v, overlay, light, nx, ny, nz);
                return;
            }
            int at = begin(1);
            write(view(), at, x, y, z, colorBytes(color), u, v, overlay, light, nx, ny, nz);
        }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) {
            if (!direct) {
                builder().setColor(r, g, b, a);
                return this;
            }
            ByteBuffer view = view();
            int at = vertex() + COLOR;
            view.put(at, (byte) r);
            view.put(at + 1, (byte) g);
            view.put(at + 2, (byte) b);
            view.put(at + 3, (byte) a);
            return this;
        }
        @Override public VertexConsumer setColor(int color) {
            if (direct) view().putInt(vertex() + COLOR, colorBytes(color));
            else builder().setColor(color);
            return this;
        }
        @Override public VertexConsumer setUv(float u, float v) {
            if (!direct) {
                builder().setUv(u, v);
                return this;
            }
            ByteBuffer view = view();
            int at = vertex() + UV0;
            view.putFloat(at, u);
            view.putFloat(at + 4, v);
            return this;
        }
        @Override public VertexConsumer setUv1(int u, int v) {
            if (direct) putShorts(UV1, u, v);
            else builder().setUv1(u, v);
            return this;
        }
        @Override public VertexConsumer setUv2(int u, int v) {
            if (direct) putShorts(UV2, u, v);
            else builder().setUv2(u, v);
            return this;
        }
        private void putShorts(int element, int u, int v) {
            ByteBuffer view = view();
            int at = vertex() + element;
            view.putShort(at, (short) u);
            view.putShort(at + 2, (short) v);
        }
        @Override public VertexConsumer setNormal(float x, float y, float z) {
            if (!direct) {
                builder().setNormal(x, y, z);
                return this;
            }
            ByteBuffer view = view();
            int at = vertex() + NORMAL;
            view.put(at, normalByte(x));
            view.put(at + 1, normalByte(y));
            view.put(at + 2, normalByte(z));
            return this;
        }
        // ENTITY has no line width.
        @Override public VertexConsumer setLineWidth(float width) {
            if (!direct) builder().setLineWidth(width);
            return this;
        }

        // For DrawConsumerSodiumMixin's push. False when this consumer writes through a builder, which Sodium then
        // writes into itself.
        private boolean take(@Nullable MemoryStack stack, long ptr, int count, VertexFormat source) {
            if (!direct) return false;
            copy(stack, ptr, count, source, false, 0);
            return true;
        }

        // A push into a direct type, each vertex given colorBytes in place of its own color when recolor. A format
        // that begins with an ENTITY vertex is copied, its ENTITY part only: under a pack Iris's wide vertices carry
        // more than a shader of ours reads. Anything else is read element by element. The source is only read: a
        // tee pushes the same vertices to its other end.
        private void copy(@Nullable MemoryStack stack, long ptr, int count, VertexFormat source, boolean recolor,
                          int colorBytes) {
            if (count <= 0) return;
            int stride = source.getVertexSize();
            ByteBuffer from = PushedVertices.over(stack, ptr, (long) count * stride);
            int in = PushedVertices.at(ptr);
            if (startsAsEntity(source)) {
                int at = begin(count);
                ByteBuffer view = view();
                // A buffer's bulk put: MemoryUtil.memCopy wraps both ends in a MemorySegment per call on LWJGL 3.4.
                if (stride == ENTITY_BYTES) {
                    view.put(at, from, in, count * ENTITY_BYTES);
                } else {
                    for (int v = 0; v < count; v++) {
                        view.put(at + v * ENTITY_BYTES, from, in + v * stride, ENTITY_BYTES);
                    }
                }
                if (recolor) {
                    for (int v = 0; v < count; v++) view.putInt(at + v * ENTITY_BYTES + COLOR, colorBytes);
                }
                return;
            }
            int position = offsetIn(source, "Position");
            if (position < 0) return;
            int color = offsetIn(source, "Color"), uv0 = offsetIn(source, "UV0"), uv1 = offsetIn(source, "UV1"),
                    uv2 = offsetIn(source, "UV2"), normal = offsetIn(source, "Normal");
            int at = begin(count);
            ByteBuffer view = view();
            for (int v = 0; v < count; v++, in += stride, at += ENTITY_BYTES) {
                // A color read as an int is already its bytes in memory order.
                write(view, at,
                        from.getFloat(in + position), from.getFloat(in + position + 4), from.getFloat(in + position + 8),
                        recolor ? colorBytes : color < 0 ? -1 : from.getInt(in + color),
                        uv0 < 0 ? 0.0f : from.getFloat(in + uv0), uv0 < 0 ? 0.0f : from.getFloat(in + uv0 + 4),
                        uv1 < 0 ? OverlayTexture.NO_OVERLAY : getPacked(from, in + uv1),
                        uv2 < 0 ? FULL_BRIGHT : getPacked(from, in + uv2),
                        normal < 0 ? 0.0f : from.get(in + normal) / 127.0f,
                        normal < 0 ? 1.0f : from.get(in + normal + 1) / 127.0f,
                        normal < 0 ? 0.0f : from.get(in + normal + 2) / 127.0f);
            }
        }

        void finish() {
            if (direct) {
                int count = vertices;
                vertices = 0;
                vertex = -1;
                Buffer b = buffer;
                if (count == 0 || b == null) return;
                ByteBufferBuilder.Result data = b.bytes.build();
                if (data != null) {
                    draw.append(new MeshData(data, new MeshData.DrawState(format, count, topology.indexCount(count),
                            topology, IndexType.least(count))));
                }
                return;
            }
            BufferBuilder b = builder;
            if (b == null) return;
            builder = null;
            MeshData mesh = b.build();
            if (mesh != null) draw.append(mesh);
        }

        void abandon() {
            BufferBuilder b = builder;
            Buffer taken = buffer;
            int written = vertices;
            builder = null;
            buffer = null;
            vertices = 0;
            vertex = -1;
            if (b != null) {
                MeshData mesh = b.build();
                if (mesh != null) mesh.close();
            } else if (taken != null && written > 0) {
                ByteBufferBuilder.Result data = taken.bytes.build();
                if (data != null) data.close();
            }
        }
    }
}
