package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.block.model.BakedQuad;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;

import org.joml.Matrix4f;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Consumer;

/** A glint resolves per instance through instanceResolver, then CustomGlint.ENTITY_GLINTS, so a mod bundling only the
 *  api still gets type-wide glints. */
public final class EntityGlintRender {
    private EntityGlintRender() {}

    public interface InstanceResolver {
        @Nullable Resolution resolve(LivingEntity entity);
    }

    public static final class Resolution {
        @Nullable public final CustomGlint.Data data;
        public final boolean glowing;
        public final int[] glowColors;
        // the ring's own animation through glowColors, as an item's glow has (setGlowAnim)
        public final float glowSpeed;
        public final boolean glowInterp;
        public Resolution(@Nullable CustomGlint.Data data, boolean glowing, int[] glowColors,
                          float glowSpeed, boolean glowInterp) {
            this.data = data;
            this.glowing = glowing;
            this.glowColors = glowColors;
            this.glowSpeed = glowSpeed;
            this.glowInterp = glowInterp;
        }

        // The 1.9.0 form, kept for mods that build one: speed 1, smooth.
        public Resolution(@Nullable CustomGlint.Data data, boolean glowing, int[] glowColors) {
            this(data, glowing, glowColors, 1.0f, true);
        }
    }

    public static InstanceResolver instanceResolver = entity -> null;

    // For a client-side change that has to show at once (preview screens, replay viewers). Server code uses
    // EntityGlintEvents.broadcast, whose handler refreshes every tracking client.
    public static void refreshClientCache(LivingEntity entity) {
        EntityGlintCache.put(entity.getUUID(), CustomGlint.entityGlintTag(entity));
        if (entity == resolvedEntity) resolvedEntity = null;
    }

    // One entity renders as a run of calls (the buffer wrap, the body, each layer, each armor piece), and each
    // asked the resolver again: a UUID lookup, plus a persistent-data lookup for the common entity with no
    // glint. The last answer is kept until another entity asks or the frame ends.
    private static LivingEntity resolvedEntity;
    private static Resolution resolved;

    @Nullable
    private static Resolution resolve(LivingEntity entity) {
        if (entity == resolvedEntity) return resolved;
        GlintProfiler.count(GlintProfiler.Stat.ENTITY_RESOLVE);
        resolved = instanceResolver.resolve(entity);
        resolvedEntity = entity;
        return resolved;
    }

    @Nullable
    public static Resolution resolutionFor(LivingEntity entity) {
        return resolve(entity);
    }

    // So the entity the last frame ended on (and its level) isn't held past it.
    static void beginFrame() {
        resolvedEntity = null;
        resolved = null;
    }

    // For a draw that has to end a batch of its own before the entity batch does.
    @Nullable
    public static MultiBufferSource.BufferSource batchedSource(MultiBufferSource buffer) {
        return unwrap(buffer) instanceof MultiBufferSource.BufferSource source ? source : null;
    }

    // The surface for a glint over a draw through an entity_* type (raw depth, no layering). A translucent base (the
    // slime's shell) under a pack flushes after our glint, painting over it, so it takes
    // the translucent variants that flush on top of it (see buildHorseArmorGlint). Without a pack nothing is deferred
    // and the plain glint already lands on top.
    public static CustomGlintRenderer.GlintSurface entitySurface(boolean translucent, boolean triangles) {
        if (translucent && CustomGlintRenderer.isShaderPackActive()) {
            return triangles ? CustomGlintRenderer.ENTITY_TRANSLUCENT_TRIANGLES : CustomGlintRenderer.ENTITY_TRANSLUCENT;
        }
        return triangles ? CustomGlintRenderer.ENTITY_TRIANGLES : CustomGlintRenderer.ENTITY;
    }

    // The glint pass for a model something else already drew. False when no layer could draw.
    public static boolean renderGlint(Model model, PoseStack pose, int light, MultiBufferSource buffer,
                                      CustomGlint.Data glint, CustomGlintRenderer.GlintSurface surface) {
        VertexConsumer layers = CustomGlintRenderer.glintOnly(buffer, glint, surface);
        if (layers == null) return false;
        model.renderToBuffer(pose, layers, light, OverlayTexture.NO_OVERLAY, 1.0f, 1.0f, 1.0f, 1.0f);
        return true;
    }

