package net.tunamods.customglint.common.client;

import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.ScissorState;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.api.vertex.VertexFormatElement;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.DynamicGpuData;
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
import org.lwjgl.system.libc.LibCString;

import javax.annotation.Nullable;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Consumer;

/**
 * Our own deferred vertex batch for the passes that draw outside vanilla's feature dispatch: the glow mask,
 * the post-shader glint/chromatic overlays and the translucent-shell glint, and for the in-phase glints of each
 * feature group ({@link GlintFeatureRenderer}). 26.2 removed the immediate
 * {@code MultiBufferSource.BufferSource} these used to accumulate into; this is the same idea on top of the
 * {@link StagedVertexBuffer} vanilla's feature renderers now use. One {@code Draw} per {@link RenderType},
 * which {@link #flush} uploads once and draws in one render pass ({@link Run}) on the target the caller names:
 * an isolated mask or overlay target, or the main target. A feature group's batch draws into the pass vanilla
 * hands the group ({@link #drawPhase}).
 *
 * <p>A staged buffer builds one draw at a time on its one staging buffer: a vertex for another draw finishes
 * the mesh being built and makes a new builder. The drains write an object's layers in turn, each a draw, so
 * every type gets a builder on a buffer of its own here, as 26.1.2's fixed buffers per type were, and its
 * mesh is handed to the staged draw whole at flush. Written through the staged builder, 24 glinting backpacks
 * cost 3.5 MB and 2.4 ms a frame in the overlay drain under a pack (suite 045741).
 *
 * <p>A type of {@code ENTITY} quads, which the masks and the glint overlays are, is written with no
 * {@code BufferBuilder} ({@link DrawConsumer}), and an unsorted one into a buffer the whole batch shares
 * ({@code joined}).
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
    private static final int[] NO_RUNS = new int[0];
    // Far more than a type holds. A view only gives addresses a bound, so it may run past what is reserved.
    private static final int VIEW_BYTES = 1 << 24;

    private final StagedVertexBuffer staged;
    // By identity, and made holds them in the order they were first asked for: a linked map was an entry per
    // type per flush.
    private final Map<RenderType, DrawConsumer> consumers = new IdentityHashMap<>();
    private final List<DrawConsumer> made = new ArrayList<>();
    // Consumers of flushes past. One flushed this frame waits in retired until the frame ends, so a writer that
    // outlives its flush still throws for the rest of the frame; from the next frame it serves another type.
    private final ArrayDeque<DrawConsumer> retired = new ArrayDeque<>(), idle = new ArrayDeque<>();
    /**
     * Every unsorted ENTITY quad type of the flush in progress, as one staged draw that each type draws its
     * stretches of by base vertex. A staged draw per type was a {@code Draw} with its list, a {@code MeshData} with
     * its state and two buffer views, per type per flush: most of what a frame of distinct glints allocated here
     * (suite 234227, glint.batchDraw 167 KB for 288 draws against 41 on 26.1.2).
     *
     * <p>A type writes its first stretch straight into this buffer, for as long as no other type writes. What it
     * writes after another cut in goes to a buffer of its own ({@code DrawConsumer.late}) and is copied onto the
     * end at the flush as its second stretch, so a type is two draws at most.
     *
     * <p>TRIED (jar 2026-12-13 00:06): every type in a buffer of its own, all copied in at the flush. A second
     * copy of every vertex, glint.batchDraw 1.42 ms against 1.32 on world_trims_both (suite 001716).
     * TRIED (jar 2026-12-13 00:28): every type straight into this buffer, a new stretch each time the writer
     * changed. An item's glint layers are written quad by quad, so that was a draw per quad per layer: +9 ms on
     * world_glint and +17 ms on the dropped backpacks (suite 003453).
     */
    private final Buffer joined = new Buffer();
    private int joinedVertices;
    // The consumer that wrote last into joined, and a view of all of joined for the glow id remap.
    @Nullable private DrawConsumer writer;
    @Nullable private ByteBuffer window;
    @Nullable private StagedVertexBuffer.Draw joinedDraw;
    @Nullable private StagedVertexBuffer.ExecuteInfo joinedInfo;
    private final ArrayDeque<Buffer> spare = new ArrayDeque<>();
    // The most buffers in use at once this frame and since the last trim, and the frames counted toward the next.
    private int framePeak, windowPeak, windowFrames;
    // The draws of the flush in progress, in draw order.
    private final List<DrawConsumer> order = new ArrayList<>();
    private DynamicGpuData.Transform[] transforms = new DynamicGpuData.Transform[0];
    // A model view, a texture matrix and the transform over the two per draw slot, kept from flush to flush.
    private final List<Matrix4f> modelViews = new ArrayList<>();
    private final List<Matrix4f> textureMatrices = new ArrayList<>();
    private final List<DynamicGpuData.Transform> slotTransforms = new ArrayList<>();

    // Where this batch's draws are staged: its own buffer, or for a feature group's batch the frame's.
    private StagedVertexBuffer target;
    // Whether build() has run for the flush in progress.
    private boolean built;

    public GlintBatch(String label) {
        this(label, INITIAL_CAPACITY);
    }

    private GlintBatch(String label, int capacity) {
        this.staged = new StagedVertexBuffer(() -> label, capacity);
        this.target = staged;
    }

    // A feature group's glints (GlintFeatureRenderer). A group is built at one point of the frame and drawn at
    // another, and RenderType.prepare() reads the model view and the scissor as the group is built, so a group's
    // batch holds both from the moment it is taken.
    //
    // Its draws are staged in the frame's own vertex buffer (into), which vanilla uploads once after every group
    // is built: buildPhase() hands them over as the group finishes and writes the transforms, and drawPhase()
    // only draws, into the pass the group is given. With a staged buffer of its own each group's batch mapped,
    // filled and copied a GPU buffer per flush: a third of the flush on a frame of glinted mobs with Sodium, and
    // 48 of them a frame for twelve figures in a screen (26.2, JFR jfr-20261213-083544, world_glint and
    // entity_armor_glint_glow; suite 083446 against 110935).
    private final Matrix4f heldModelView = new Matrix4f();
    @Nullable private ScissorState heldScissor;
    // The scissor of the flush in progress.
    @Nullable private ScissorState scissor;
    // Every batch made for a group, and the ones no group holds now.
    private static final List<GlintBatch> PHASE_BATCHES = new ArrayList<>();
    private static final ArrayDeque<GlintBatch> PHASE_IDLE = new ArrayDeque<>();

    public static GlintBatch obtainPhase(StagedVertexBuffer into) {
        GlintBatch batch = PHASE_IDLE.pollLast();
        if (batch == null) {
            // Its own staged buffer goes unused.
            batch = new GlintBatch("customglint in phase " + PHASE_BATCHES.size(), 1024);
            PHASE_BATCHES.add(batch);
        }
        batch.target = into;
        batch.heldModelView.set(RenderSystem.getModelViewStack());
        batch.heldScissor = new ScissorState(RenderSystem.getScissorStateForRenderTypeDraws());
        return batch;
    }

    // Whatever it still holds is dropped: a group that was built and never drawn.
    public static void releasePhase(GlintBatch batch) {
        batch.discard();
        batch.target = batch.staged;
        batch.heldScissor = null;
        PHASE_IDLE.add(batch);
    }

    // Once per frame, with the other batches (CustomGlintRenderer.endFrameBatches).
    public static void endFramePhase() {
        for (int i = 0; i < PHASE_BATCHES.size(); i++) PHASE_BATCHES.get(i).endFrame();
    }

    /**
     * A group's batch as its group finishes building: every type's vertices go to the frame's staged buffer ahead
     * of its upload, and the transforms and textures are made ready. Both are writes, and the group is drawn
     * inside a render pass vanilla holds open, where a write throws.
     */
    public void buildPhase() {
        if (consumers.isEmpty()) return;
        long started = GlintProfiler.begin();
        build();
        if (joinedDraw != null) target.requestIndexCount(joinedDraw);
        for (int i = 0; i < made.size(); i++) {
            DrawConsumer consumer = made.get(i);
            if (consumer.draw != null ? consumer.draw.isEmpty() : consumer.count == 0) continue;
            if (consumer.draw != null) target.requestIndexCount(consumer.draw);
            consumer.queued = true;
            order.add(consumer);
        }
        prepare();
        GlintProfiler.end(GlintProfiler.Stat.GLINT_BATCH, started);
    }

    // The group's draws, into the pass the group is given. After buildPhase and the frame's upload.
    public void drawPhase(RenderPass pass) {
        if (order.isEmpty()) return;
        long started = GlintProfiler.begin();
        int query = GlintGpuTimer.begin();
        try {
            joinedInfo = joinedDraw != null ? target.getExecuteInfo(joinedDraw) : null;
            for (int i = 0; i < order.size(); i++) {
                DrawConsumer consumer = order.get(i);
                consumer.info = consumer.draw != null ? target.getExecuteInfo(consumer.draw) : joinedInfo;
            }
            addSteps();
            Run.drawInto(pass);
        } finally {
            Run.discard();
            GlintGpuTimer.end(query, GlintProfiler.Stat.GPU_GLINT_DRAW);
            GlintProfiler.end(GlintProfiler.Stat.GLINT_BATCH, started);
        }
    }

    // Appends to rt's draw in this batch. Safe to hold alongside others.
    public VertexConsumer getBuffer(RenderType rt) {
        return draw(rt);
    }

    // One object's silhouette in rt's draw: each vertex is given argb and widens box, which is
    // {minX, minY, minZ, maxX, maxY, maxZ}. The type must be of ENTITY quads, as the mask types are.
    // object is the object's number in its drain, for remapMaskIds.
    public VertexConsumer mask(RenderType rt, int argb, float[] box, int object) {
        DrawConsumer draw = draw(rt);
        if (!draw.direct) throw new IllegalArgumentException("mask type is not of ENTITY quads: " + rt);
        draw.startRun(object);
        return new MaskConsumer(draw, colorBytes(argb), box);
    }

    // rt's draw with every vertex given argb, alpha as it is. A type of ENTITY quads takes a baked quad in one
    // reserve and one call; written a vertex at a time through a color override over the draw's own consumer, the
    // item quads of 24 drops were 0.49 ms a frame against 0.34 (suite 104316, item.glint, world_glint), every
    // buffer put a call of its own in the recording (jfr-20261213-104321).
    public VertexConsumer colored(RenderType rt, int argb) {
        DrawConsumer draw = draw(rt);
        if (draw.direct) return new MaskConsumer(draw, colorBytes(argb), null);
        return new CustomGlintRenderer.FullColorOverrideConsumer(draw, argb >> 16 & 0xFF, argb >> 8 & 0xFF, argb & 0xFF,
                argb >>> 24);
    }

    // ids[object] is the mask id that object's vertices take in place of the one they were written with, 0 to
    // keep it. Null ends the remap. Set around a group's mask flush (EntityGlintRender.assignMaskIds).
    @Nullable private static int[] maskIdRemap;

    public static void remapMaskIds(@Nullable int[] ids) {
        maskIdRemap = ids;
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
        // An unsorted type of ENTITY quads has no staged draw of its own, see joined.
        boolean joins = !rt.sortOnUpload() && rt.primitiveTopology() == PrimitiveTopology.QUADS && format.equals(ENTITY);
        StagedVertexBuffer.Draw draw = joins ? null : target.appendDraw(format, rt.primitiveTopology(),
                rt.sortOnUpload() ? RenderSystem.getProjectionType().vertexSorting() : null);
        consumer = idle.poll();
        if (consumer == null) consumer = new DrawConsumer();
        Buffer buffer = joins ? joined : spare.poll();
        consumer.assign(rt, draw, format, buffer != null ? buffer : new Buffer(), joins ? this : null);
        consumers.put(rt, consumer);
        made.add(consumer);
        framePeak = Math.max(framePeak, consumers.size());
        return consumer;
    }

    public boolean isEmpty() {
        return consumers.isEmpty();
    }

    // Draws into color (and depth, when given). The first types draw before the rest, each in the order it was
    // first asked for. The batch is empty after, whether or not the draw threw.
    public void flush(GpuTextureView color, @Nullable GpuTextureView depth, Iterable<RenderType> first) {
        if (!consumers.isEmpty()) run(first, this, null, color, depth, null, 0.0);
    }

    public void flush(GpuTextureView color, @Nullable GpuTextureView depth) {
        flush(color, depth, List.of());
    }

    public void flushClearing(RenderTarget target, Vector4fc color, double depth, Iterable<RenderType> first) {
        flushClearing(target, color, depth, first, this, null);
    }

    /**
     * Clears {@code target}, then draws {@code a} and {@code b} into it, in that order, in one render pass.
     *
     * <p>A clear and a flush on their own each bind the target's framebuffer. A glowing figure in a screen cleared
     * its mask, drew its armor silhouettes and drew its body silhouette as three binds, twelve figures a frame:
     * the clear alone was a third of the figure drain (26.2, JFR jfr-20261208-075507, entity_armor_glint_glow). The
     * clear is the load of the pass the draws open on the target.
     */
    public static void flushClearing(RenderTarget target, Vector4fc color, double depth, GlintBatch a,
                                     @Nullable GlintBatch b) {
        flushClearing(target, color, depth, List.of(), a, b);
    }

    private static void flushClearing(RenderTarget target, Vector4fc color, double depth, Iterable<RenderType> first,
                                      GlintBatch a, @Nullable GlintBatch b) {
        run(first, a, b, target.getColorTextureView(), target.getDepthTextureView(), color, depth);
    }

    // Draws a, then b, as one run into color and depth, a's first types leading. A clear color given clears both
    // as the pass opens, also when neither batch has anything to draw.
    private static void run(Iterable<RenderType> first, GlintBatch a, @Nullable GlintBatch b, GpuTextureView color,
                            @Nullable GpuTextureView depth, @Nullable Vector4fc clearColor, double clearDepth) {
        boolean drawA = !a.consumers.isEmpty(), drawB = b != null && !b.consumers.isEmpty();
        long started = GlintProfiler.begin();
        int query = GlintGpuTimer.begin();
        try {
            if (drawA) a.stage(first);
            if (drawB) b.stage(List.of());
            Run.flush(color, depth, clearColor, clearDepth);
        } finally {
            Run.discard();
            if (drawA) a.endFlush();
            if (drawB) b.endFlush();
            GlintGpuTimer.end(query, GlintProfiler.Stat.GPU_GLINT_DRAW);
            GlintProfiler.end(GlintProfiler.Stat.GLINT_BATCH, started);
        }
    }

    private void stage(Iterable<RenderType> first) {
        build();
        staged.upload();
        joinedInfo = joinedDraw != null ? staged.getExecuteInfo(joinedDraw) : null;
        for (RenderType rt : first) queue(consumers.get(rt));
        for (int i = 0; i < made.size(); i++) queue(made.get(i));
        prepare();
        addSteps();
    }

    // Finishes every type and hands its vertices to the staged buffer, ahead of that buffer's upload. Once per
    // flush.
    private void build() {
        if (built) return;
        built = true;
        closeHead();
        for (int i = 0; i < made.size(); i++) made.get(i).finish(this);
        if (maskIdRemap != null && joinedVertices > 0) {
            ByteBuffer all = joinedWindow();
            for (int i = 0; i < made.size(); i++) made.get(i).remapStretches(all);
        }
        if (joinedVertices > 0) {
            ByteBufferBuilder.Result all = joined.bytes.build();
            if (all != null) {
                int count = joinedVertices;
                joinedDraw = target.appendDraw(ENTITY, PrimitiveTopology.QUADS, null);
                joinedDraw.append(new MeshData(all, new MeshData.DrawState(ENTITY, count,
                        PrimitiveTopology.QUADS.indexCount(count), PrimitiveTopology.QUADS, IndexType.least(count))));
            }
        }
    }

    // Ends the stretch of the type writing into joined: every vertex it has written so far is in it.
    private void closeHead() {
        DrawConsumer w = writer;
        if (w == null) return;
        w.segCount[0] = w.vertices;
        joinedVertices += w.vertices;
        writer = null;
    }

    // What a joined type wrote into its own buffer after another type cut in, onto the end of joined.
    private void appendLate(DrawConsumer consumer, Buffer own, int count) {
        int bytes = count * ENTITY_BYTES;
        int at = joined.reserve(bytes);
        LibCString.nmemcpy(joined.base + at, own.tail - bytes, bytes);
        consumer.segStart[1] = joinedVertices;
        consumer.segCount[1] = count;
        consumer.segs = 2;
        joinedVertices += count;
    }

    // All of joined, vertex 0 at byte 0. For after every type has finished: an append can move the buffer.
    private ByteBuffer joinedWindow() {
        ByteBuffer w = window;
        if (w == null) {
            int bytes = joinedVertices * ENTITY_BYTES;
            window = w = MemoryUtil.memByteBuffer(joined.tail - bytes, bytes);
        }
        return w;
    }

    private void endFlush() {
        if (target == staged) staged.endDraw();
        recycle();
    }

    private void queue(@Nullable DrawConsumer consumer) {
        if (consumer == null || consumer.queued) return;
        consumer.queued = true;
        StagedVertexBuffer.ExecuteInfo info;
        if (consumer.draw != null) {
            info = target.getExecuteInfo(consumer.draw);
        } else {
            // A joined type draws its stretch of the joined draw, see addSteps.
            info = consumer.count == 0 ? null : joinedInfo;
        }
        consumer.info = info;
        if (info == null) {
            release(consumer);
            return;
        }
        // Grown here, before the pass opens: vanilla sizes the shared sequential index buffer once a frame, ahead
        // of our late drains, and a buffer write inside a render pass throws.
        if (info.customIndexBuffer() == null) {
            RenderSystem.getSequentialBuffer(info.topology()).getBuffer(info.indexCount());
        }
        order.add(consumer);
    }

    /**
     * Makes the queued draws ready as {@code RenderType.prepare()} would, with every transform written in one
     * mapping of the uniform buffer. {@code prepare()} maps it per type, and a glint type has a texture matrix of
     * its own, so that was a map and unmap per draw: 23% of the overlay drain with a pack on (26.2, JFR
     * jfr-20261208-061620, world_glint, 288 draws).
     *
     * <p>All of it runs before the pass opens: the transform upload and a texture loaded on first use are both
     * writes, and a write inside a render pass throws.
     */
    private void prepare() {
        int count = order.size();
        if (count == 0) return;
        if (transforms.length != count) transforms = new DynamicGpuData.Transform[count];
        while (slotTransforms.size() < count) {
            Matrix4f modelView = new Matrix4f(), texture = new Matrix4f();
            modelViews.add(modelView);
            textureMatrices.add(texture);
            slotTransforms.add(new DynamicGpuData.Transform(modelView, WHITE, NO_OFFSET, texture));
        }
        Matrix4f current = heldScissor != null ? heldModelView : RenderSystem.getModelViewStack();
        GlintPipelines.sharedAnimationMatrix = true;
        try {
            for (int i = 0; i < count; i++) {
                RenderSetup setup = order.get(i).type.state;
                Matrix4f modelView = modelViews.get(i).set(current);
                Consumer<Matrix4f> layering = setup.layeringTransform.getModifier();
                if (layering != null) layering.accept(modelView);
                Matrix4f texture = textureMatrices.get(i).set(setup.textureTransform.createMatrix());
                // The uniform storage keeps the last transform written, to skip a later write that equals it. A
                // slot's matrices change under it with the next flush, so the last draw's are copies that never do.
                transforms[i] = i < count - 1 ? slotTransforms.get(i)
                        : new DynamicGpuData.Transform(new Matrix4f(modelView), WHITE, NO_OFFSET, new Matrix4f(texture));
            }
        } finally {
            GlintPipelines.sharedAnimationMatrix = false;
        }
        GpuBufferSlice[] slices = RenderSystem.getDynamicUniforms().writeTransforms(transforms);
        scissor = heldScissor != null ? heldScissor : new ScissorState(RenderSystem.getScissorStateForRenderTypeDraws());
        for (int i = 0; i < count; i++) {
            DrawConsumer consumer = order.get(i);
            consumer.transform = slices[i];
            consumer.textures = textures(consumer.type.state);
        }
    }

    // Hands the prepared draws to the Run, once the staged buffer has given each its place.
    private void addSteps() {
        for (int i = 0; i < order.size(); i++) {
            DrawConsumer consumer = order.get(i);
            RenderPipeline pipeline = consumer.type.state.pipeline;
            StagedVertexBuffer.ExecuteInfo info = consumer.info;
            if (info == null) continue;
            if (consumer.draw != null) {
                Run.add(pipeline, consumer.transform, scissor, consumer.textures, info.vertexBuffer(),
                        info.indexBuffer(), info.indexType(), info.baseVertex(), info.firstIndex(), info.indexCount());
                continue;
            }
            for (int seg = 0; seg < consumer.segs; seg++) {
                Run.add(pipeline, consumer.transform, scissor, consumer.textures, info.vertexBuffer(),
                        info.indexBuffer(), info.indexType(), info.baseVertex() + consumer.segStart[seg],
                        info.firstIndex(), PrimitiveTopology.QUADS.indexCount(consumer.segCount[seg]));
            }
        }
    }

    /**
     * A setup's textures as {@code RenderSetup.prepareTextures} resolves them, kept from draw to draw and frame to
     * frame for as long as every binding still resolves to the view and sampler in the kept list.
     * {@code prepareTextures} builds a list and a record per texture on every call, and a glint type is a setup
     * of its own, so that was a list per draw per frame.
     * The check asks the texture manager for each binding as {@code prepareTextures} does, so a reloaded texture,
     * a resized target or a repointed depth view makes the list anew.
     */
    private static final class Resolved {
        final RenderSetup.TextureBinding[] bindings;
        List<PreparedRenderType.Texture> list = List.of();
        boolean made;

        Resolved(RenderSetup setup) {
            bindings = setup.textures.values().toArray(new RenderSetup.TextureBinding[0]);
        }
    }

    private static final Map<RenderSetup, Resolved> RESOLVED = new IdentityHashMap<>();
    // A setup dies with its RenderType when a type cache drops it; past this many the map starts over.
    private static final int RESOLVED_LIMIT = 2048;

    public static void dropResolvedTextures() {
        RESOLVED.clear();
    }

    private static List<PreparedRenderType.Texture> textures(RenderSetup setup) {
        Minecraft mc = Minecraft.getInstance();
        var manager = mc.getTextureManager();
        var samplers = RenderSystem.getSamplerCache();
        GpuTextureView overlay = mc.gameRenderer.overlayTexture().getTextureView();
        GpuTextureView lightmap = mc.gameRenderer.lightmap();
        Resolved kept = RESOLVED.get(setup);
        if (kept == null) {
            if (RESOLVED.size() >= RESOLVED_LIMIT) RESOLVED.clear();
            RESOLVED.put(setup, kept = new Resolved(setup));
        }
        boolean current = kept.made;
        if (current) {
            List<PreparedRenderType.Texture> list = kept.list;
            int at = 0;
            if (setup.useOverlay) {
                PreparedRenderType.Texture t = list.get(at++);
                current = t.textureView() == overlay && t.sampler() == samplers.getClampToEdge(FilterMode.LINEAR);
            }
            if (current && setup.useLightmap) {
                PreparedRenderType.Texture t = list.get(at++);
                current = t.textureView() == lightmap && t.sampler() == samplers.getClampToEdge(FilterMode.LINEAR);
            }
            RenderSetup.TextureBinding[] bindings = kept.bindings;
            for (int i = 0; current && i < bindings.length; i++) {
                var texture = manager.getTexture(bindings[i].location());
                var override = bindings[i].sampler().get();
                PreparedRenderType.Texture t = list.get(at++);
                current = t.textureView() == texture.getTextureView()
                        && t.sampler() == (override != null ? override : texture.getSampler());
            }
        }
        if (!current) {
            kept.list = setup.prepareTextures(manager, samplers, overlay, lightmap);
            kept.made = true;
        }
        return kept.list;
    }

    // A mesh still being built or never uploaded is dropped with the buffer.
    private void release(DrawConsumer consumer) {
        Buffer buffer = consumer.buffer;
        if (buffer == null) return;
        if (consumer.owner != null) {
            Buffer late = consumer.late;
            if (late != null) {
                late.bytes.writeOffset = 0L;
                spare.add(late);
            }
            consumer.leaveJoined();
            return;
        }
        consumer.abandon();
        buffer.bytes.discard();
        spare.add(buffer);
    }

    private void recycle() {
        for (int i = 0; i < made.size(); i++) {
            release(made.get(i));
            retired.add(made.get(i));
        }
        consumers.clear();
        made.clear();
        order.clear();
        joined.bytes.discard();
        // Bytes written and never built, a batch dropped before its flush, must not ride into the next one.
        joined.bytes.writeOffset = 0L;
        joinedVertices = 0;
        writer = null;
        window = null;
        joinedDraw = null;
        joinedInfo = null;
        built = false;
        scissor = null;
        Arrays.fill(transforms, null);
    }

    /**
     * Consecutive glint draws in one render pass, each given only the state the draw before left differently.
     *
     * <p>{@code PreparedRenderType.drawFromBuffer} sets the pipeline, the default uniforms, the transform, the
     * vertex buffer, every texture and the index buffer on each draw, and each set or bind allocates in the pass.
     * A scene of distinct glints is a type per layer per object, some 240 draws a frame for 24 armored zombies
     * and 24 drops, most of them on the same pipeline, buffers and model texture.
     *
     * <p>Draws are issued in the order they were added, so a run changes nothing but the state calls. Used by
     * {@link #flush} for a batch's draws, in a pass of its own, and by {@link #drawPhase} for a feature group's
     * glints, in the pass vanilla hands the group. Render thread only.
     */
    private static final class Run {
        private Run() {}

        // One draw of the run. Kept and refilled from run to run: a prepared type and an execute info per draw
        // were two records per glint type per flush.
        private static final class Step {
            RenderPipeline pipeline;
            GpuBufferSlice transforms;
            ScissorState scissor;
            List<PreparedRenderType.Texture> textures;
            GpuBuffer vertices, indices;
            IndexType indexType;
            int baseVertex, firstIndex, indexCount;
        }

        private static final List<Step> STEPS = new ArrayList<>();
        private static int steps;

        static void add(RenderPipeline pipeline, GpuBufferSlice transforms, ScissorState scissor,
                        List<PreparedRenderType.Texture> textures, GpuBuffer vertices, GpuBuffer indices,
                        IndexType indexType, int baseVertex, int firstIndex, int indexCount) {
            if (steps == STEPS.size()) STEPS.add(new Step());
            Step step = STEPS.get(steps++);
            step.pipeline = pipeline;
            step.transforms = transforms;
            step.scissor = scissor;
            step.textures = textures;
            step.vertices = vertices;
            step.indices = indices;
            step.indexType = indexType;
            step.baseVertex = baseVertex;
            step.firstIndex = firstIndex;
            step.indexCount = indexCount;
        }

        static void discard() {
            for (int i = 0; i < steps; i++) {
                Step step = STEPS.get(i);
                step.pipeline = null;
                step.transforms = null;
                step.scissor = null;
                step.textures = null;
                step.vertices = null;
                step.indices = null;
                step.indexType = null;
            }
            steps = 0;
            Arrays.fill(boundViews, null);
            Arrays.fill(boundSamplers, null);
            boundCount = 0;
        }

        // The draws added, in one pass on color and depth. A clear color given clears both as the pass opens.
        static void flush(GpuTextureView color, @Nullable GpuTextureView depth, @Nullable Vector4fc clearColor,
                          double clearDepth) {
            if (steps == 0 && clearColor == null) return;
            try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                    () -> "customglint glint run", color,
                    clearColor != null ? Optional.of(clearColor) : Optional.empty(), depth,
                    clearColor != null && depth != null ? OptionalDouble.of(clearDepth) : OptionalDouble.empty())) {
                drawInto(pass);
            } finally {
                discard();
            }
        }

        // The draws added, into a pass the caller holds open. Nothing the pass was given before is assumed, and
        // every type has to be prepared before the pass opened.
        static void drawInto(RenderPass pass) {
            RenderPipeline pipeline = null;
            GpuBufferSlice transforms = null;
            List<PreparedRenderType.Texture> textures = null;
            GpuBuffer vertices = null, indices = null;
            IndexType indexType = null;
            boolean scissored = false;
            boundCount = 0;
            for (int i = 0; i < steps; i++) {
                Step step = STEPS.get(i);
                // Only what the draw before left differently: each set or bind allocates in the pass.
                if (step.pipeline != pipeline) {
                    pass.setPipeline(RenderSystem.getCompiledPipeline(step.pipeline));
                    if (pipeline == null) RenderSystem.bindDefaultUniforms(pass);
                    pipeline = step.pipeline;
                }
                ScissorState scissor = step.scissor;
                if (scissor.enabled()) {
                    pass.enableScissor(scissor.x(), scissor.y(), scissor.width(), scissor.height());
                    scissored = true;
                } else if (scissored) {
                    pass.disableScissor();
                    scissored = false;
                }
                if (!step.transforms.equals(transforms)) {
                    transforms = step.transforms;
                    pass.setUniform("DynamicTransforms", transforms);
                }
                if (step.vertices != vertices) {
                    vertices = step.vertices;
                    pass.setVertexBuffer(0, vertices.slice());
                }
                if (step.textures != textures) {
                    textures = step.textures;
                    for (int t = 0; t < textures.size(); t++) {
                        PreparedRenderType.Texture texture = textures.get(t);
                        if (bound(texture)) continue;
                        pass.setUniform(texture.name(), texture.textureView(), texture.sampler());
                    }
                }
                if (step.indices != indices || step.indexType != indexType) {
                    indices = step.indices;
                    indexType = step.indexType;
                    pass.setIndexBuffer(indices, indexType);
                }
                pass.drawIndexed(step.indexCount, 1, step.firstIndex, step.baseVertex, 0);
            }
        }

        // What the open pass has bound under each sampler name. Glint types differ in one texture of three or four,
        // and a bind allocates a holder in the pass, so only a name whose view or sampler changed is bound again.
        private static String[] boundNames = new String[8];
        private static GpuTextureView[] boundViews = new GpuTextureView[8];
        private static GpuSampler[] boundSamplers = new GpuSampler[8];
        private static int boundCount;

        // Whether the pass already has this texture under its name. Notes it as bound either way.
        private static boolean bound(PreparedRenderType.Texture texture) {
            String name = texture.name();
            for (int i = 0; i < boundCount; i++) {
                if (!boundNames[i].equals(name)) continue;
                boolean same = boundViews[i] == texture.textureView() && boundSamplers[i] == texture.sampler();
                boundViews[i] = texture.textureView();
                boundSamplers[i] = texture.sampler();
                return same;
            }
            if (boundCount == boundNames.length) {
                boundNames = Arrays.copyOf(boundNames, boundCount * 2);
                boundViews = Arrays.copyOf(boundViews, boundCount * 2);
                boundSamplers = Arrays.copyOf(boundSamplers, boundCount * 2);
            }
            boundNames[boundCount] = name;
            boundViews[boundCount] = texture.textureView();
            boundSamplers[boundCount++] = texture.sampler();
            return false;
        }
    }

    // For what was staged and never flushed: a frame that threw before its drain.
    public void discard() {
        if (consumers.isEmpty()) return;
        if (target == staged) staged.endDraw();
        recycle();
    }

    // Once per frame: the GPU buffers this batch used go back once their frame has finished.
    public void endFrame() {
        discard();
        staged.endFrame();
        idle.addAll(retired);
        retired.clear();
        trimSpare();
    }

    // Spare buffers no frame of the last window (CustomGlintRenderer.POOL_TRIM_FRAMES) needed are freed.
    private void trimSpare() {
        windowPeak = Math.max(windowPeak, framePeak);
        framePeak = 0;
        if (++windowFrames < CustomGlintRenderer.POOL_TRIM_FRAMES) return;
        while (spare.size() > windowPeak) spare.poll().bytes.close();
        while (idle.size() > windowPeak) idle.poll();
        windowPeak = 0;
        windowFrames = 0;
    }

    @Override
    public void close() {
        recycle();
        for (Buffer buffer : spare) buffer.bytes.close();
        spare.clear();
        joined.bytes.close();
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
        // Where the last reserve ends. Reserves since the last build are end to end, so a build's bytes start
        // its length before this, wherever the buffer has grown to.
        long tail;

        // Room for size more bytes. Returns where they start in the view.
        int reserve(int size) {
            long address = bytes.reserve(size);
            tail = address + size;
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
     * One object's vertices into a draw of ENTITY quads, each given the object's color: a silhouette into a mask
     * draw, which also widens its box, or with no box the quads of a glint ({@link #colored}).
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
        @Nullable private final float[] box;

        MaskConsumer(DrawConsumer draw, int colorBytes, @Nullable float[] box) {
            this.draw = draw;
            this.colorBytes = colorBytes;
            this.box = box;
        }

        private void track(float x, float y, float z) {
            float[] b = box;
            if (b == null) return;
            GlintProfiler.count(GlintProfiler.Stat.GLOW_VERTICES);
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
        @Override public VertexConsumer setUv3(float u, float v) { return this; }

        // Vertices Sodium pushes in bulk. They are read and never changed, so a tee can push them on as they are.
        private void take(@Nullable MemoryStack stack, long ptr, int count, VertexFormat source) {
            if (count <= 0) return;
            int position = startsAsEntity(source) ? 0 : offsetIn(source, "Position");
            if (position < 0) return;
            int stride = source.getVertexSize();
            ByteBuffer from = PushedVertices.over(stack, ptr, (long) count * stride);
            int in = PushedVertices.at(ptr) + position;
            if (box != null) {
                for (int v = 0; v < count; v++, in += stride) {
                    track(from.getFloat(in), from.getFloat(in + 4), from.getFloat(in + 8));
                }
            }
            draw.copy(stack, ptr, count, source, true, colorBytes);
        }
    }

    /**
     * One type's vertices for one flush: in the batch's joined buffer for an unsorted type of {@code ENTITY} quads,
     * else in a buffer of its own, which the flush hands to the type's staged draw as a mesh. Written to after
     * its flush, it throws.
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
        RenderType type;
        // Null for a joined type, which draws its stretches of the batch's joined draw.
        @Nullable StagedVertexBuffer.Draw draw;
        // The batch, for a joined type. Its vertices lie in the batch's joined buffer in one or two stretches:
        // segStart is where each begins there, in vertices, and segCount how many it holds. count is their sum
        // at the flush. late is the buffer of its own it writes to once another type has cut in.
        @Nullable GlintBatch owner;
        @Nullable Buffer late;
        final int[] segStart = new int[2], segCount = new int[2];
        int segs;
        int count;
        boolean queued;
        // What the staged buffer gave for this draw at the flush, or for the joined draw.
        @Nullable StagedVertexBuffer.ExecuteInfo info;
        // The draw's transform and textures as GlintBatch.prepare made them ready.
        @Nullable GpuBufferSlice transform;
        List<PreparedRenderType.Texture> textures = List.of();
        private VertexFormat format;
        private PrimitiveTopology topology;
        private boolean direct;
        @Nullable Buffer buffer;
        @Nullable private BufferBuilder builder;
        // Direct writes: the vertices so far, and where the last one starts in the buffer's view.
        private int vertices, vertex = -1;
        // Mask draws: the vertex count as each object's writer was made and that object's number, in order, so
        // a drain that moves an object to another id can rewrite the vertices it wrote.
        private int[] runStarts = NO_RUNS, runObjects = NO_RUNS;
        private int runs;

        // For one type until its flush.
        void assign(RenderType type, @Nullable StagedVertexBuffer.Draw draw, VertexFormat format, Buffer buffer,
                    @Nullable GlintBatch owner) {
            this.owner = owner;
            this.late = null;
            this.segs = 0;
            this.type = type;
            this.draw = draw;
            this.format = format;
            this.buffer = buffer;
            this.topology = type.primitiveTopology();
            this.direct = topology == PrimitiveTopology.QUADS && format.equals(ENTITY);
            this.builder = null;
            this.count = 0;
            this.queued = false;
            this.info = null;
            this.transform = null;
            this.textures = List.of();
            this.vertices = 0;
            this.vertex = -1;
            this.runs = 0;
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
            Buffer b = buffer();
            GlintBatch batch = owner;
            // Nothing is counted per vertex: a stretch is measured when it ends (GlintBatch.closeHead). Counting
            // here was a quarter more time in this method on a frame of glinted mobs (JFR jfr-20261213-011546).
            if (batch != null && batch.writer != this && late == null) b = cutIn(batch);
            int at = b.reserve(count * ENTITY_BYTES);
            vertex = at + (count - 1) * ENTITY_BYTES;
            vertices += count;
            return at;
        }

        // This type's turn in the joined buffer: its first stretch starts, or, cut in on since that one, it moves
        // to a buffer of its own for the rest of the flush. Returns the buffer to write to.
        private Buffer cutIn(GlintBatch batch) {
            if (segs == 0) {
                batch.closeHead();
                batch.writer = this;
                segStart[0] = batch.joinedVertices;
                segs = 1;
                return batch.joined;
            }
            Buffer own = batch.spare.poll();
            late = buffer = own != null ? own : new Buffer();
            return late;
        }

        // Out of the joined buffer, which is the batch's to empty.
        void leaveJoined() {
            buffer = null;
            owner = null;
            late = null;
            vertices = 0;
            vertex = -1;
            runs = 0;
            segs = 0;
        }

        // The ids of moved objects, over this type's stretches of all, where vertex 0 is at byte 0. The category
        // bits of a vertex stay, its id changes.
        private void remapStretches(ByteBuffer all) {
            int[] ids = maskIdRemap;
            if (ids == null || runs == 0) return;
            int total = count;
            for (int i = 0; i < runs; i++) {
                int object = runObjects[i];
                int id = object < ids.length ? ids[object] : 0;
                if (id == 0) continue;
                int from = runStarts[i], to = i + 1 < runs ? runStarts[i + 1] : total;
                // rel: where stretch seg begins among this type's own vertices.
                for (int seg = 0, rel = 0; seg < segs && rel < to; rel += segCount[seg], seg++) {
                    int a = Math.max(from, rel), b = Math.min(to, rel + segCount[seg]);
                    if (a >= b) continue;
                    // A vertex color is the bytes R, G, B, A in memory order.
                    int at = (segStart[seg] + a - rel) * ENTITY_BYTES + COLOR + 3;
                    int end = (segStart[seg] + b - rel) * ENTITY_BYTES + COLOR + 3;
                    for (; at < end; at += ENTITY_BYTES) all.put(at, (byte) (all.get(at) & 0x60 | id));
                }
            }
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
        // ENTITY has no third UV either.
        @Override public VertexConsumer setUv3(float u, float v) {
            if (!direct) builder().setUv3(u, v);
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

        private void startRun(int object) {
            if (runs == runStarts.length) {
                int size = Math.max(16, runs * 2);
                runStarts = Arrays.copyOf(runStarts, size);
                runObjects = Arrays.copyOf(runObjects, size);
            }
            runStarts[runs] = vertices;
            runObjects[runs++] = object;
        }

        void finish(GlintBatch batch) {
            if (direct) {
                int count = vertices;
                vertices = 0;
                vertex = -1;
                Buffer b = buffer;
                if (count == 0 || b == null) return;
                // A joined type's vertices are already in the batch's buffer, which the batch builds once.
                if (owner != null) {
                    this.count = count;
                    Buffer own = late;
                    if (own != null) {
                        int after = count - segCount[0];
                        if (after > 0) batch.appendLate(this, own, after);
                        own.bytes.writeOffset = 0L;
                    }
                    return;
                }
                ByteBufferBuilder.Result data = b.bytes.build();
                if (data != null) {
                    if (runs > 0 && maskIdRemap != null) {
                        // Its own mesh is its one stretch.
                        segStart[0] = 0;
                        segCount[0] = count;
                        segs = 1;
                        this.count = count;
                        remapStretches(data.byteBuffer().slice());
                    }
                    draw.append(new MeshData(data, new MeshData.DrawState(format, count, topology.indexCount(count),
                            topology, IndexType.least(count))));
                }
                runs = 0;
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
            runs = 0;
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
