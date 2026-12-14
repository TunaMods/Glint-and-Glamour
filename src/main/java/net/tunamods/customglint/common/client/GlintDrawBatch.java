package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.GraphicsWorkarounds;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.ScissorState;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.DynamicUniforms;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.GlintProfiler.Stat;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.libc.LibCString;

import javax.annotation.Nullable;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalInt;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Draws every glint RenderType a buffer source ends in one batch through a single render pass.
 *
 * <p>{@code RenderType.draw} opens a render pass per type, which binds the target's framebuffer, and closing
 * it binds framebuffer 0 again. A scene of distinct glints is a type per layer per object, so 24 armored
 * zombies and 24 drops were 240 passes a frame, and the two binds were 70% of the render thread's native time
 * (JFR native samples, world_glint: glBindFramebuffer 48%, the pass close 22%, the draw itself 20%). Vanilla
 * pays the same per type but has few types.
 *
 * <p>While {@code BufferSource.endBatch()} runs, {@link #capture} takes each glint mesh in place of its draw:
 * it records the type's transform as {@code draw} would write it, copies the vertices behind the batch's others
 * and records the pipeline and textures. {@link #end} then uploads the vertices once and issues every draw
 * inside one pass per target. The glints draw after everything else that batch ended, which their depth test
 * needs anyway (EQUAL against the surface they sit on, no depth write, so their own order does not matter).
 *
 * <p>A mesh outside a {@link #begin} and {@link #end} pair, or one that is not {@code ENTITY} quads, draws the vanilla
 * way. Inside one of our drains a mesh that only starts as {@code ENTITY} is taken too ({@link #startsAsEntity}).
 * Render thread only.
 */
public final class GlintDrawBatch {
    private GlintDrawBatch() {}

    private static final class Draw {
        RenderPipeline pipeline;
        Resolved textures;
        // What RenderType.draw would put in the type's transform uniform. flush() writes every draw's in one
        // mapping of the uniform buffer: a write per draw mapped it per draw, and with vanilla's copies of both
        // matrices that was a quarter of what a frame of glints allocated (JFR, world_glint).
        final Matrix4f modelView = new Matrix4f(), texture = new Matrix4f();
        final DynamicUniforms.Transform transform = new DynamicUniforms.Transform(modelView, WHITE, NO_OFFSET, texture);
        GpuTextureView color;
        @Nullable GpuTextureView depth;
        int baseVertex, indexCount;
        // The scissor RenderType draws were under when this one was taken (the GUI item atlas sets one per slot).
        boolean scissor;
        int scissorX, scissorY, scissorWidth, scissorHeight;
    }

    private static final int VERTEX_SIZE = DefaultVertexFormat.ENTITY.getVertexSize();
    private static final int INITIAL_VERTEX_BYTES = 256 * 1024;

    // Reused from frame to frame; the first count are this batch's.
    private static final List<Draw> DRAWS = new ArrayList<>();
    private static int count;
    // How many BufferSource.endBatch() calls are on the stack.
    private static int open;
    private static ByteBuffer vertices = MemoryUtil.memAlloc(INITIAL_VERTEX_BYTES);
    private static int vertexBytes;
    @Nullable private static GpuBuffer gpuVertices;
    private static final Vector4f WHITE = new Vector4f(1.0f, 1.0f, 1.0f, 1.0f);
    private static final Vector3f NO_OFFSET = new Vector3f();

    public static void begin() {
        open++;
    }

    // At frame start. An endBatch() that threw never reached its end(), and with the count left up every later
    // batch only gathers: no glint draws again and the vertex buffer grows without bound.
    public static void beginFrame() {
        if (open == 0 && draining == 0 && count == 0) return;
        open = 0;
        draining = 0;
        dropDraws();
    }

    private static void dropDraws() {
        for (int i = 0; i < count; i++) {
            Draw draw = DRAWS.get(i);
            draw.textures = null;
            draw.color = draw.depth = null;
        }
        count = 0;
        vertexBytes = 0;
        batchSerial++;
    }

    // end(), with the target cleared first: by the pass the batch opens on it, or alone when the batch has nothing
    // for it. Only for a span whose draws are all taken (the glow mask types are): one drawn the vanilla way
    // during the span has already landed, and the clear would wipe it.
    public static void endClearing(RenderTarget target) {
        if (open == 0 || --open > 0) return;
        clearOnOpen = target;
        try {
            flush();
            if (clearOnOpen != null) {
                RenderSystem.getDevice().createCommandEncoder().clearColorAndDepthTextures(
                        target.getColorTexture(), 0, target.getDepthTexture(), 1.0);
            }
        } finally {
            clearOnOpen = null;
        }
    }

    public static void end() {
        if (open == 0 || --open > 0) return;
        flush();
    }

    // True when the mesh was taken, and closed, for the batch.
    public static boolean capture(RenderType type, MeshData mesh) {
        if (open == 0 || !CustomGlintRenderer.isOwnedRenderType(type) || !batchable(mesh)) return false;
        take(type, mesh, MemoryUtil.memAddress(mesh.vertexBuffer()));
        return true;
    }

    private static boolean batchable(MeshData mesh) {
        MeshData.DrawState state = mesh.drawState();
        return mesh.indexBuffer() == null && state.mode() == VertexFormat.Mode.QUADS
                && (state.format() == DefaultVertexFormat.ENTITY || draining > 0 && startsAsEntity(state.format()));
    }

    // Iris widens an ENTITY builder made while a pack renders the level: the same elements at the same offsets,
    // then its own. A glowing body's silhouette is built there, in phase, and flushed in the glow drain. Refused
    // here it drew the vanilla way, 52-byte vertices through a 36-byte layout, and the mask clear that opens the
    // batch's pass then wiped it: no ring on a glowing body under a pack, and 1.6 ms of GPU for the stray
    // triangles (suite 010644, world_body_glint_glow). take() copies the ENTITY part of each vertex.
    // Only inside our drains, where no pack program reads the rest: in phase a pack's program needs it.
    @Nullable private static VertexFormat checkedFormat;
    private static boolean checkedStartsAsEntity;

    private static boolean startsAsEntity(VertexFormat format) {
        if (format != checkedFormat) {
            boolean starts = format.getVertexSize() > VERTEX_SIZE;
            for (VertexFormatElement element : DefaultVertexFormat.ENTITY.getElements()) {
                starts = starts && format.contains(element)
                        && format.getOffset(element) == DefaultVertexFormat.ENTITY.getOffset(element);
            }
            checkedFormat = format;
            checkedStartsAsEntity = starts;
        }
        return checkedStartsAsEntity;
    }

    private static void take(RenderType type, MeshData mesh, long address) {
        long started = GlintProfiler.begin();
        RenderSetup setup = type.state;

        Draw draw;
        if (count < DRAWS.size()) {
            draw = DRAWS.get(count);
        } else {
            draw = new Draw();
            DRAWS.add(draw);
        }
        // The transform as RenderType.draw writes it, with the type's layering on the model view.
        Matrix4fStack modelView = RenderSystem.getModelViewStack();
        Consumer<Matrix4fStack> layering = setup.layeringTransform.getModifier();
        if (layering != null) {
            modelView.pushMatrix();
            layering.accept(modelView);
        }
        draw.modelView.set(RenderSystem.getModelViewMatrix());
        draw.texture.set(setup.textureTransform.getMatrix());
        if (layering != null) modelView.popMatrix();

        draw.pipeline = setup.pipeline;
        draw.textures = textures(setup);
        RenderTarget target = setup.outputTarget.getRenderTarget();
        draw.color = RenderSystem.outputColorTextureOverride != null
                ? RenderSystem.outputColorTextureOverride : target.getColorTextureView();
        draw.depth = !target.useDepth ? null : RenderSystem.outputDepthTextureOverride != null
                ? RenderSystem.outputDepthTextureOverride : target.getDepthTextureView();
        draw.baseVertex = vertexBytes / VERTEX_SIZE;
        draw.indexCount = mesh.drawState().indexCount();
        ScissorState scissor = RenderSystem.getScissorStateForRenderTypeDraws();
        draw.scissor = scissor.enabled();
        if (draw.scissor) {
            draw.scissorX = scissor.x();
            draw.scissorY = scissor.y();
            draw.scissorWidth = scissor.width();
            draw.scissorHeight = scissor.height();
        }

        int vertexCount = mesh.drawState().vertexCount();
        int stride = mesh.drawState().format().getVertexSize();
        int bytes = vertexCount * VERTEX_SIZE;
        if (vertexBytes + bytes > vertices.capacity()) {
            vertices = MemoryUtil.memRealloc(vertices, Math.max(vertices.capacity() * 2, vertexBytes + bytes));
        }
        // libc memcpy: MemoryUtil.memCopy wraps both ends in a MemorySegment per call on LWJGL 3.4, a quarter of
        // what the glint code allocated in a frame of trimmed armor (JFR 012427, world_trims_both).
        long to = MemoryUtil.memAddress0(vertices) + vertexBytes;
        if (stride == VERTEX_SIZE) {
            LibCString.nmemcpy(to, address, bytes);
        } else {
            for (int v = 0; v < vertexCount; v++) {
                LibCString.nmemcpy(to + (long) v * VERTEX_SIZE, address + (long) v * stride, VERTEX_SIZE);
            }
        }
        CustomGlintRenderer.applyGlowIdRemap(type, vertices, vertexBytes, vertexCount);
        vertexBytes += bytes;
        count++;
        mesh.close();
        GlintProfiler.end(Stat.GLINT_DRAW, started);
    }

    @Nullable private static RenderTarget clearOnOpen;
    // What the open pass has bound under each sampler name.
    private static final Map<String, GpuTextureView> boundViews = new HashMap<>();
    private static final Map<String, GpuSampler> boundSamplers = new HashMap<>();
    // Counts flushes, so a setup's Resolved knows whether a draw still waiting in this batch points at it.
    private static int batchSerial;

    private static void flush() {
        if (count == 0) return;
        long started = GlintProfiler.begin();
        int query = GlintGpuTimer.begin();
        try {
            GpuBuffer vertexBuffer = upload();
            GpuBufferSlice[] transforms = RenderSystem.getDynamicUniforms().writeTransforms(transforms());
            int mostIndices = 0;
            for (int i = 0; i < count; i++) mostIndices = Math.max(mostIndices, DRAWS.get(i).indexCount);
            RenderSystem.AutoStorageIndexBuffer sequential = RenderSystem.getSequentialBuffer(VertexFormat.Mode.QUADS);
            GpuBuffer indices = sequential.getBuffer(mostIndices);
            VertexFormat.IndexType indexType = sequential.type();
            CommandEncoder encoder = RenderSystem.getDevice().createCommandEncoder();
            int i = 0;
            // One pass per target. A level's glints all share one; a second appears only when an output override
            // changed between two draws of the batch.
            while (i < count) {
                Draw first = DRAWS.get(i);
                boolean clear = clearOnOpen != null && first.color == clearOnOpen.getColorTextureView();
                if (clear) clearOnOpen = null;
                try (RenderPass pass = encoder.createRenderPass(() -> "customglint glint batch", first.color,
                        clear ? OptionalInt.of(0) : OptionalInt.empty(), first.depth,
                        clear ? OptionalDouble.of(1.0) : OptionalDouble.empty())) {
                    RenderPipeline bound = null;
                    Resolved boundTextures = null;
                    boundViews.clear();
                    boundSamplers.clear();
                    boolean scissored = false;
                    for (; i < count; i++) {
                        Draw draw = DRAWS.get(i);
                        if (draw.color != first.color || draw.depth != first.depth) break;
                        if (draw.pipeline != bound) {
                            pass.setPipeline(draw.pipeline);
                            if (bound == null) {
                                RenderSystem.bindDefaultUniforms(pass);
                                pass.setVertexBuffer(0, vertexBuffer);
                                pass.setIndexBuffer(indices, indexType);
                            }
                            bound = draw.pipeline;
                        }
                        if (draw.scissor) {
                            pass.enableScissor(draw.scissorX, draw.scissorY, draw.scissorWidth, draw.scissorHeight);
                            scissored = true;
                        } else if (scissored) {
                            pass.disableScissor();
                            scissored = false;
                        }
                        pass.setUniform("DynamicTransforms", transforms[i]);
                        // Only what the draw before left differently: binding allocates a holder per call.
                        if (draw.textures != boundTextures) {
                            Resolved r = draw.textures;
                            for (int t = 0; t < r.count; t++) {
                                boolean same = boundViews.put(r.names[t], r.views[t]) == r.views[t];
                                same &= boundSamplers.put(r.names[t], r.samplers[t]) == r.samplers[t];
                                if (!same) pass.bindTexture(r.names[t], r.views[t], r.samplers[t]);
                            }
                            boundTextures = r;
                        }
                        pass.drawIndexed(draw.baseVertex, 0, draw.indexCount, 1);
                    }
                }
            }
        } finally {
            dropDraws();
            GlintGpuTimer.end(query, Stat.GPU_GLINT_DRAW);
            GlintProfiler.end(Stat.GLINT_BATCH, started);
        }
    }

    private static DynamicUniforms.Transform[] transformBatch = new DynamicUniforms.Transform[0];

    private static DynamicUniforms.Transform[] transforms() {
        if (transformBatch.length != count) transformBatch = new DynamicUniforms.Transform[count];
        for (int i = 0; i < count - 1; i++) transformBatch[i] = DRAWS.get(i).transform;
        // The uniform storage keeps the last one written, to skip a later write that equals it. Ours change
        // under it with the next batch, so the last is a copy that never does.
        Draw last = DRAWS.get(count - 1);
        transformBatch[count - 1] = new DynamicUniforms.Transform(new Matrix4f(last.modelView), WHITE, NO_OFFSET,
                new Matrix4f(last.texture));
        return transformBatch;
    }

    // As VertexFormat.uploadToBuffer does for its immediate buffer, into one of our own: the immediate buffer
    // holds a single mesh.
    private static GpuBuffer upload() {
        ByteBuffer data = MemoryUtil.memSlice(vertices, 0, vertexBytes);
        GpuDevice device = RenderSystem.getDevice();
        int usage = GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST;
        boolean fresh = GraphicsWorkarounds.get(device).alwaysCreateFreshImmediateBuffer();
        if (gpuVertices != null && (fresh || gpuVertices.size() < vertexBytes)) {
            gpuVertices.close();
            gpuVertices = null;
        }
        if (gpuVertices == null) {
            gpuVertices = device.createBuffer(() -> "customglint glint batch vertices", usage, data);
        } else {
            device.createCommandEncoder().writeToBuffer(gpuVertices.slice(), data);
        }
        return gpuVertices;
    }

    // A setup's textures as RenderSetup.getTextures resolves them, kept for the frame in arrays: getTextures
    // builds a map, a node and a record per texture on each call, and a batch asks once per draw (9% of what a
    // frame of trimmed, glinted armor allocated, JFR, world_trims_both). Stale after the frame, or once
    // CustomGlintRenderer re-points a depth holder inside it.
    private static final class Resolved {
        final String[] names;
        final GpuTextureView[] views;
        final GpuSampler[] samplers;
        final int count;
        private final Identifier[] locations;
        private final Supplier<GpuSampler>[] overrides;
        private final boolean overlay, lightmap;
        int frame, epoch, batch = -1;

        @SuppressWarnings("unchecked")
        Resolved(RenderSetup setup) {
            overlay = setup.useOverlay;
            lightmap = setup.useLightmap;
            int fixed = (overlay ? 1 : 0) + (lightmap ? 1 : 0);
            count = fixed + setup.textures.size();
            names = new String[count];
            views = new GpuTextureView[count];
            samplers = new GpuSampler[count];
            locations = new Identifier[count];
            overrides = new Supplier[count];
            int i = 0;
            if (overlay) names[i++] = "Sampler1";
            if (lightmap) names[i++] = "Sampler2";
            for (Map.Entry<String, RenderSetup.TextureBinding> texture : setup.textures.entrySet()) {
                names[i] = texture.getKey();
                locations[i] = texture.getValue().location();
                overrides[i++] = texture.getValue().sampler();
            }
        }

        void resolve() {
            Minecraft mc = Minecraft.getInstance();
            int i = 0;
            if (overlay) {
                views[i] = mc.gameRenderer.overlayTexture().getTextureView();
                samplers[i++] = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
            }
            if (lightmap) {
                views[i] = mc.gameRenderer.lightmap();
                samplers[i++] = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
            }
            TextureManager textureManager = mc.getTextureManager();
            for (; i < count; i++) {
                AbstractTexture texture = textureManager.getTexture(locations[i]);
                GpuSampler override = overrides[i].get();
                views[i] = texture.getTextureView();
                samplers[i] = override != null ? override : texture.getSampler();
            }
        }
    }
    private static final Map<RenderSetup, Resolved> RESOLVED = new IdentityHashMap<>();
    // Setups of evicted RenderTypes stay in the map until it is dropped whole at this size.
    private static final int RESOLVED_LIMIT = 2048;

    private static Resolved textures(RenderSetup setup) {
        Resolved r = RESOLVED.get(setup);
        int frame = CustomGlintRenderer.glintFrame(), epoch = CustomGlintRenderer.textureEpoch();
        if (r != null && r.frame == frame && r.epoch == epoch) {
            r.batch = batchSerial;
            return r;
        }
        // A draw waiting in this batch still reads the stale one's arrays.
        if (r == null || r.batch == batchSerial) {
            if (r == null && RESOLVED.size() >= RESOLVED_LIMIT) RESOLVED.clear();
            r = new Resolved(setup);
            RESOLVED.put(setup, r);
        }
        r.resolve();
        r.frame = frame;
        r.epoch = epoch;
        r.batch = batchSerial;
        return r;
    }

    // Glint buffers of our own for a buffer source that keeps books per RenderType
    //
    // ImmediatelyFast's BatchableBufferSource builds a set per RenderType it is asked for each frame, takes a
    // pooled builder per getBuffer call for a type it does not batch, and walks every fixed buffer on each
    // endBatch(). With a glint type per layer per object that was a third of what a frame of glints allocated
    // (JFR, world_glint and world_trims_both: ReferenceLinkedOpenHashSet and its rehashes under getBuffer and
    // drawDirect). Such a source hands its glint types to a Sink: one builder per type per batch, drawn when
    // the source ends the type or its whole batch, which is when a fixed buffer draws on a vanilla source.
    //
    // Off while a shader pack is in use: Iris then swaps the vertex format a glint mesh is built with, and
    // BatchableBufferSourceMixin records what the source's batching does to our types under a pack. With Iris
    // installed and no pack the frame is vanilla's, and leaving the sink off there cost 0.46 ms and 157 KB a
    // frame of 48 glinted objects (suites 153116 against 151232, world_glint).
    //
    // On again inside our own drains under a pack: they run once Iris is done with the level, on plain ENTITY
    // meshes, and they are where a pack sends every glint. Left to ImmediatelyFast, the overlay drain's 48
    // glinted items were 10264 pooled builders and draws a frame, 26 ms (suite 225609, world_glint; 22% of the
    // render thread was the pool's list scan as each builder went back).
    public static boolean sinking() {
        return draining > 0 || !CustomGlintRenderer.shaderPackInUse();
    }

    private static int draining;
    public static void enterDrain() { draining++; }
    public static void exitDrain() { if (draining > 0) draining--; }

    public interface Sinking {
        // Null until the source's getBuffer hook has run once, so a hook that did not apply leaves the source on
        // fixed buffers.
        @Nullable Sink customglint$sink();
    }

    public static boolean sinks(MultiBufferSource source) {
        return sinking() && source instanceof Sinking sinking && sinking.customglint$sink() != null;
    }

    private static final class Pending {
        final ByteBufferBuilder bytes;
        RenderType type;
        BufferBuilder builder;
        Pending(ByteBufferBuilder bytes) { this.bytes = bytes; }
    }

    private static final int SINK_BUILDER_BYTES = 4096;
    // Builders between batches, shared by every sink. Grows to the most glint types one batch held and is
    // freed on a resource reload.
    private static final List<Pending> FREE = new ArrayList<>();

    public static final class Sink {
        private final Map<RenderType, Pending> building = new IdentityHashMap<>();
        private final List<Pending> order = new ArrayList<>();

        public VertexConsumer buffer(RenderType type) {
            Pending pending = building.get(type);
            if (pending == null) {
                if (FREE.isEmpty()) {
                    pending = new Pending(new ByteBufferBuilder(SINK_BUILDER_BYTES));
                    GlintProfiler.count(Stat.BUILDER_ALLOC);
                } else {
                    pending = FREE.removeLast();
                }
                pending.type = type;
                pending.builder = new BufferBuilder(pending.bytes, type.mode(), type.format());
                building.put(type, pending);
                order.add(pending);
            }
            return pending.builder;
        }

        public void end(RenderType type) {
            if (building.isEmpty()) return;
            Pending pending = building.remove(type);
            if (pending == null) return;
            order.remove(pending);
            draw(pending);
        }

        public void endAll() {
            if (order.isEmpty()) return;
            building.clear();
            int next = 0;
            try {
                while (next < order.size()) draw(order.get(next++));
            } finally {
                // A draw that threw leaves the rest undrawn. Their builders go back to the pool, or they leak.
                for (; next < order.size(); next++) {
                    Pending undrawn = order.get(next);
                    undrawn.bytes.discard();
                    recycle(undrawn);
                }
                order.clear();
            }
        }

        private static void draw(Pending pending) {
            RenderType type = pending.type;
            boolean drawn = false;
            try {
                MeshData mesh = pending.builder.build();
                if (mesh != null) {
                    if (open > 0 && batchable(mesh)) {
                        take(type, mesh, pending.bytes.pointer + mesh.vertexBuffer.offset);
                    } else {
                        type.draw(mesh);
                    }
                }
                drawn = true;
            } finally {
                // A draw that threw left its mesh open in the builder, which the pool hands out again.
                if (!drawn) pending.bytes.discard();
                recycle(pending);
            }
        }

        private static void recycle(Pending pending) {
            pending.type = null;
            pending.builder = null;
            FREE.add(pending);
        }
    }

    // On a resource reload, with the other GPU objects the renderer owns.
    public static void release() {
        RESOLVED.clear();
        for (Pending pending : FREE) {
            pending.bytes.close();
            GlintProfiler.count(Stat.BUILDER_FREE);
        }
        FREE.clear();
        if (gpuVertices != null) {
            gpuVertices.close();
            gpuVertices = null;
        }
    }
}