    // A null texture draws the glint without a ring.
    public static void renderElytra(ItemStack stack, Model elytraModel, @Nullable ResourceLocation texture, PoseStack pose,
                                    MultiBufferSource buffer, int light) {
        CustomGlint.Data glint = CustomGlint.readCached(stack);
        boolean glowing = CustomGlint.isGlowing(stack);
        if (glint == null && !glowing) return;
        // Vanilla's render pops the pose before returning, so re-apply the elytra's (0, 0, 0.125) offset.
        pose.pushPose();
        pose.translate(0.0f, 0.0f, 0.125f);
        try {
            // ARMOR: the elytra draws with armorCutoutNoCull.
            if (glint != null) renderGlint(elytraModel, pose, light, buffer, glint, CustomGlintRenderer.ARMOR);
            // Keyed on the elytra stack, not the wearer, so the elytra gets a ring of its own apart from the body's.
            if (glowing) {
                captureModelSilhouette(stack, elytraModel, texture, pose, light,
                        CustomGlintRenderer.resolveGlowColor(stack), GlowOutlineRenderer.CAT_ARMOR);
            }
        } finally {
            pose.popPose();
        }
    }

    public static MultiBufferSource wrapForEntity(LivingEntity entity, MultiBufferSource original) {
        // In a dev run both the SRG and named hooks fire, and a double wrap breaks the body's builder.
        if (original instanceof GlintWrappingBufferSource) return original;
        CustomGlint.Data data = resolveData(entity);
        if (data == null) return original;
        return new GlintWrappingBufferSource(original, data);
    }

    // For a draw that must not pick up the body glint, such as Ice and Fire mount armor, which reuses the mount's
    // own model and would otherwise be glinted all over.
    public static MultiBufferSource unwrap(MultiBufferSource buffer) {
        return buffer instanceof GlintWrappingBufferSource w ? w.delegate : buffer;
    }

    // An entity_* RenderType, by the same per-type cache the glint fan-out uses, so a hot path can ask without
    // building the type's toString.
    public static boolean isEntitySurface(RenderType rt) {
        return GlintWrappingBufferSource.surfaceOf(rt) != GlintWrappingBufferSource.NOT_ENTITY;
    }

    @Nullable
    private static CustomGlint.Data resolveData(LivingEntity entity) {
        Resolution r = resolve(entity);
        if (r != null) return r.data;
        return CustomGlint.getEntityGlint(entity.getType());
    }

    @Nullable
    public static CustomGlint.Data glintDataFor(LivingEntity entity) {
        return resolveData(entity);
    }

    // draw runs the real draw into the buffer it's given, through any other mod's wrap on the same call. For a
    // glowing entity that buffer forwards to consumer and records the silhouette in the same walk.
    public static void renderBodyTee(LivingEntityRenderer renderer, LivingEntity entity, VertexConsumer consumer,
                                     Consumer<VertexConsumer> draw) {
        VertexConsumer teed = beginBodyTee(renderer, entity, consumer);
        draw.accept(teed);
        endBodyTee(renderer, entity, teed);
    }

