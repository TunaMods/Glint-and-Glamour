package net.tunamods.customglint.module.compat.epicfight.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.entity.LivingEntity;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Client-only helper for the Epic Fight glow-outline compat. Epic Fight cancels vanilla
 * {@code LivingEntityRenderer.render} through {@code RenderLivingEvent.Pre} and draws its own
 * skinned mesh in {@code PatchedLivingEntityRenderer.render}, so our core
 * {@code LivingEntityRendererMixin} (the in-phase body tee that feeds the glow silhouette) never
 * fires for patched entities, so the outline just vanishes.
 *
 * This re-establishes the glow capture on Epic Fight's own render path. {@link PatchedLivingEntityRendererMixin}
 * wraps the {@code MultiBufferSource} arg at HEAD with a {@link CaptureSource}; every triangle-mode
 * {@code entity_*} draw (body mesh + patched armor / cape / eyes layers) is teed into a record-only
 * buffer, and at RETURN the accumulated silhouettes are queued into {@link GlowOutlineRenderer} keyed
 * so the whole figure composes as ONE ring.
 *
 * <p>Epic Fight meshes are drawn through {@code EpicFightRenderTypes.getTriangulated(...)}, a
 * TRIANGLES-mode RenderType, so the capture is queued via {@link GlowOutlineRenderer#queueModelOutlineTriangles}
 * (the default queue replays in QUADS order and would scramble a triangle-list stream).
 *
 * <p>Known limitation: Epic Fight's optional GPU-skinning path ("activate compute shader") transforms
 * vertices on the GPU and never touches the CPU {@code VertexConsumer}, so the silhouette can't be
 * captured there. That path is off by default; the outline reappears with it disabled.
 */
public final class EpicFightEntityGlow {
    private EpicFightEntityGlow() {}

    // One entry per active render, pushed at HEAD and popped at RETURN; NONE for a non-glowing one, since
    // ArrayDeque takes no null. Render thread only.
    private static final Deque<CaptureSource> STACK = new ArrayDeque<>();
    private static final CaptureSource NONE = new CaptureSource();
    // Sources flush has emptied, with the recorders they grew, for the next glowing figure: a new source and a
    // 16 KB recorder per render type per glowing entity per frame was the alternative.
    private static final Deque<CaptureSource> SPARE = new ArrayDeque<>();

    // HEAD hook. Two jobs, both because Epic Fight draws its mesh through a TRIANGLES-mode RenderType:
    //
    // 1. Strip the core GlintWrappingBufferSource the vanilla LivingEntityRendererMixin
    // installed (its RenderLivingEvent.Pre fires from vanilla render before Epic Fight
    // cancels it). That wrapper fans the glint through QUADS RTs; fed Epic Fight's triangle stream it
    // shatters into giant facets. We re-install the same fan-out through TRIANGLES-mode glint RTs instead.
    //
    // 2. When the entity glows, tee every mesh draw into the glow silhouette (a CaptureSource).
    //
    // Always pushes a stack frame (NONE when not capturing) so the RETURN pop stays balanced.
    public static MultiBufferSource wrap(LivingEntity entity, MultiBufferSource original) {
        if (original instanceof CaptureSource) { STACK.push((CaptureSource) original); return original; }
        if (CustomGlintRenderer.isInShadowPass()) { STACK.push(NONE); return original; }
        long started = GlintProfiler.begin();
        try {
            return wrapForFigure(entity, original);
        } finally {
            GlintProfiler.end(GlintProfiler.Stat.COMPAT_EPICFIGHT, started);
        }
    }

    private static MultiBufferSource wrapForFigure(LivingEntity entity, MultiBufferSource original) {
        MultiBufferSource raw = EntityGlintRender.unwrap(original);
        CustomGlint.Data glint = entity.isInvisible() ? null : EntityGlintRender.glintDataFor(entity);
        MultiBufferSource glintLayer = glint != null
                ? new EntityGlintRender.GlintWrappingBufferSource(raw, glint, true) // TRIANGLES-mode glint
                : raw;
        EntityGlintRender.Resolution r = entity.isInvisible() ? null : EntityGlintRender.resolutionFor(entity);
        boolean glow = r != null && (r.glowing || r.glowColors.length > 0);
        if (!glow) { STACK.push(NONE); return glintLayer; }
        CaptureSource src = SPARE.isEmpty() ? new CaptureSource() : SPARE.pop();
        src.begin(glintLayer, EntityGlintRender.outlineColorFor(r), entity);
        STACK.push(src);
        return src;
    }

    public static void flush() {
        if (STACK.isEmpty()) return;
        CaptureSource src = STACK.pop();
        if (src == NONE) return;
        long started = GlintProfiler.begin();
        src.emit();
        SPARE.push(src);
        GlintProfiler.end(GlintProfiler.Stat.COMPAT_EPICFIGHT, started);
    }

    // Tees every entity_* draw into a recorder per RenderType while forwarding it unchanged.
    private static final class CaptureSource implements MultiBufferSource {
        // Recorders are kept between figures; past this many render types they are dropped instead, or one
        // figure with many textures would pin them all.
        private static final int KEPT_RECORDERS = 8;

        private MultiBufferSource delegate;
        private int color;
        private LivingEntity entity;
        private final Map<RenderType, EntityGlintRender.CapturingModelConsumer> captures = new LinkedHashMap<>();

        void begin(MultiBufferSource delegate, int color, LivingEntity entity) {
            this.delegate = delegate;
            this.color = color;
            this.entity = entity;
            if (captures.size() > KEPT_RECORDERS) captures.clear();
            else for (EntityGlintRender.CapturingModelConsumer cap : captures.values()) cap.reset();
        }

        @Override
        public VertexConsumer getBuffer(RenderType rt) {
            VertexConsumer base = delegate.getBuffer(rt);
            // The held item routes through entity_* RTs too (ItemInHandLayer). It has its own per-item
            // glint / glow via ItemRendererMixin, so don't fold it into the entity's body ring.
            if (CustomGlintRenderer.currentItem() != null) return base;
            if (!isTriangleEntityRt(rt)) return base;
            EntityGlintRender.CapturingModelConsumer cap = captures.get(rt);
            if (cap == null) captures.put(rt, cap = new EntityGlintRender.CapturingModelConsumer());
            cap.delegate = base;
            return cap;
        }

        // Under the draw-time modelview; the entity's position is already in the camera-relative vertices.
        void emit() {
            int key = GlowOutlineRenderer.glowKeyFor(entity, GlowOutlineRenderer.CAT_ENTITY);
            for (Map.Entry<RenderType, EntityGlintRender.CapturingModelConsumer> e : captures.entrySet()) {
                EntityGlintRender.CapturingModelConsumer cap = e.getValue();
                cap.delegate = null;
                if (cap.count <= 0) continue;
                GlowOutlineRenderer.queueModelOutlineTriangles(cap.data, cap.count,
                        GlowOutlineRenderer.resolveRenderTypeTexture(e.getKey()), GlowOutlineRenderer.liveModelView(),
                        color, key, GlowOutlineRenderer.CAT_ENTITY);
            }
            delegate = null;
            entity = null;
        }
    }

    private static boolean isTriangleEntityRt(RenderType rt) {
        return rt.mode() == VertexFormat.Mode.TRIANGLES && EntityGlintRender.isEntitySurface(rt);
    }
}