    // The buffer the body draws into. A begin/end pair, not a lambda, which allocated a closure for every living
    // entity every frame.
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static VertexConsumer beginBodyTee(LivingEntityRenderer renderer, LivingEntity entity, VertexConsumer consumer) {
        // The glow queue drops a shadow-pass capture anyway; recording it would only route the body through a
        // consumer that isn't a fast writer and fill a buffer for nothing.
        if (CustomGlintRenderer.isInShadowPass()) return consumer;
        Resolution r = entity.isInvisible() ? null : resolve(entity);
        if (r == null || !(r.glowing || r.glowColors.length > 0)) return consumer;
        if (renderer.getTextureLocation(entity) == null) return consumer;
        CapturingModelConsumer cap = CAPTURE_POOL.get();
        cap.reset();
        cap.delegate = consumer;
        return cap;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void endBodyTee(LivingEntityRenderer renderer, LivingEntity entity, VertexConsumer teed) {
        if (!(teed instanceof CapturingModelConsumer cap) || cap.delegate == null) return;
        cap.delegate = null;
        queueCapture(cap, renderer.getTextureLocation(entity), outlineColorFor(resolve(entity)), entity,
                GlowOutlineRenderer.CAT_ENTITY);
    }

    // Under the live modelview, the one the model was drawn with, so the deferred replay matches (as the world-item
    // path in ItemRendererMixin does). Silhouettes sharing an identity form one ring.
    public static void queueCapture(CapturingModelConsumer cap, ResourceLocation texture, int color,
                                    Object identity, int category) {
        GlowOutlineRenderer.queueModelOutline(cap.data, cap.count, texture, GlowOutlineRenderer.liveModelView(),
                color, GlowOutlineRenderer.glowKeyFor(identity, category), category);
    }

    public static int outlineColorFor(@Nullable Resolution r) {
        float off = CustomGlintRenderer.GLOW_RING_PHASE_OFFSET;
        if (r != null && r.glowColors.length > 0)
            return CustomGlintRenderer.computeAnimatedGlowColor(r.glowColors, r.glowSpeed, r.glowInterp, off);
        if (r != null && r.data != null) return CustomGlintRenderer.computeAnimatedColor(r.data, 0, off);
        return 0xFFFFFFFF;
    }

    public static final class OutlineSpec {
        public final Object identity;
        public final ResourceLocation tex;
        public final int color, category;
        public OutlineSpec(Object identity, ResourceLocation tex, int color, int category) {
            this.identity = identity; this.tex = tex; this.color = color; this.category = category;
        }
    }

    // The 1.9.0 form, kept for mods that call it.
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void renderBodyTee(LivingEntityRenderer renderer, LivingEntity entity, EntityModel model,
                                     PoseStack pose, VertexConsumer consumer, int light, int overlay,
                                     float red, float green, float blue, float alpha) {
        renderBodyTee(renderer, entity, consumer,
                vc -> model.renderToBuffer(pose, vc, light, overlay, red, green, blue, alpha));
    }

    // The 1.9.0 form, kept for mods that call it.
    public static void teeOutline(Model model, PoseStack pose, VertexConsumer realVc, int light, int overlay,
                                  float red, float green, float blue, float alpha, @Nullable OutlineSpec spec) {
        teeOutline(realVc, spec, vc -> model.renderToBuffer(pose, vc, light, overlay, red, green, blue, alpha));
    }

    // For an entity surface layer (wool, saddle, stray clothing). The entity as identity with CAT_ENTITY folds it
    // into the body ring.
    @Nullable
    public static OutlineSpec surfaceOutlineSpec(LivingEntity entity, ResourceLocation texture) {
        if (texture == null || entity.isInvisible()) return null;
        Resolution r = resolve(entity);
        if (r == null || !(r.glowing || r.glowColors.length > 0)) return null;
        return new OutlineSpec(entity, texture, outlineColorFor(r), GlowOutlineRenderer.CAT_ENTITY);
    }

    public static void teeOutline(VertexConsumer realVc, @Nullable OutlineSpec spec, Consumer<VertexConsumer> draw) {
        VertexConsumer teed = beginTee(realVc, spec);
        draw.accept(teed);
        endTee(teed, spec);
    }

    // beginTee and endTee are teeOutline without a closure per draw.
    public static VertexConsumer beginTee(VertexConsumer realVc, @Nullable OutlineSpec spec) {
        if (spec == null || CustomGlintRenderer.isInShadowPass()) return realVc;
        CapturingModelConsumer cap = CAPTURE_POOL.get();
        cap.reset();
        cap.delegate = realVc;
        return cap;
    }

    public static void endTee(VertexConsumer teed, @Nullable OutlineSpec spec) {
        if (spec == null || !(teed instanceof CapturingModelConsumer cap) || cap.delegate == null) return;
        cap.delegate = null;
        queueCapture(cap, spec.tex, spec.color, spec.identity, spec.category);
    }

    // For worn items (humanoid armor, elytra, horse barding), which have no single tee point: a second,
    // record-only walk at the layer's RETURN. category picks the ring thickness.
    public static void captureModelSilhouette(Object identity, Model model, ResourceLocation texture,
                                              PoseStack pose, int light, int color, int category) {
        if (model == null || texture == null || CustomGlintRenderer.isInShadowPass()) return; // the queue would drop it, so skip the model walk too
        CapturingModelConsumer cap = CAPTURE_POOL.get();
        cap.reset();
        long started = GlintProfiler.begin();
        model.renderToBuffer(pose, cap, light, OverlayTexture.NO_OVERLAY, 1.0f, 1.0f, 1.0f, 1.0f);
        queueCapture(cap, texture, color, identity, category);
        GlintProfiler.end(GlintProfiler.Stat.MODEL_GLOW_CAPTURE, started);
    }

    // captureModelSilhouette for raw ModelPart[] (Epic Knights decorations). With the wearer as identity and
    // CAT_ARMOR it joins the body and armor ring with no seam.
    public static void capturePartsSilhouette(Object identity, ModelPart[] parts, ResourceLocation texture,
                                              PoseStack pose, int light, int color, int category) {
        if (parts == null || texture == null || CustomGlintRenderer.isInShadowPass()) return;
        CapturingModelConsumer cap = CAPTURE_POOL.get();
        cap.reset();
        for (ModelPart part : parts) {
            part.render(pose, cap, light, OverlayTexture.NO_OVERLAY, 1.0f, 1.0f, 1.0f, 1.0f);
        }
        queueCapture(cap, texture, color, identity, category);
    }

    private static final ThreadLocal<CapturingModelConsumer> CAPTURE_POOL =
            ThreadLocal.withInitial(CapturingModelConsumer::new);

    /** Records each vertex's camera-relative [x,y,z,u,v] for a glow silhouette. A model's vertex(Matrix4f, ...) call
     *  breaks into vertex(x,y,z) then uv(u,v), so the position waits on vertex and the 5 floats go in on uv. With
     *  delegate set it forwards every call too, so one model walk draws the entity and records it. */
    public static final class CapturingModelConsumer implements VertexConsumer {
        public float[] data = new float[4096];
        public int count = 0;
        public VertexConsumer delegate;
        private float px, py, pz;

        public void reset() { count = 0; delegate = null; }

        private void put(float u, float v) {
            if (count + GlowOutlineRenderer.VERTEX_FLOATS > data.length) data = Arrays.copyOf(data, data.length * 2);
            data[count++] = px; data[count++] = py; data[count++] = pz; data[count++] = u; data[count++] = v;
        }

        // Every putBulkData overload records the quad itself rather than through vanilla's allocating per-vertex
        // path (see GlowOutlineRenderer.recordQuad), and hands the delegate the same call, which a BufferBuilder
        // takes through Embeddium's fast path.
        private void putQuad(PoseStack.Pose pose, BakedQuad quad) {
            int n = GlowOutlineRenderer.quadFloats(quad);
            if (count + n > data.length) data = Arrays.copyOf(data, Math.max(data.length * 2, count + n));
            GlowOutlineRenderer.recordQuad(pose, quad, data, count);
            count += n;
        }

        @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float r, float g, float b, int light, int overlay) {
            putQuad(pose, quad);
            if (delegate != null) delegate.putBulkData(pose, quad, r, g, b, light, overlay);
        }

        // Model parts (ModelPart.Cube.compile, Citadel's model boxes) write each vertex through this one call. The
        // interface default splits it into six, and a BufferBuilder delegate then misses its own one-call fast path.
        @Override public void vertex(float x, float y, float z, float red, float green, float blue, float alpha,
                                     float u, float v, int overlay, int light, float nx, float ny, float nz) {
            px = x; py = y; pz = z;
            put(u, v);
            if (delegate != null) delegate.vertex(x, y, z, red, green, blue, alpha, u, v, overlay, light, nx, ny, nz);
        }

        @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float r, float g, float b, float a, int light, int overlay, boolean readExistingColor) {
            putQuad(pose, quad);
            if (delegate != null) delegate.putBulkData(pose, quad, r, g, b, a, light, overlay, readExistingColor);
        }

        @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float[] brightness, float r, float g, float b, int[] lights, int overlay, boolean mulColor) {
            putQuad(pose, quad);
            if (delegate != null) delegate.putBulkData(pose, quad, brightness, r, g, b, lights, overlay, mulColor);
        }

        @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float[] brightness, float r, float g, float b, float a, int[] lights, int overlay, boolean mulColor) {
            putQuad(pose, quad);
            if (delegate != null) delegate.putBulkData(pose, quad, brightness, r, g, b, a, lights, overlay, mulColor);
        }

        @Override public VertexConsumer vertex(double x, double y, double z) { px = (float) x; py = (float) y; pz = (float) z; if (delegate != null) delegate.vertex(x, y, z); return this; }
        @Override public VertexConsumer uv(float u, float v) { put(u, v); if (delegate != null) delegate.uv(u, v); return this; }
        @Override public VertexConsumer color(int r, int g, int b, int a) { if (delegate != null) delegate.color(r, g, b, a); return this; }
        @Override public VertexConsumer overlayCoords(int u, int v) { if (delegate != null) delegate.overlayCoords(u, v); return this; }
        @Override public VertexConsumer uv2(int u, int v) { if (delegate != null) delegate.uv2(u, v); return this; }
        @Override public VertexConsumer normal(float nx, float ny, float nz) { if (delegate != null) delegate.normal(nx, ny, nz); return this; }
        @Override public void endVertex() { if (delegate != null) delegate.endVertex(); }
        @Override public void defaultColor(int r, int g, int b, int a) { if (delegate != null) delegate.defaultColor(r, g, b, a); }
        @Override public void unsetDefaultColor() { if (delegate != null) delegate.unsetDefaultColor(); }
    }

    /**
     * Fans every entity_* RenderType a render asks for through the entity's glint layers, as ItemRendererMixin's
     * getFoilBuffer does for items. Only types named entity_* are wrapped: every stock entity model and overlay
     * layer, and none of text, name tags, particles or our own glint types.
     */
    public static final class GlintWrappingBufferSource implements MultiBufferSource {
        final MultiBufferSource delegate;
        final CustomGlint.Data glint;
        // TRIANGLES-mode glint RTs instead of QUADS, for renderers whose entity draw is a triangle list
        // (Epic Fight patched meshes). A quad glint RT fed a triangle stream shatters into facets.
        final boolean triangles;

        GlintWrappingBufferSource(MultiBufferSource delegate, CustomGlint.Data glint) {
            this(delegate, glint, false);
        }

        public GlintWrappingBufferSource(MultiBufferSource delegate, CustomGlint.Data glint, boolean triangles) {
            this.delegate = delegate;
            this.glint = glint;
            this.triangles = triangles;
        }

        @Override
        public VertexConsumer getBuffer(RenderType rt) {
            byte surface = surfaceOf(rt);
            if (surface == NOT_ENTITY) return delegate.getBuffer(rt);
            // Not onto an item the entity holds: ItemInHandLayer's draws go through entity_solid and
            // entity_translucent during the entity render, and the item has its own glint from ItemRendererMixin.
            if (CustomGlintRenderer.currentItem() != null) return delegate.getBuffer(rt);
            // The same for a worn piece another mod draws itself (see beginWornPiece).
            if (CustomGlintRenderer.drawingWornPiece()) return delegate.getBuffer(rt);

            CustomGlintRenderer.GlintSurface glintSurface = entitySurface(surface == TRANSLUCENT_ENTITY, triangles);
            long started = GlintProfiler.begin();
            VertexConsumer combined = CustomGlintRenderer.withGlint(delegate, glint, glintSurface, rt);
            GlintProfiler.end(GlintProfiler.Stat.ENTITY_GLINT, started);
            return combined;
        }

        private static final byte NOT_ENTITY = 0, OPAQUE_ENTITY = 1, TRANSLUCENT_ENTITY = 2;

        // Worked out once per RenderType: toString() spells out the whole composite state, a few hundred characters
        // built on every call, and this runs on every buffer a glinted entity asks for, every frame. RenderType has
        // identity equality, so this is an identity map, weak so a dropped RenderType leaves with it.
        private static final Map<RenderType, Byte> SURFACE = Collections.synchronizedMap(new WeakHashMap<>());

        private static byte surfaceOf(RenderType rt) {
            Byte known = SURFACE.get(rt);
            if (known != null) return known;
            String name = rt.toString();
            byte surface = !(name.startsWith("entity_") || name.startsWith("RenderType[entity_")) ? NOT_ENTITY
                    : name.contains("translucent") ? TRANSLUCENT_ENTITY : OPAQUE_ENTITY;
            SURFACE.put(rt, surface);
            return surface;
        }
    }
}
