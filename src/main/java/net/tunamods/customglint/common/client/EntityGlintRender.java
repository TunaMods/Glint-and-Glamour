package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.logging.LogUtils;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.util.context.ContextKey;
import net.minecraft.world.entity.LivingEntity;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.CustomGlintComponents;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.GlintProfiler.Stat;

import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;

import static net.tunamods.customglint.CustomGlintMod.MOD_ID;

/**
 * Client-only entity glint draw. Called from {@code LivingEntityRendererMixin} at the point just before
 * the renderer's outer popPose, so the pose stack is still in entity-local space (matches the
 * vantage of armor/layer renderers).
 *
 * Resolution order: per-instance via the registered {@link InstanceResolver} (default reads the synced
 * {@link CustomGlintComponents#ENTITY_GLINT} attachment), then the {@link CustomGlint#ENTITY_GLINTS} type registry.
 */
public final class EntityGlintRender {
    private EntityGlintRender() {}

    public interface InstanceResolver {
        @Nullable Resolution resolve(LivingEntity entity);
    }

    public static final class Resolution {
        @Nullable public final CustomGlint.Data data;
        public final boolean glowing;
        public final int[] glowColors;
        public Resolution(@Nullable CustomGlint.Data data, boolean glowing, int[] glowColors) {
            this.data = data;
            this.glowing = glowing;
            // Normalize null → empty; callers deref .length every frame.
            this.glowColors = glowColors == null ? NO_COLORS : glowColors;
        }
    }

    // Default resolver: read the synced CustomGlintComponents.ENTITY_GLINT attachment off the
    // entity. Overridable by compat that wants a different per-instance source.
    public static InstanceResolver instanceResolver = entity -> {
        CustomGlint.GlintState s = entity.getExistingDataOrNull(CustomGlintComponents.ENTITY_GLINT);
        if (s == null || s.isEmpty()) return null;
        return new Resolution(s.data(), s.glowing(), s.glowColors());
    };

    // Render-state attachment key. In 26.1 the entity render is decoupled from the entity: by draw
    // time LivingEntityRenderer.submit only has a LivingEntityRenderState.
    // A NeoForge RegisterRenderStateModifiersEvent modifier (installed in CustomGlintClientInit)
    // resolves the glint from the entity during extraction and stashes it here via
    // state.setRenderData(RENDER_DATA, ...); LivingEntityRendererMixin reads it back with
    // state.getRenderData(RENDER_DATA). This is the entity analog of the item carrier.
    public static final ContextKey<Resolution> RENDER_DATA =
            new ContextKey<>(CustomGlint.res("entity_glint"));

    // Per-frame glow-outline request for a glowing entity body. Set on the render state by
    // LivingEntityRendererMixin (which has getTextureLocation); read at draw time by
    // ModelFeatureRendererMixin to tee the silhouette in-phase, vanilla's own outline path
    // (see ModelFeatureRenderer.prepareModel) does the same with outlineColor. Cleared
    // to null every frame for non-glowing entities, so a pooled/reused render state can't leak a stale
    // outline. color is the resolved animated glow colour; texture drives the mask
    // alpha-discard so the silhouette follows the real entity shape.
    public static final ContextKey<GlowOutline> GLOW_OUTLINE =
            new ContextKey<>(CustomGlint.res("glow_outline"));

    /** {@code model} is the entity's main body model; the in-phase tee fires only when a submit's model
     *  matches it, so overlay layers (which share the render state but submit their own models) don't get
     *  teed with the body texture. Worn armor outlines stay on the separate equipment path. */
    public record GlowOutline(int color, Identifier texture, Object model) {}

    // Full glint resolution for an entity (per-instance NBT first, then the CustomGlint.ENTITY_GLINTS
    // type registry). Returns null when the entity has no glint at all. Called by the render-state
    // modifier during extraction, never per-frame on the draw thread.
    @Nullable
    public static Resolution resolveResolution(LivingEntity entity) {
        GlintProfiler.count(Stat.ENTITY_RESOLVE);
        Resolution r = instanceResolver.resolve(entity);
        if (r != null) return r;
        CustomGlint.Data data = CustomGlint.getEntityGlint(entity.getType());
        if (data == null) return null;
        return new Resolution(data, false, NO_COLORS);
    }

    /**
     * Submits the entity-body glint as deferred model nodes, one {@code submitModel} per glint
     * layer/colour, reusing the renderer's body {@code model} so the glint follows the entity
     * silhouette exactly (the 26.1 replacement for the old {@code GlintWrappingBufferSource} fan-out).
     * The animated colour rides the node's {@code tintedColor} (= the model's per-vertex colour, read
     * by {@code customglint:core/glint_color}); {@code forEntityGlint} is NO_LAYERING + EQUAL depth to
     * match the entity body's {@code entityCutoutNoCull} draw. Outline/glow is a separate pass.
     */
    public static void submitEntityGlint(OrderedSubmitNodeCollector collector, EntityModel model, Object state,
                                         PoseStack pose, int light, CustomGlint.Data glint, @Nullable Identifier texture) {
        submitEntityGlint(collector, model, state, pose, light, glint, texture, false, false);
    }

    public static void submitEntityGlint(OrderedSubmitNodeCollector collector, EntityModel model, Object state,
                                         PoseStack pose, int light, CustomGlint.Data glint, @Nullable Identifier texture,
                                         boolean isLayer) {
        submitEntityGlint(collector, model, state, pose, light, glint, texture, isLayer, false);
    }

    /**
     * @param isLayer true for a {@code RenderLayer} surface (sheep wool, slime outer, saddle, …) caught by
     *     {@code SubmitNodeCollectionMixin}, false for the base body ({@code LivingEntityRendererMixin}).
     *     Layers use the LEQUAL {@link CustomGlintRenderer#forEntityLayerGlint} (flush/translucent over the
     *     body → EQUAL flickers on the ~1 ULP raster mismatch); the body uses EQUAL {@code forEntityGlint}.
     */
    @SuppressWarnings("rawtypes")
    public static void submitEntityGlint(OrderedSubmitNodeCollector collector, EntityModel model, Object state,
                                         PoseStack pose, int light, CustomGlint.Data glint, @Nullable Identifier texture,
                                         boolean isLayer, boolean translucentShell) {
        long started = GlintProfiler.begin();
        submitGlintLayers(collector, model, state, pose, light, glint, texture, isLayer, translucentShell);
        GlintProfiler.end(Stat.ENTITY_GLINT, started);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void submitGlintLayers(OrderedSubmitNodeCollector collector, EntityModel model, Object state,
                                          PoseStack pose, int light, CustomGlint.Data glint, @Nullable Identifier texture,
                                          boolean isLayer, boolean translucentShell) {
        CustomGlint.Layer[] gl = glint.layers();
        // Under an active shader pack NOTHING draws in-phase correctly: Iris replaces our program, so
        // chromatic goes flat white and normal glint goes SOLID (opaque gbuffer program). Queue BOTH for
        // the post-Iris overlay drain instead. See queueGlintOverlayModel / drainChromaticOverlays.
        // A TRANSLUCENT shell (slime outer cube) takes the LOOSE overlay RT: its committed depth is
        // re-sorted every frame under Iris, so the tight per-part occlusion drops the glint out per-face.
        boolean pack = CustomGlintRenderer.isShaderPackActive();
        for (int layerIdx = 0; layerIdx < gl.length; layerIdx++) {
            boolean chroma = CustomGlint.isChromatic(gl[layerIdx]);
            int passes = passCount(gl[layerIdx]);
            for (int i = 0; i < passes; i++) {
                if (!pack) {
                    RenderType rt = isLayer ? CustomGlintRenderer.forEntityLayerGlint(glint, layerIdx, i)
                                            : CustomGlintRenderer.forEntityGlint(glint, layerIdx, i);
                    if (rt != null) submitGlintNode(collector, model, state, pose, rt, light, passColor(glint, layerIdx, i));
                } else if (chroma) {
                    RenderType rt = translucentShell
                            ? CustomGlintRenderer.forEntityGlintOverlayLoose(glint, layerIdx, texture)
                            : CustomGlintRenderer.forEntityGlintOverlay(glint, layerIdx, texture);
                    if (rt != null) queueChromaticModel(model, state, pose.last(), rt, light, false);
                } else {
                    RenderType rt = translucentShell
                            ? CustomGlintRenderer.forEntityGlintOverlayNormalLoose(glint, layerIdx, i, texture)
                            : CustomGlintRenderer.forEntityGlintOverlayNormal(glint, layerIdx, i, texture);
                    if (rt != null) queueGlintOverlayModel(model, state, pose.last(), rt, light,
                            passColor(glint, layerIdx, i), false);
                }
            }
        }
    }

    // The passes a layer draws: one per color when its colors show at once, else one. Chromatic is always one,
    // its palette carries every color.
    public static int passCount(CustomGlint.Layer layer) {
        return layer.simultaneous() && !CustomGlint.isChromatic(layer) ? layerColors(layer).length : 1;
    }

    // The vertex color of pass i of a layer: that color when its colors show at once, else its animated color.
    public static int passColor(CustomGlint.Data glint, int layerIdx, int pass) {
        CustomGlint.Layer layer = glint.layers()[layerIdx];
        return layer.simultaneous() && !CustomGlint.isChromatic(layer)
                ? CustomGlintRenderer.packAdjustedColor(glint, layerIdx, layerColors(layer)[pass])
                : CustomGlintRenderer.computeAnimatedColor(glint, layerIdx);
    }

    // A layer's colours, or a single white placeholder when the editor never assigned one, so an
    // unchosen layer still draws instead of silently vanishing. The colours stay empty everywhere else, so the
    // layer isn't "chosen" and can't be printed. Every glint loop starts here.
    public static int[] layerColors(CustomGlint.Layer layer) {
        int[] colors = layer.colors();
        return colors.length == 0 ? CustomGlintRenderer.WHITE_ONLY : colors;
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void submitGlintNode(OrderedSubmitNodeCollector collector, EntityModel model, Object state,
                                        PoseStack pose, RenderType rt, int light, int argb) {
        // Alpha honoured verbatim (A=0 → invisible). Colour sources OR in 0xFF by default, so a 0 alpha
        // byte is only ever a deliberate editor A value and must not be forced opaque.
        collector.submitModel(model, state, pose, rt, light, OverlayTexture.NO_OVERLAY, argb, null, 0, null);
    }

    /**
     * Submits the glint for a special-renderer 3D item (shield, trident; in 26.2 a single-part item like the
     * trident submits a {@code Model.Simple} through {@code submitModel} too), one model node per glint
     * layer/colour into the item glint RenderType ({@code isItem=false} → 3D scale), so the glint follows the
     * model shape. The submit-node analog of the quad-item {@code getFoilBuffer} replacement: vanilla foil is
     * gated on enchantment, but a glinted item need not be enchanted, so we draw our own glint geometry
     * independently. Called from {@code SubmitNodeCollectionMixin} during the special renderer's submit (item
     * glint context active). The {@code state} is re-applied at draw via {@code model.setupAnim(state)}
     * ({@code Unit.INSTANCE} for shield/trident), exactly as {@code ModelFeatureRenderer} does for the base model.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static void submitSpecialModelGlint(OrderedSubmitNodeCollector collector,
            Model model, Object state, PoseStack pose, int light, CustomGlint.Data glint) {
        // Special submitModel items (shield, trident) render their glint at the 3D scale
        // (forGlint isItem=false → 1.0), the largest / most readable design. Higher scale values TILE the
        // design more densely (smaller), so the old ×4 pre-scale (SPECIAL_MODEL_PATTERN_SCALE) made the
        // shield's design far too small; it was removed. patternScale (the wand/menu slider) tunes from here.
        CustomGlint.Layer[] gl = glint.layers();
        boolean pack = CustomGlintRenderer.isShaderPackActive();
        for (int layerIdx = 0; layerIdx < gl.length; layerIdx++) {
            boolean chroma = CustomGlint.isChromatic(gl[layerIdx]);
            int passes = passCount(gl[layerIdx]);
            for (int i = 0; i < passes; i++) {
                if (!pack) {
                    // Chromatic takes the standardized special-item scale (matches the shader overlay on/off a
                    // pack); normal glint keeps the 3D scale (isItem=false → big, readable design).
                    RenderType rt = chroma ? CustomGlintRenderer.forChromaticSpecialGlint(glint, layerIdx)
                                           : CustomGlintRenderer.forGlint(glint, layerIdx, false, i);
                    if (rt != null) collector.submitModel(model, state, pose, rt, light, OverlayTexture.NO_OVERLAY,
                            passColor(glint, layerIdx, i), null, 0, null);
                } else if (chroma) {
                    RenderType rt = CustomGlintRenderer.forSpecialItemGlintOverlay(glint, layerIdx);
                    if (rt != null) queueChromaticModel(model, state, pose.last(), rt, light, inFirstPersonHand());
                } else {
                    RenderType rt = CustomGlintRenderer.forSpecialItemGlintOverlayNormal(glint, layerIdx, i);
                    if (rt != null) queueGlintOverlayModel(model, state, pose.last(), rt, light,
                            passColor(glint, layerIdx, i), inFirstPersonHand());
                }
            }
        }
    }

    public static int outlineColorFor(Resolution r) {
        return resolveOutlineColor(r.data, r.glowColors, 1.0f, true);
    }

    /**
     * One queued held/dropped item glow outline: the item's baked quads, the camera-relative
     * {@code ItemFeatureRenderer.Submit} pose snapshot, light, and the resolved animated glow colour. Captured during
     * {@code ItemFeatureRenderer.prepareSubmit} (see {@code ItemRendererMixin}) and replayed in the same
     * {@link #drainBodyOutlines()} pass as entity bodies so the item silhouette joins the unioned ring
     * and shares the single fullscreen composite. Items render as a list of {@link BakedQuad}s, not an
     * {@link EntityModel}, so there's no setupAnim to re-apply, the quads are self-contained.
     */
    private static final class ItemOutlineJob {
        final List<BakedQuad> quads;
        final PoseStack.Pose pose;
        final int light;
        final int color;
        // The item this node belongs to, null for a node on its own. See CgGlintHolder.customglint$getGlowGroup.
        @Nullable final Object group;
        ItemOutlineJob(List<BakedQuad> quads,
                       PoseStack.Pose pose, int light, int color, @Nullable Object group) {
            this.quads = quads; this.pose = pose; this.light = light; this.color = color; this.group = group;
        }
    }

    private static final List<ItemOutlineJob> ITEM_OUTLINES = new ArrayList<>();
    /** First-person held-item outlines, kept OUT of {@link #ITEM_OUTLINES} so the world drain
     *  ({@code allowScissor==true}) never composites them. The held item's pose is in the hand's view
     *  space, so it must be drained only by the hand-projection drain ({@code allowScissor==false}):
     *  {@code ItemInHandRendererMixin} off the shader path, {@code GameRendererMixin} (renderItemInHand
     *  RETURN) under an active Iris pack. Under Iris the hand item is captured DURING the level framegraph
     *  (Iris renders the hand in-pipeline), so the world drain would otherwise consume + clear it with the
     *  world projection, the "outline floats ~1 block off the item, anchored" symptom. A separate queue
     *  the world drain leaves untouched lets it survive to the hand drain. See the TRIED note in
     *  {@code GameRendererMixin}. */
    private static final List<ItemOutlineJob> HELD_FP_OUTLINES = new ArrayList<>();

    /** Full-opaque texture for special/3D item silhouettes: alpha never discards, so the whole model
     *  shape outlines (the 1.21.1 BEWLR "white.png full 3D fill" approach). */
    private static final Identifier WHITE = Identifier.fromNamespaceAndPath("neoforge", "textures/white.png");

    // Outline GROUPING (see drainBodyOutlines): separate objects keep separate rings through the per-object
    // id the mask carries, so groups only split where the ring result must differ: all entity bodies + worn
    // armor share one, all items share one, and an ownGroup job (elytra / cape) rings alone. Ids:
    //   - entity body + that entity's worn armor → the entity RENDER STATE identity (so one creature reads
    //     as a single outline, but two players/mobs stay separate).
    //   - each held/dropped/special item → its own id (per-item submit token / item Submit identity).

    /**
     * One queued model-based glow outline: a posed {@link Model} (worn armor,
     * elytra, barding, or a special-renderer 3D item like a shield) + its render {@code state}, a
     * camera-relative pose snapshot, the silhouette texture, light, and resolved glow colour. Drawn in
     * {@link #drainBodyOutlines()} exactly like an entity body, {@code model.setupAnim(state)} re-poses
     * the shared model before tracing, so multiple wearers don't get the last one's pose.
     */
    @SuppressWarnings("rawtypes")
    private static final class ModelOutlineJob {
        final Model model;
        final Object state;
        final Identifier texture;
        final PoseStack.Pose pose;
        final int light;
        final int color;
        final Object group;
        final boolean entityBound; // worn equipment on an entity (→ merges into the shared entity ring)
                                   // vs a special-renderer item (→ stays its own ring like dropped items)
        final boolean ownGroup;    // force an ISOLATED mask+composite even though entityBound (elytra/cape):
                                   // its ring is computed alone so the body's nearer silhouette can't eat the
                                   // wings and the composite can't drop the seam. Still CAT_ARMOR for thickness.
        ModelOutlineJob(Model model, Object state, Identifier texture,
                        PoseStack.Pose pose, int light, int color, Object group, boolean entityBound,
                        boolean ownGroup) {
            this.model = model; this.state = state; this.texture = texture;
            this.pose = pose; this.light = light; this.color = color; this.group = group;
            this.entityBound = entityBound; this.ownGroup = ownGroup;
        }
    }

    private static final List<ModelOutlineJob> MODEL_OUTLINES = new ArrayList<>();
    /** First-person held SPECIAL/3D items (shield, trident, all via submitModel), kept OUT of
     *  {@link #MODEL_OUTLINES} for the same reason as {@link #HELD_FP_OUTLINES}:
     *  their pose is hand-local, so the world drain would float the ring ~1 block off the item (worst under
     *  Iris, which renders the hand mid-framegraph). Routed here when {@link #inFirstPersonHand()} (set
     *  across {@code ItemInHandRenderer.submitHandsWithItems}, which both the vanilla and Iris hand paths
     *  call); drained only by the hand-projection drain. See the TRIED history in {@code GameRendererMixin}. */
    private static final List<ModelOutlineJob> HELD_FP_MODEL_OUTLINES = new ArrayList<>();

    // True only while ItemInHandRenderer.submitHandsWithItems runs (set by
    // ItemInHandRendererMixin). Render thread only, a plain flag like SubmitNodeCollectionMixin's
    // cg_addingGlint. Special-item outline queues consult it to route first-person hand items to the
    // hand-only queues above.
    private static boolean inFirstPersonHand = false;
    public static void beginFirstPersonHand() { inFirstPersonHand = true; }
    public static void endFirstPersonHand() { inFirstPersonHand = false; }
    public static boolean inFirstPersonHand() { return inFirstPersonHand; }

    /** One outline group's accumulated jobs, drained into an isolated mask + composite so its rings never
     *  interact with another group's. See the grouping comment in {@link #drainBodyOutlines()}. */
    private static final class Group {
        final List<ModelOutlineJob> models = new ArrayList<>();
        final List<ItemOutlineJob> items = new ArrayList<>();
    }

    /**
     * Queues a worn-equipment glow outline (humanoid armor, elytra/cape, barding, all funnel through
     * {@code EquipmentLayerRenderer.renderLayers}). The model + state are re-posed at drain via
     * {@code setupAnim}, matching how {@code ModelFeatureRenderer} draws the armor body, so the
     * silhouette tracks the wearer's animation. The {@code texture} is the armor layer texture so the
     * mask alpha-discard follows the real armor shape. No-op when the item neither glows nor has colours.
     */
    @SuppressWarnings("rawtypes")
    public static void queueArmorOutline(Model model, Object state,
            PoseStack.Pose pose, Identifier texture, int light, @Nullable CustomGlint.Data glint,
            boolean glowing, int[] glowColors, float glowSpeed, boolean glowInterp, boolean ownRing) {
        GlintProfiler.count(Stat.GLOW_JOB);
        if (pose == null || !pose.pose().isFinite()) return;
        if (model == null || state == null || texture == null) return;
        if (CustomGlintRenderer.isInShadowPass()) return;   // shadow-pass pose ⇒ detached duplicate ring
        if (!GlintClientConfig.entityOutlines() || beyondOutlineDistance(pose)) return;
        int[] gc = glowColors == null ? NO_COLORS : glowColors;
        if (!glowing && gc.length == 0) return;
        // Normal armor's group key is the entity render state, so this piece merges with that SAME entity's
        // body outline (and its other armor pieces) into one ring but stays separate from other entities;
        // the body outline (LivingEntityRendererMixin) and the armor layer receive the same render-state
        // instance per entity, so the identities match. An elytra/cape (ownRing) is a thin mesh that heavily
        // overlaps the body: in the shared mask the body's nearer silhouette eats the wings and the composite
        // drops the seam, so the wing ring keeps merging into / vanishing behind the body. Give it its OWN
        // isolated group (own mask + composite, computed alone) so it always rings on its own. Still CAT_ARMOR.
        Object group = ownRing ? WING_GROUP : state;
        MODEL_OUTLINES.add(new ModelOutlineJob(model, state, texture, keep(pose), light,
                resolveOutlineColor(glint, gc, glowSpeed, glowInterp), group, true, ownRing));
    }

    /**
     * Queues a special-renderer 3D item's glow outline (shield, etc., items submitted as a
     * {@code submitModel} during {@code ItemStackRenderState} submit rather than as baked quads). Uses a
     * white.png silhouette (full model shape) since these have no single sprite texture to alpha-discard
     * against, the 1.21.1 BEWLR approach. See {@code SubmitNodeCollectionMixin}.
     */
    @SuppressWarnings("rawtypes")
    public static void queueSpecialModelOutline(Model model, Object state,
            PoseStack.Pose pose, int light, @Nullable CustomGlint.Data glint, boolean glowing, int[] glowColors,
            float glowSpeed, boolean glowInterp) {
        GlintProfiler.count(Stat.GLOW_JOB);
        if (pose == null || !pose.pose().isFinite()) return;
        if (model == null || state == null) return;
        if (CustomGlintRenderer.isInShadowPass()) return;   // shadow-pass pose ⇒ detached duplicate ring
        if (!GlintClientConfig.itemOutlines() || beyondOutlineDistance(pose)) return;
        int[] gc = glowColors == null ? NO_COLORS : glowColors;
        if (!glowing && gc.length == 0) return;
        ModelOutlineJob job = new ModelOutlineJob(model, state, WHITE, keep(pose), light,
                resolveOutlineColor(glint, gc, glowSpeed, glowInterp), itemGroup(), false, false);
        (inFirstPersonHand ? HELD_FP_MODEL_OUTLINES : MODEL_OUTLINES).add(job);
    }

    // Group key for a special item's sub-model submits: the per-item submit token (so one shield's
    // base + patterns + foil merge into one ring), or a fresh token if none is active.
    private static Object itemGroup() {
        Object token = GlintCarrier.SUBMIT_TOKEN.get();
        return token != null ? token : new Object();
    }

    /**
     * Queues a held/dropped item's glow outline for the {@link #drainBodyOutlines()} pass. Called from
     * {@code ItemRendererMixin} at the draw of each glowing {@code ItemFeatureRenderer.Submit} node (3rd-person held
     * items, dropped item entities, item frames, anything routed through {@code ItemFeatureRenderer}
     * in the framegraph main pass). The glow colour resolves like the entity ring: glowColors first,
     * then glint layer 0, else white. No-op when the item neither glows nor has glow colours.
     *
     * @param heldFirstPerson true for the first-person hand item (the {@code ItemFeatureRenderer.Submit}'s
     *     {@code displayContext.firstPerson()}). Such jobs go to {@link #HELD_FP_OUTLINES} so the world
     *     drain never composites their view-space pose against the world projection.
     */
    public static void queueItemOutline(List<BakedQuad> quads, PoseStack.Pose pose, int light,
            @Nullable CustomGlint.Data glint, boolean glowing, int[] glowColors, float glowSpeed, boolean glowInterp,
            boolean heldFirstPerson) {
        queueItemOutline(quads, pose, light, glint, glowing, glowColors, glowSpeed, glowInterp, heldFirstPerson, null);
    }

    // group: the item the quads are one node of. Nodes of one item ring as one object, where an id each rang the
    // inner node (a trim layer over its piece) against the outer one in specks all over the piece.
    public static void queueItemOutline(List<BakedQuad> quads, PoseStack.Pose pose, int light,
            @Nullable CustomGlint.Data glint, boolean glowing, int[] glowColors, float glowSpeed, boolean glowInterp,
            boolean heldFirstPerson, @Nullable Object group) {
        GlintProfiler.count(Stat.GLOW_JOB);
        if (pose == null || !pose.pose().isFinite()) return;
        if (quads == null || quads.isEmpty()) return;
        if (CustomGlintRenderer.isInShadowPass()) return;   // shadow-pass pose ⇒ detached duplicate ring
        if (!GlintClientConfig.itemOutlines() || beyondOutlineDistance(pose)) return;
        int[] gc = glowColors == null ? NO_COLORS : glowColors;
        if (!glowing && gc.length == 0) return;
        ItemOutlineJob job = new ItemOutlineJob(quads, keep(pose), light,
                resolveOutlineColor(glint, gc, glowSpeed, glowInterp), group);
        (heldFirstPerson ? HELD_FP_OUTLINES : ITEM_OUTLINES).add(job);
    }

    private static final int[] NO_COLORS = new int[0];
    // Shared group key for every glowing entity body + its worn armor, so they all draw into one mask
    // and one composite (O(1) instead of one composite per entity).
    private static final Object ENTITY_GROUP = new Object();
    private static final Object ITEM_GROUP = new Object();
    // Every elytra and cape: off the mask their wearers' bodies draw into, and one mask and composite for all of
    // them. A group each cost a clear, a silhouette pass, a row scan and a composite per wearer. Wearers stay
    // apart by id.
    private static final Object WING_GROUP = new Object();

    // Our own isolated outline targets (never touch vanilla's entity_outline target), all at 1/DOWNSCALE
    // resolution for ~DOWNSCALE² less fill + composite cost. maskTarget holds the single combined
    // mask (shape + per-fragment visibility encoded in alpha, see core/glow_silhouette); ringTarget
    // holds the composed ring before it's bilinear-upscaled onto the main target. Lazily created and
    // resized. The mask target's depth attachment carries real content: GlintPipelines.GLOW_MASK_PIPE
    // LEQUAL-tests and writes it for inter-mob early-Z, and the composite samples it as MaskDepthSampler to
    // thin each source's ring with distance.
    private static TextureTarget maskTarget;
    private static TextureTarget ringTarget;
    // Each pass's row scan for the composite's exterior early-out (CustomGlintRenderer.rowScanGlow), the
    // mask's size so a texel means the same pixel in both.
    private static TextureTarget rowTarget;
    // The mask at a GUI picture's size, see drainGuiFigureOutlines.
    private static TextureTarget guiMaskTarget;
    private static final Vector4fc CLEAR = new Vector4f(0.0f, 0.0f, 0.0f, 0.0f);
    // The FAR depth clear. 26.2 renders reversed-Z (near = 1, far = 0, tests are GREATER_THAN_OR_EQUAL), so
    // far is 0.0, not the 1.0 of earlier versions.
    private static final double CLEAR_DEPTH = 0.0;
    // First-person hand projection matrix (captured by GameRendererMixin at renderItemInHand HEAD).
    // Combined with the live modelview in the FP drain to scissor the held-item composite to its
    // silhouette instead of running it full-screen. Null until first captured.
    private static Matrix4f firstPersonProjection;
    public static void setFirstPersonProjection(Matrix4f m) { firstPersonProjection = m; }
    // The uploaded level projection, bob and nausea included, captured by GameRendererMixin.
    @Nullable private static Matrix4f levelProjection;
    public static void setLevelProjection(Matrix4f m) {
        if (levelProjection == null) levelProjection = new Matrix4f(m);
        else levelProjection.set(m);
    }

    /** Frees the GPU textures backing the glow/chromatic composite targets and drops the handles. Called from
     *  {@link CustomGlintRenderer#clearTextures()} on resource reload, without this they survive every reload
     *  for the process lifetime (the resize path frees old textures internally, but nothing ever closed the
     *  targets outright). They are rebuilt lazily on the next drain. */
    public static void releaseTargets() {
        if (maskTarget != null)      { maskTarget.destroyBuffers();      maskTarget = null; }
        if (ringTarget != null)      { ringTarget.destroyBuffers();      ringTarget = null; }
        if (rowTarget != null)       { rowTarget.destroyBuffers();       rowTarget = null; }
        if (guiMaskTarget != null)   { guiMaskTarget.destroyBuffers();   guiMaskTarget = null; }
        if (chromaticTarget != null) { chromaticTarget.destroyBuffers(); chromaticTarget = null; }
        if (solidDepthTarget != null){ solidDepthTarget.destroyBuffers();solidDepthTarget = null; }
    }

    //region Post-Iris overlay
    // The procedural chromatic glint can't draw in-phase under an active pack, Iris swaps our procedural
    // program for one of its own and the glint goes flat white (the chromatic analog of the GLINT_COLOR
    // white bug, but unfixable by IrisCompat.assignPipeline: no pack program can recreate an oil-slick).
    // So under a pack the chromatic chokepoints queue the model here instead of submitting it, and the
    // queue is re-rendered AFTER Iris finishes the frame (LevelRenderer.render TAIL, via LevelRendererMixin, inside
    // the same camera-view modelview push the glow drain uses) onto an isolated target, then composited
    // back with the GLINT blend. Occlusion is decided in-shader against the committed scene depth
    // (GlintPipelines.CHROMATIC_OVERLAY / core/chromatic_overlay.fsh), so the re-render doesn't need its
    // depth to match Iris's gbuffer exactly. Off the shader path none of this runs, chromatic draws
    // in-phase as normal.

    /** One queued overlay model job: a posed model (worn equipment or an entity body) + its render
     *  {@code state} (re-applied via {@code setupAnim} at drain), the captured overlay RenderType, light,
     *  and the tint {@code color}. For CHROMATIC layers colour is white (0xFFFFFFFF, the palette carries
     *  every colour); for NORMAL layers it's the layer's animated colour, read by the overlay shader's
     *  per-vertex Color. Both drain through the same {@link #drainChromaticOverlays}. */
    @SuppressWarnings("rawtypes")
    private static final class ChromaModelJob {
        final Model model;
        final Object state;
        final PoseStack.Pose pose;
        final RenderType rt;
        final int light;
        final int color;
        /** Wing depth pre-pass RT ({@code CustomGlintRenderer.forWingDepthPrepass}); non-null only for folded
         *  elytra/cape wings. When set, the drain re-renders this same posed model into the isolated target's
         *  depth FIRST so the (LEQUAL) wing colour pass keeps only the nearest wing and the overlapping spine
         *  seam stops doubling. Null for flat armor / entity bodies (they never self-overlap this way). */
        final RenderType depthRt;
        ChromaModelJob(Model model, Object state, PoseStack.Pose pose, RenderType rt, int light, int color,
                       RenderType depthRt) {
            this.model = model; this.state = state; this.pose = pose; this.rt = rt; this.light = light;
            this.color = color; this.depthRt = depthRt;
        }
    }

    /** One queued ITEM overlay job: the item's baked quads, the camera-relative {@code ItemFeatureRenderer.Submit} pose
     *  snapshot (hand-local for the first-person queue), light, the layer to draw, and its per-colour index
     *  + tint colour. The cutout RenderType is resolved per quad at drain time from the quad's own sprite
     *  atlas (item sprites can live on different atlases), so the job carries the glint + layer index, not a
     *  prebuilt RT. The drain branches on {@code CustomGlint.isChromatic}: chromatic → the procedural overlay
     *  RT + white; normal → {@code forItemGlintOverlayNormal(glint, layerIdx, colorIdx, atlas)} + {@code color}. */
    private static final class ChromaItemJob {
        final List<BakedQuad> quads;
        final PoseStack.Pose pose;
        final int light;
        final CustomGlint.Data glint;
        final int layerIdx;
        final int colorIdx;
        final int color;
        // The item's armor trim sprite when this glint is the piece's own: it stays off the trim. Null otherwise.
        // A job with no glint writes the quads' depth alone (queueItemOverlayDepth).
        @Nullable final TextureAtlasSprite trim;
        ChromaItemJob(List<BakedQuad> quads, PoseStack.Pose pose, int light, CustomGlint.Data glint,
                      int layerIdx, int colorIdx, int color, @Nullable TextureAtlasSprite trim) {
            this.quads = quads; this.pose = pose; this.light = light; this.glint = glint; this.layerIdx = layerIdx;
            this.colorIdx = colorIdx; this.color = color; this.trim = trim;
        }
    }

    private static final List<ChromaModelJob> CHROMA_MODELS = new ArrayList<>();
    // First-person held chromatic special MODELS (shield), hand-local pose; drained only at the hand point.
    private static final List<ChromaModelJob> HELD_FP_CHROMA_MODELS = new ArrayList<>();
    private static final List<ChromaItemJob> CHROMA_ITEMS = new ArrayList<>();
    /** First-person held chromatic items, kept OUT of {@link #CHROMA_ITEMS} for the same reason as
     *  {@link #HELD_FP_OUTLINES}: their pose is hand-local, so the world drain would project it against the
     *  world matrix and the slick would float off the item. Drained only by the hand-projection drain
     *  ({@code GameRendererMixin} renderItemInHand RETURN, under a pack). */
    private static final List<ChromaItemJob> HELD_FP_CHROMA_ITEMS = new ArrayList<>();
    private static TextureTarget chromaticTarget;
    // The overlay drain's depth pre-pass types in first-use order. Kept between drains: a set per drain with a
    // node per job was garbage every frame a pack drew glinted items.
    private static final Set<RenderType> OVERLAY_PREPASS_TYPES = new LinkedHashSet<>();

    // Queues a chromatic model (worn equipment or entity body) for the post-Iris overlay drain. Called from
    // the chromatic chokepoints (EquipmentLayerRendererMixin, submitEntityGlint) only when a shader
    // pack is active. rt is the CustomGlintRenderer.forXxxGlintOverlay RenderType.
    @SuppressWarnings("rawtypes")
    public static void queueChromaticModel(Model model, Object state, PoseStack.Pose pose, RenderType rt, int light,
                                           boolean heldFirstPerson) {
        queueGlintOverlayModel(model, state, pose, rt, light, 0xFFFFFFFF, heldFirstPerson, null);
    }

    // As queueChromaticModel(Model, Object, PoseStack.Pose, RenderType, int, boolean) but with a
    // wing depth pre-pass RT (folded elytra/cape) so the drain de-doubles the overlapping spine seam.
    @SuppressWarnings("rawtypes")
    public static void queueChromaticModel(Model model, Object state, PoseStack.Pose pose, RenderType rt, int light,
                                           boolean heldFirstPerson, RenderType depthRt) {
        queueGlintOverlayModel(model, state, pose, rt, light, 0xFFFFFFFF, heldFirstPerson, depthRt);
    }

    // Queues a chromatic flat/quad item (held or dropped) for the post-Iris overlay drain. Called from
    // ItemRendererMixin only when a shader pack is active. heldFirstPerson routes the
    // first-person hand item to the hand-projection drain instead of the world drain.
    public static void queueChromaticItem(List<BakedQuad> quads, PoseStack.Pose pose, CustomGlint.Data glint,
                                          int layerIdx, int light, boolean heldFirstPerson) {
        // Chromatic: colorIdx/color are unused at drain (the drain resolves the procedural RT + white).
        queueGlintOverlayItem(quads, pose, glint, layerIdx, 0, 0xFFFFFFFF, light, heldFirstPerson);
    }

    // Under a pack a NORMAL glint layer can't draw in-phase (Iris → opaque gbuffer program → SOLID glint),
    // so the submit chokepoints queue it here instead, exactly like chromatic. Same queues + same drain; the
    // only difference is the tint colour (the layer's animated colour vs chromatic's white) and, for items,
    // which overlay RT the drain resolves. See GlintPipelines.GLINT_OVERLAY / core/glint_overlay.{vsh,fsh}.

    // Queues a normal-glint model (worn equipment or entity body) for the post-Iris overlay drain. rt
    // is a CustomGlintRenderer.forXxxGlintOverlayNormal RenderType; color is the layer's
    // animated colour, drawn onto the model's vertices by the overlay shader.
    public static void queueGlintOverlayModel(Model model, Object state, PoseStack.Pose pose, RenderType rt, int light,
                                              int color, boolean heldFirstPerson) {
        queueGlintOverlayModel(model, state, pose, rt, light, color, heldFirstPerson, null);
    }

    // As above but with a wing depth pre-pass RT (non-null only for folded elytra/cape wings): the drain
    // re-renders the same posed model into the isolated depth first so the LEQUAL wing colour pass keeps only
    // the nearest wing per pixel, collapsing the additive spine seam.
    @SuppressWarnings("rawtypes")
    public static void queueGlintOverlayModel(Model model, Object state, PoseStack.Pose pose, RenderType rt, int light,
                                              int color, boolean heldFirstPerson, RenderType depthRt) {
        if (pose == null || !pose.pose().isFinite()) return;
        if (model == null || state == null || rt == null) return;
        if (CustomGlintRenderer.isInShadowPass()) return;   // shadow-pass pose ⇒ detached duplicate overlay
        GlintProfiler.count(Stat.CHROMA_JOB);
        ChromaModelJob job = new ChromaModelJob(model, state, keep(pose), rt, light, color, depthRt);
        (heldFirstPerson ? HELD_FP_CHROMA_MODELS : CHROMA_MODELS).add(job);
    }

    // Queues a normal-glint flat/quad item (held, dropped, or a block-model entity layer) for the post-Iris
    // overlay drain. The drain resolves forItemGlintOverlayNormal(glint, layerIdx, colorIdx, atlas)
    // per quad and tints it with color.
    public static void queueGlintOverlayItem(List<BakedQuad> quads, PoseStack.Pose pose, CustomGlint.Data glint,
                                             int layerIdx, int colorIdx, int color, int light, boolean heldFirstPerson) {
        queueGlintOverlayItem(quads, pose, glint, layerIdx, colorIdx, color, light, heldFirstPerson, null);
    }

    // The depth of an item's quads with no glint drawn on them, for a piece whose trim has a glint and which has
    // none of its own. The trim's glint tests against the item's own nearest faces (the wing pipelines, see the
    // drain); with only the trim's quads in that depth, the trim on the far side of a held piece showed through it.
    public static void queueItemOverlayDepth(List<BakedQuad> quads, PoseStack.Pose pose, boolean heldFirstPerson) {
        if (pose == null || !pose.pose().isFinite() || quads == null || quads.isEmpty()) return;
        if (CustomGlintRenderer.isInShadowPass()) return;
        (heldFirstPerson ? HELD_FP_CHROMA_ITEMS : CHROMA_ITEMS)
                .add(new ChromaItemJob(quads, keep(pose), 0, null, 0, 0, 0, null));
    }

    // trim: the item's armor trim sprite, for the piece's own glint, which then skips the trim's quads and texels.
    public static void queueGlintOverlayItem(List<BakedQuad> quads, PoseStack.Pose pose, CustomGlint.Data glint,
                                             int layerIdx, int colorIdx, int color, int light, boolean heldFirstPerson,
                                             @Nullable TextureAtlasSprite trim) {
        if (pose == null || !pose.pose().isFinite()) return;
        if (quads == null || quads.isEmpty() || glint == null) return;
        if (CustomGlintRenderer.isInShadowPass()) return;   // shadow-pass pose ⇒ detached duplicate overlay
        GlintProfiler.count(Stat.CHROMA_JOB);
        ChromaItemJob job = new ChromaItemJob(quads, keep(pose), light, glint, layerIdx, colorIdx, color, trim);
        (heldFirstPerson ? HELD_FP_CHROMA_ITEMS : CHROMA_ITEMS).add(job);
    }

    /**
     * Re-renders the queued chromatic models + items AFTER Iris has finished the frame, onto an isolated
     * full-res target, then composites the result onto the main target. The world drain
     * ({@code firstPerson == false}, {@code LevelRendererMixin} LevelRenderer.render TAIL) draws worn equipment,
     * entity bodies, and 3rd-person/dropped items, inside the camera-view modelview push. The hand drain
     * ({@code firstPerson == true}, {@code GameRendererMixin} renderItemInHand RETURN) draws only the
     * first-person held item(s), with the hand projection + bob modelview in place. Always clears the
     * queues it owns.
     */
    public static void drainChromaticOverlays(boolean firstPerson) {
        guarded("drainChromaticOverlays", Stat.CHROMA_DRAIN, Stat.GPU_CHROMA_DRAIN, () -> drainChromaticOverlaysUnguarded(firstPerson));
    }

    private static void drainChromaticOverlaysUnguarded(boolean firstPerson) {
        List<ChromaModelJob> modelJobs = firstPerson ? HELD_FP_CHROMA_MODELS : CHROMA_MODELS;
        List<ChromaItemJob> itemJobs = firstPerson ? HELD_FP_CHROMA_ITEMS : CHROMA_ITEMS;
        if (modelJobs.isEmpty() && itemJobs.isEmpty()) return;
        Minecraft mc = Minecraft.getInstance();
        RenderTarget main = mc.gameRenderer.mainRenderTarget();
        if (main == null) { modelJobs.clear(); itemJobs.clear(); return; }
        int w = Math.max(1, main.width), h = Math.max(1, main.height);
        if (chromaticTarget == null) {
            chromaticTarget = new TextureTarget("customglint chromatic overlay", w, h, true, GpuFormat.RGBA8_UNORM);
        } else if (chromaticTarget.width != w || chromaticTarget.height != h) {
            chromaticTarget.resize(w, h);
        }
        // The overlay shader samples the committed scene depth for its per-fragment occlusion test.
        CustomGlintRenderer.bindSceneDepth(main.getDepthTextureView());
        try {
            RenderSystem.outputColorTextureOverride = chromaticTarget.getColorTextureView();
            RenderSystem.outputDepthTextureOverride = chromaticTarget.getDepthTextureView();
            GlintBatch bs = CustomGlintRenderer.overlayBatch();
            // Wing depth pre-pass RTs (folded elytra/cape): flushed BEFORE the colour RTs so the isolated depth holds
            // the nearest wing before any wing colour LEQUAL-tests against it. Colour is a GLINT-blend no-op.
            Set<RenderType> prepass = OVERLAY_PREPASS_TYPES;
            prepass.clear();
            // One scratch PoseStack reused across every job: each iteration fully overwrites last() before
            // rendering synchronously (the model/part renderers push/pop balanced and don't retain it), so a
            // fresh allocation per job is pure churn in this per-frame drain.
            PoseStack scratch = scratchPose();
            for (ChromaModelJob job : modelJobs) {
                scratch.last().set(job.pose);
                setupAnim(job.model, job.state);
                // Wing depth pre-pass reuses this iteration's pose/setupAnim (same posed model): prime the
                // isolated depth with the nearest wing so the seam where the two folded wings overlap stops
                // additively doubling. Null for flat armor / entity bodies.
                if (job.depthRt != null) {
                    job.model.renderToBuffer(scratch, bs.getBuffer(job.depthRt), job.light, OverlayTexture.NO_OVERLAY, job.color);
                    prepass.add(job.depthRt);
                }
                // job.color is white for chromatic (palette carries the colours) and the layer's animated
                // colour for a normal-glint overlay (read by core/glint_overlay.fsh's per-vertex Color).
                job.model.renderToBuffer(scratch, bs.getBuffer(job.rt), job.light, OverlayTexture.NO_OVERLAY, job.color);
            }
            // Reused across jobs: overlay coord is constant; colour + light are set per job below.
            QuadInstance qi = SCRATCH_QUAD;
            qi.setOverlayCoords(OverlayTexture.NO_OVERLAY);
            // An item's layers and colours queue one job each, back to back, with the same quads and pose. Its depth
            // pre-pass is written for the first of them only: each of the others wrote the same depth again.
            List<BakedQuad> prepassedQuads = null;
            PoseStack.Pose prepassedPose = null;
            for (ChromaItemJob job : itemJobs) {
                boolean depthOnly = job.glint == null;
                boolean chroma = !depthOnly && CustomGlint.isChromatic(job.glint.layers()[job.layerIdx]);
                qi.setLightCoords(job.light);
                qi.setColor(chroma ? 0xFFFFFFFF : job.color);
                boolean prepassed = job.quads == prepassedQuads && prepassedPose != null
                        && job.pose.pose().equals(prepassedPose.pose());
                prepassedQuads = job.quads;
                prepassedPose = job.pose;
                // Resolve the cutout RT per quad from its OWN sprite atlas (mirrors accumulateItemGlowMask):
                // a fixed atlas samples the wrong texels and the glint fills the whole quad or vanishes.
                // An item's quads nearly always share one atlas, so its two buffers are looked up once per atlas
                // change rather than per quad.
                // The depth pre-pass first and the colour after it, each over all the quads: a quad written to
                // one and then the other switched the batch's writer per quad, and a type that is cut in on has
                // the rest of its vertices copied (GlintBatch.joined).
                for (int pass = prepassed ? 1 : 0; pass < 2; pass++) {
                    boolean depthPass = pass == 0;
                    if (!depthPass && depthOnly) break;
                    Identifier lastAtlas = null;
                    TextureAtlasSprite lastSprite = null;
                    VertexConsumer vc = null;
                    for (BakedQuad quad : job.quads) {
                        TextureAtlasSprite sprite = quad.materialInfo().sprite();
                        if (job.trim != null && CustomGlintRenderer.isItemTrimSprite(sprite)) continue;
                        Identifier atlas = sprite.atlasLocation();
                        // A glint kept off the trim is masked per sprite, see CustomGlintRenderer.itemTrimMask.
                        if (atlas != lastAtlas || job.trim != null && sprite != lastSprite) {
                            lastAtlas = atlas;
                            lastSprite = sprite;
                            if (depthPass) {
                                // Depth pre-pass of the item's own quads, like the wings: a 3D item (a backpack) must
                                // hide its own far faces. Iris draws the held item with a squashed hand depth, so the
                                // scene-depth test can't, and the colour pass (wing pipeline, LEQUAL) keeps only the
                                // nearest face per pixel.
                                RenderType depthRt = CustomGlintRenderer.forWingDepthPrepass(atlas);
                                vc = bs.getBuffer(depthRt);
                                prepass.add(depthRt);
                            } else {
                                GlintPipelines.TrimMask offTrim = job.trim == null ? null
                                        : CustomGlintRenderer.itemTrimMask(job.trim, sprite, false);
                                RenderType rt = chroma
                                        ? CustomGlintRenderer.forItemGlintOverlay(job.glint, job.layerIdx, atlas, offTrim)
                                        : CustomGlintRenderer.forItemGlintOverlayNormal(job.glint, job.layerIdx,
                                                job.colorIdx, atlas, offTrim);
                                vc = rt == null ? null : bs.getBuffer(rt);
                            }
                        }
                        if (vc != null) vc.putBakedQuad(job.pose, quad, qi);
                    }
                }
            }
            // Depth first (writes the nearest wing or item face into the isolated depth), then colour (wing and
            // item passes LEQUAL-test against it; other part RTs keep ALWAYS and ignore it).
            // Fresh target each frame, cleared by the pass these draws open on it: colour to 0 so the GLINT-blend
            // composite adds only the slick; depth to far so the wing depth pre-pass (WING_DEPTH, LEQUAL + write)
            // accumulates the nearest wing from a clean slate and the wing colour pass (now LEQUAL) tests against it.
            bs.flushClearing(chromaticTarget, CLEAR, CLEAR_DEPTH, prepass);
        } finally {
            CustomGlintRenderer.overlayBatch().discard(); // a job that threw leaves its vertices staged
            OVERLAY_PREPASS_TYPES.clear();
            RenderSystem.outputColorTextureOverride = null;
            RenderSystem.outputDepthTextureOverride = null;
            modelJobs.clear();
            itemJobs.clear();
        }
        CustomGlintRenderer.compositeChromatic(chromaticTarget.getColorTextureView(), main.getColorTextureView());
    }
    //endregion

    /**
     * Drains the per-frame body-outline queue using the isolated silhouette-target pipeline (the 26.1
     * replacement for the dead-end per-pixel-depth stencil band ring the 1.20.1/1.21.1 builds used).
     * Called from {@code RenderLevelStageEvent.AfterWeather} off the shader path, or {@code
     * LevelRendererMixin} (LevelRenderer.render TAIL) under an active Iris pack
     * (all solid bodies committed to depth, no open render pass).
     *
     * Per entity, ONE un-dilated silhouette render into {@code maskTarget}, marking its whole outer
     * shape. core/glow_silhouette decides occlusion per-fragment by sampling the full-res scene
     * depth and encodes shape + visibility + distance thickness into alpha (replacing the earlier separate
     * full-shape + visible passes and the depth-downsample pass). The composite then rings a pixel only
     * when it is OUTSIDE the full shape (so internal gap edges from occluders like leaves are never traced)
     * AND has a VISIBLE neighbour (so occluded outer edges stay hidden). Thickness is a 2D screen-space
     * dilation in the composite (no depth band, no flicker).
     *
     * Always clears the queue, on early return AND on a mid-drain exception (the group loop is wrapped
     * in try/finally), so a frame that queued but never finished draining can't leak into the next.
     *
     * TRIED (session 7, made it WORSE, do not re-add to the OLD stencil-ring path): clearMainStencil()
     * at this drain point. clearStencilTexture is raw GL that binds the scratch drawFbo then framebuffer 0
     * mid-framegraph-pass; doing it between endBatch and the draws corrupted the render. (Moot for this
     * path, it uses no main-target stencil.)
     */
    public static void drainBodyOutlines() {
        drainBodyOutlines(true);
    }

    /**
     * @param allowScissor true for the level-pass drain (world projection, distance-thinned rings). False for
     *     the first-person hand drain, whose item pose is in view space, so it scissors with the hand
     *     projection and keeps the full ring width.
     */
    public static void drainBodyOutlines(boolean allowScissor) {
        guarded("drainBodyOutlines", allowScissor ? Stat.GLOW_DRAIN_WORLD : Stat.GLOW_DRAIN_FP,
                allowScissor ? Stat.GPU_GLOW_DRAIN_WORLD : Stat.GPU_GLOW_DRAIN_FP,
                () -> drainBodyOutlinesUnguarded(allowScissor, null, null, null));
    }

    /**
     * The drain for a mob drawn into a GUI picture (the inventory's player, a guide page's mob), called by
     * {@code PictureInPictureRendererMixin} once the picture's features have drawn. The level drains have long
     * run by then and a picture's body, armor and held items queue the same way a world mob's do, so without this
     * they sat in the queues until the next frame cleared them. The rings go onto the picture's own texture,
     * tested against its own depth, and the picture's output override is put back for what vanilla does after.
     */
    public static void drainGuiFigureOutlines(Matrix4f projection) {
        GpuTextureView color = RenderSystem.outputColorTextureOverride;
        GpuTextureView depth = RenderSystem.outputDepthTextureOverride;
        if (color == null || depth == null) return;
        try {
            guarded("drainGuiFigureOutlines", Stat.GLOW_DRAIN_GUI, Stat.GPU_GLOW_DRAIN_GUI,
                    () -> drainBodyOutlinesUnguarded(true, color, depth, projection));
        } finally {
            RenderSystem.outputColorTextureOverride = color;
            RenderSystem.outputDepthTextureOverride = depth;
        }
    }

    // guiColor and guiDepth: the picture a GUI figure is drawn into, null for the level and hand drains.
    // guiProjection: the picture's own projection, for its pass rects.
    private static void drainBodyOutlinesUnguarded(boolean allowScissor, @Nullable GpuTextureView guiColor,
                                                   @Nullable GpuTextureView guiDepth,
                                                   @Nullable Matrix4f guiProjection) {
        boolean gui = guiColor != null && guiDepth != null;
        boolean hasBodyGlow = allowScissor && CustomGlintRenderer.hasBodyGlow();
        // World drain (allowScissor) composites dropped/3rd-person items + worn armor; the hand drain
        // composites the first-person held item(s) only, their hand-local pose can't be projected with
        // the world matrix. Quad items, special 3D models (shields), and parts (tridents) each split into
        // a world queue and a hand-only queue.
        List<ItemOutlineJob> itemJobs = allowScissor ? ITEM_OUTLINES : HELD_FP_OUTLINES;
        List<ModelOutlineJob> modelJobs = allowScissor ? MODEL_OUTLINES : HELD_FP_MODEL_OUTLINES;
        if (itemJobs.isEmpty() && modelJobs.isEmpty() && !hasBodyGlow) return;
        Minecraft mc = Minecraft.getInstance();
        RenderTarget main = mc.gameRenderer.mainRenderTarget();
        if (main == null) { clearBodyOutlineQueue(); return; }
        // Outline resolution divisor: the client config's outlineRenderScale (1 = full res; higher = softer
        // outline, less GPU fill, the weak-GPU lever). Read fresh each drain so the in-game config screen and
        // on-disk edits apply live (the targets resize on the next frame). DOWNSCALE=1 keeps the silhouette at
        // the SAME res as the scene depth it tests against, so the occlusion epsilon stays tight.
        // A picture is small and its ring has to be crisp beside the GUI, so it is never scaled down.
        final int DOWNSCALE = gui ? 1 : GlintClientConfig.outlineRenderScale();
        GpuTextureView outColor = gui ? guiColor : main.getColorTextureView();
        GpuTextureView outDepth = gui ? guiDepth : main.getDepthTextureView();
        int outW = gui ? guiColor.getWidth(0) : main.width, outH = gui ? guiColor.getHeight(0) : main.height;
        int w = Math.max(1, outW / DOWNSCALE), h = Math.max(1, outH / DOWNSCALE);
        // Pictures get a mask of their own: sharing the level's would resize it twice a frame.
        TextureTarget mask = gui ? guiMaskTarget : maskTarget;
        if (mask == null) {
            mask = new TextureTarget(gui ? "customglint gui glow mask" : "customglint glow mask", w, h, true,
                    GpuFormat.RGBA8_UNORM);
        } else if (mask.width != w || mask.height != h) {
            mask.resize(w, h);
        }
        if (gui) guiMaskTarget = mask;
        else maskTarget = mask;
        // ringTarget (composed ring, colour only), only needed when DOWNSCALE>1, where the ring is
        // composed at reduced res then bilinear-upscaled onto main. At DOWNSCALE=1 that upscale is a 1:1
        // copy (pure waste), so we composite straight onto the main target and skip the ring buffer + the
        // upscale pass + its clear entirely.
        if (DOWNSCALE != 1) {
            if (ringTarget == null) {
                ringTarget = new TextureTarget("customglint glow ring", w, h, false, GpuFormat.RGBA8_UNORM);
            } else if (ringTarget.width != w || ringTarget.height != h) {
                ringTarget.resize(w, h);
            }
        }
        // No row scan for a picture: one small pass, and the row target stays the level mask's size.
        if (!gui) {
            if (rowTarget == null) {
                rowTarget = new TextureTarget("customglint glow row scan", w, h, false, GpuFormat.RGBA8_UNORM);
            } else if (rowTarget.width != w || rowTarget.height != h) {
                rowTarget.resize(w, h);
            }
        }
        // Expose the live full-res scene depth to the mask shader (sampled per-fragment for occlusion,
        // replaces the old separate downsample pass).
        CustomGlintRenderer.bindSceneDepth(outDepth);

        // GROUPING. Each group draws into its own cleared mask and composites alone. The per-object id already
        // keeps objects apart within a group, so groups only split where the ring must differ: an ownGroup job
        // (elytra / cape) rings alone so the wearer's nearer body can't eat the wings and the seam still rings.
        Map<Object, Group> groups = new LinkedHashMap<>();
        for (ModelOutlineJob j : modelJobs) {
            Object key = j.ownGroup ? WING_GROUP : j.entityBound ? ENTITY_GROUP : ITEM_GROUP;
            groups.computeIfAbsent(key, k -> new Group()).models.add(j);
        }
        for (ItemOutlineJob j : itemJobs) groups.computeIfAbsent(ITEM_GROUP, k -> new Group()).items.add(j);
        // Entity bodies are captured in-phase (ModelFeatureRendererMixin → CustomGlintRenderer.fanBodyGlow),
        // not as jobs, ensure the shared entity group is processed so its silhouette buffer gets flushed,
        // even for a lone glowing mob with no worn armor.
        if (hasBodyGlow) groups.computeIfAbsent(ENTITY_GROUP, k -> new Group());
        Group entityGroup = groups.get(ENTITY_GROUP);
        try {

        // The matrix the mask draws project with, so the pass rects land on the silhouettes. The camera's own
        // projection leaves out bob and nausea, so it is only the fallback. On the hand drain bob rides the
        // modelview. Null before the hand projection is first captured: the hand pass then runs full screen.
        Matrix4f mvp;
        if (gui) {
            // A pass over the whole picture ran the full kernel on all of it, twice a figure (body and armor, then
            // the held item). Null is still that.
            mvp = guiProjection != null
                    ? new Matrix4f(guiProjection).mul(RenderSystem.getModelViewMatrixCopy())
                    : null;
        } else if (allowScissor) {
            Camera camera = mc.gameRenderer.mainCamera();
            mvp = levelProjection != null
                    ? new Matrix4f(levelProjection).mul(camera.getViewRotationMatrix(new Matrix4f()))
                    : camera.getViewRotationProjectionMatrix(new Matrix4f());
        } else {
            mvp = firstPersonProjection != null
                    ? new Matrix4f(firstPersonProjection).mul(RenderSystem.getModelViewMatrixCopy())
                    : null;
        }
        int itemCat = allowScissor ? CustomGlintRenderer.CAT_ITEM : CustomGlintRenderer.CAT_HELD_FP;

        // One scratch PoseStack reused across every group's model jobs: each iteration overwrites last()
        // before the accumulate call renders it synchronously (it doesn't retain the PoseStack).
        PoseStack scratch = scratchPose();
        for (Group g : groups.values()) {
            boolean isEntityGroup = g == entityGroup;
            // Staging is CPU only (nothing draws until the flush), so the passes are sized before the clear.
            List<OutlineObject> objects = GROUP_OBJECTS;
            objects.clear();
            // Worn equipment + special-renderer 3D items: re-pose via setupAnim like the body so multiple
            // wearers don't share a stale pose.
            for (ModelOutlineJob job : g.models) {
                scratch.last().set(job.pose);
                setupAnim(job.model, job.state);
                // Worn armor merges with its wearer's body + other pieces (identity = the entity render
                // state, category ARMOR); a special-renderer item's sub-models merge with each other
                // (identity = its submit-token group, category ITEM). Shared id ⇒ no doubled ring on overlap.
                int cat = job.entityBound ? CustomGlintRenderer.CAT_ARMOR : itemCat;
                int glowKey = job.entityBound
                        ? CustomGlintRenderer.glowKeyFor(job.state, cat)
                        : CustomGlintRenderer.glowKeyFor(job.group, cat);
                CustomGlintRenderer.resetGlowMaskBox();
                CustomGlintRenderer.accumulateGlowMask(scratch, job.model,
                        CustomGlintRenderer.glowMaskRT(job.texture), job.light, job.color, glowKey);
                addObject(objects, CustomGlintRenderer.glowMaskBox(), cat, glowKey >>> 8);
            }
            // Quad items: re-emit per sprite atlas; no setupAnim, item quads are self-contained.
            for (ItemOutlineJob job : g.items) {
                int glowKey = job.group != null ? CustomGlintRenderer.glowKeyFor(job.group, itemCat)
                        : CustomGlintRenderer.nextGlowKey(itemCat);
                CustomGlintRenderer.resetGlowMaskBox();
                CustomGlintRenderer.accumulateItemGlowMask(job.pose, job.quads, job.light, job.color, glowKey);
                addObject(objects, CustomGlintRenderer.glowMaskBox(), itemCat, glowKey >>> 8);
            }
            boolean flushBodies = isEntityGroup && hasBodyGlow;
            if (flushBodies) {
                List<float[]> boxes = CustomGlintRenderer.bodyGlowBoxes();
                for (int i = 0; i < boxes.size(); i++) {
                    float[] b = boxes.get(i);
                    addObject(objects, b[0] <= b[3] ? b : null, CustomGlintRenderer.CAT_ENTITY,
                            CustomGlintRenderer.bodyGlowObject(i));
                }
            }

            List<OutlinePass> passes = planPasses(objects, mvp, allowScissor && !gui, DOWNSCALE, outW, outH);
            if (passes.isEmpty()) {
                CustomGlintRenderer.discardGlowMask();
                if (flushBodies) CustomGlintRenderer.discardBodyGlow();
                continue;
            }
            int[] movedIds = assignMaskIds();

            // Clear where this group's composites READ: each pass samples ±search texels past its rect, and a
            // leftover silhouette from an earlier group in that margin rings as an axis-aligned box. The group's
            // own geometry lies inside its pass rects, so it always lands on cleared texels.
            // One clear of the whole mask, by the pass the silhouettes open on it. It was a clear per pass rect,
            // each its own framebuffer bind.
            // No region clear without a depth attachment, so the ring target clears whole. That also covers the
            // upscale's bilinear tap one texel past each pass rect.
            if (DOWNSCALE != 1) {
                RenderSystem.getDevice().createCommandEncoder().clearColorTexture(ringTarget.getColorTexture(), CLEAR);
            }

            try {
                // Group's combined mask (shape + visibility in alpha) → mask target: one draw per texture.
                // In-phase entity-body silhouettes (vanilla-parity capture) draw into the SAME mask, so
                // body + worn armor compose as one ring.
                RenderSystem.outputColorTextureOverride = mask.getColorTextureView();
                RenderSystem.outputDepthTextureOverride = mask.getDepthTextureView();
                CustomGlintRenderer.flushGlowMask(mask, CLEAR, CLEAR_DEPTH, flushBodies, movedIds);
            } finally {
                RenderSystem.outputColorTextureOverride = null;
                RenderSystem.outputDepthTextureOverride = null;
            }

            var maskV = mask.getColorTextureView();
            var maskD = mask.getDepthTextureView();
            if (DOWNSCALE == 1) {
                // Full-res: composite the ring straight onto the main target, no ring buffer + upscale.
                compositePasses(passes, maskV, maskD, outColor, w, h, !gui);
            } else {
                var ringV = ringTarget.getColorTextureView();
                compositePasses(passes, maskV, maskD, ringV, w, h, true);
                int upscaleQuery = GlintGpuTimer.begin();
                try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder()
                        .createRenderPass(() -> "customglint glow upscale", main.getColorTextureView(), Optional.empty())) {
                    for (OutlinePass p : passes) CustomGlintRenderer.drawGlowUpscale(pass, ringV, p.screen());
                }
                GlintGpuTimer.end(upscaleQuery, Stat.GPU_GLOW_COMPOSITE);
            }
        }
        } finally {
            // Clear only the queues this drain owned, the world drain must NOT wipe the hand-only queues
            // (queued during the framegraph under Iris, drained later at the hand point). In a finally so a
            // mid-drain exception can't leave stale jobs/buffers for the next frame.
            itemJobs.clear();
            modelJobs.clear();
            CustomGlintRenderer.resetBodyGlow();
        }
    }

    private static final int MAX_CLUSTERS = 16;
    private static final int MAX_CLUSTER_INPUT = 64; // above this, the O(n²) merge isn't worth it
    // Mask texels past a pass's widest ring: rounding plus the edge feather. Also the least gap between
    // disjoint passes, so a ring never crosses a seam.
    private static final int SCISSOR_SLACK = 5;
    // Any value below the real near plane (0.05) is correct: the GPU clips nearer geometry anyway, so clipping
    // the box here only widens the rect.
    private static final float NEAR_W = 0.01f;

    private record OutlineObject(float[] box, int category, int object) {}

    // One group's objects at a time; planPasses reads the list before the next group fills it.
    private static final List<OutlineObject> GROUP_OBJECTS = new ArrayList<>();
    // The passes of the group being composited that take no row scan.
    private static final List<OutlinePass> PLAIN_PASSES = new ArrayList<>();

    // A group's composites in one render pass on the output. A pass with a row scan keeps its own two passes: its
    // scan has to be written before its composite reads it, and the one row target serves every pass in turn.
    private static void compositePasses(List<OutlinePass> passes, GpuTextureView maskV, GpuTextureView maskD,
                                        GpuTextureView out, int w, int h, boolean rows) {
        List<OutlinePass> plain = PLAIN_PASSES;
        plain.clear();
        for (OutlinePass p : passes) {
            GpuTextureView rowV = rows ? rowScan(p, maskV, w, h) : null;
            if (rowV != null) CustomGlintRenderer.compositeGlowOutline(maskV, maskD, out, p.target(), p.search(), rowV);
            else plain.add(p);
        }
        if (plain.isEmpty()) return;
        int query = GlintGpuTimer.begin();
        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder()
                .createRenderPass(() -> "customglint glow outline composite", out, Optional.empty())) {
            for (OutlinePass p : plain) CustomGlintRenderer.drawGlowComposite(pass, maskV, maskD, p.target(), p.search());
        }
        GlintGpuTimer.end(query, Stat.GPU_GLOW_COMPOSITE);
        plain.clear();
    }

    // screen in main-target pixels, target the same rect in mask/ring texels, both {x,y,w,h} bottom-left
    // origin and both null for a full-screen pass. search in mask texels.
    private record OutlinePass(@Nullable int[] screen, @Nullable int[] target, int search) {
        boolean fullScreen() { return target == null; }
    }

    // Estimates, not measured. Below this radius an empty pixel's full kernel is about as cheap as the row
    // scan, and below this area the extra pass likely costs more than the taps it saves.
    private static final int ROW_SCAN_MIN_RADIUS = 3;
    private static final int ROW_SCAN_MIN_AREA = 64 * 64;

    // Runs this pass's row scan and returns its view for the composite, or null when the pass is too small or
    // too thin to gain from it. Run right before its own composite: a later pass's scan rewrites rows near it
    // with a different radius.
    @Nullable
    private static GpuTextureView rowScan(OutlinePass p, GpuTextureView maskV, int w, int h) {
        if (rowTarget == null || p.search() < ROW_SCAN_MIN_RADIUS) return null;
        int[] scissor = null;
        if (!p.fullScreen()) {
            int[] t = p.target();
            if (t[2] * t[3] < ROW_SCAN_MIN_AREA) return null;
            int y0 = Math.max(0, t[1] - p.search());
            int y1 = Math.min(h, t[1] + t[3] + p.search());
            if (y1 <= y0) return null;
            scissor = new int[]{t[0], y0, t[2], y1 - y0};
        }
        var rowV = rowTarget.getColorTextureView();
        CustomGlintRenderer.rowScanGlow(maskV, rowV, scissor, p.search());
        return rowV;
    }

    private static void addObject(List<OutlineObject> objects, @Nullable float[] box, int category, int object) {
        if (box != null) objects.add(new OutlineObject(box, category, object));
    }

    // The padded rect of each object planPasses last sized, {x0, y0, x1, y1, object} each, for assignMaskIds.
    private static int[] objectRects = new int[5 * 64];
    private static int objectRectCount;
    // By object number: the id an object moves to (0 keeps the one written), and the id it ends up with.
    private static int[] movedMaskIds = new int[64], chosenMaskIds = new int[64];
    private static final int[] MASK_ID_OWNER = new int[32];

    /**
     * The mask has 31 object ids and the running one wraps, so past 31 glowing things in a group two of them
     * carry the same id, and the composite draws no ring between two shapes of one id: where they overlapped on
     * screen they ringed as one merged shape. This gives every object an id none of the objects within ring
     * reach of it has, keeping the written one wherever that already holds. As 1.21.1 and 1.20.1 do it.
     *
     * <p>Two objects can only ring against each other where their padded rects overlap: a ring pixel of one lies
     * inside its own box and within the other's reach, and the pad is that reach.
     *
     * @return ids by object number for the objects that have to move, null when none does
     */
    @Nullable
    private static int[] assignMaskIds() {
        int count = objectRectCount;
        int[] rects = objectRects;
        int[] owner = MASK_ID_OWNER;
        Arrays.fill(owner, 0);
        boolean shared = false;
        int highest = 0;
        for (int i = 0; i < count; i++) {
            int object = rects[i * 5 + 4];
            if (object <= 0) return null;
            highest = Math.max(highest, object);
            int id = (object - 1) % 31 + 1;
            if (owner[id] == 0) owner[id] = object;
            else if (owner[id] != object) shared = true;
        }
        if (!shared) return null;
        if (movedMaskIds.length <= highest) {
            movedMaskIds = new int[highest * 2];
            chosenMaskIds = new int[highest * 2];
        }
        int[] moved = movedMaskIds, chosen = chosenMaskIds;
        Arrays.fill(moved, 0);
        Arrays.fill(chosen, 0);
        boolean any = false;
        for (int i = 0; i < count; i++) {
            int object = rects[i * 5 + 4];
            if (chosen[object] != 0) continue;
            int taken = 0;
            for (int a = i; a < count; a++) {
                int ra = a * 5;
                if (rects[ra + 4] != object) continue;
                for (int b = 0; b < count; b++) {
                    int rb = b * 5;
                    int id = chosen[rects[rb + 4]];
                    if (id == 0 || rects[rb + 4] == object) continue;
                    if (rects[ra] < rects[rb + 2] && rects[rb] < rects[ra + 2]
                            && rects[ra + 1] < rects[rb + 3] && rects[rb + 1] < rects[ra + 3]) {
                        taken |= 1 << id;
                    }
                }
            }
            int written = (object - 1) % 31 + 1;
            int free = ~taken & 0xFFFFFFFE;
            // Only an object in reach of 31 others finds none free; it keeps the one it has.
            int id = (taken & 1 << written) == 0 || free == 0 ? written : Integer.numberOfTrailingZeros(free);
            chosen[object] = id;
            if (id != written) {
                moved[object] = id;
                any = true;
            }
        }
        return any ? moved : null;
    }

    // Overlapping rects merge so the passes stay disjoint; each pass keeps the widest radius it took in.
    // With no projection, one full-screen pass.
    private static List<OutlinePass> planPasses(List<OutlineObject> objects, @Nullable Matrix4f mvp,
                                                boolean distanceThinning, int downscale, int mainW, int mainH) {
        List<OutlinePass> passes = new ArrayList<>();
        objectRectCount = 0;
        if (objects.isEmpty()) return passes;
        if (mvp == null) {
            int search = 1;
            for (OutlineObject o : objects) {
                search = Math.max(search, CustomGlintRenderer.glowSearchRadius(o.category(), 0.0f));
            }
            passes.add(new OutlinePass(null, null, search));
            return passes;
        }
        List<int[]> rects = new ArrayList<>(); // {x0, y0, x1, y1, search}, main-target pixels
        for (OutlineObject o : objects) {
            float[] s = projectBoxClipped(o.box(), mvp, mainW, mainH);
            if (s == null) continue;
            int search = CustomGlintRenderer.glowSearchRadius(o.category(), distanceThinning ? s[4] : 0.0f);
            float pad = (search + SCISSOR_SLACK) * downscale;
            int x0 = (int) Math.floor(Math.clamp(s[0] - pad, 0.0f, mainW));
            int y0 = (int) Math.floor(Math.clamp(s[1] - pad, 0.0f, mainH));
            int x1 = (int) Math.ceil(Math.clamp(s[2] + pad, 0.0f, mainW));
            int y1 = (int) Math.ceil(Math.clamp(s[3] + pad, 0.0f, mainH));
            if (x1 <= x0 || y1 <= y0) continue;
            int at = objectRectCount++ * 5;
            if (at == objectRects.length) objectRects = Arrays.copyOf(objectRects, at * 2);
            objectRects[at] = x0;
            objectRects[at + 1] = y0;
            objectRects[at + 2] = x1;
            objectRects[at + 3] = y1;
            objectRects[at + 4] = o.object();
            addMerged(rects, new int[]{x0, y0, x1, y1, search});
        }
        if (rects.isEmpty()) return passes;
        if (rects.size() > MAX_CLUSTER_INPUT) collapse(rects);
        else while (rects.size() > MAX_CLUSTERS) mergeCheapestPair(rects);
        int tw = Math.max(1, mainW / downscale), th = Math.max(1, mainH / downscale);
        for (int[] r : rects) {
            int tx0 = Math.min(r[0] / downscale, tw), ty0 = Math.min(r[1] / downscale, th); // rounded outward
            int tx1 = Math.min((r[2] + downscale - 1) / downscale, tw);
            int ty1 = Math.min((r[3] + downscale - 1) / downscale, th);
            if (tx1 <= tx0 || ty1 <= ty0) continue;
            int[] target = {tx0, ty0, tx1 - tx0, ty1 - ty0};
            // Scaled back from the target rect, so the upscale covers exactly the composed texels.
            int sx0 = tx0 * downscale, sy0 = ty0 * downscale;
            int sx1 = Math.min(tx1 * downscale, mainW), sy1 = Math.min(ty1 * downscale, mainH);
            int[] screen = {sx0, sy0, sx1 - sx0, sy1 - sy0};
            passes.add(new OutlinePass(screen, target, r[4]));
        }
        return passes;
    }

    // Returns {sMinX, sMinY, sMaxX, sMaxY, minW} in bottom-left main-target pixels (the scissor and region
    // clear convention), minW being the least clip w (view-space depth) of the visible part. Null when the
    // box is wholly behind the near plane. The visible part is bounded by the corners in front plus the
    // points where the 12 edges cross NEAR_W.
    // The result is BOX_OUT, good until the next call: planPasses reads it at once, once per object per drain.
    private static final float[] BOX_X = new float[8], BOX_Y = new float[8], BOX_W = new float[8], BOX_OUT = new float[5];
    private static final Vector4f BOX_CORNER = new Vector4f();

    @Nullable
    private static float[] projectBoxClipped(float[] b, Matrix4f mvp, int mainW, int mainH) {
        float[] cx = BOX_X, cy = BOX_Y, cw = BOX_W;
        Vector4f v = BOX_CORNER;
        for (int i = 0; i < 8; i++) {   // the box's 8 corners, bit 0/1/2 picking min or max per axis
            v.set((i & 1) == 0 ? b[0] : b[3], (i & 2) == 0 ? b[1] : b[4], (i & 4) == 0 ? b[2] : b[5], 1.0f).mul(mvp);
            cx[i] = v.x; cy[i] = v.y; cw[i] = v.w;
        }
        float[] out = BOX_OUT;
        out[0] = out[1] = out[4] = Float.POSITIVE_INFINITY;
        out[2] = out[3] = Float.NEGATIVE_INFINITY;
        boolean any = false;
        for (int i = 0; i < 8; i++) {
            if (cw[i] > NEAR_W) {
                addScreenPoint(out, cx[i] / cw[i], cy[i] / cw[i], mainW, mainH);
                out[4] = Math.min(out[4], cw[i]);
                any = true;
            }
            for (int bit = 1; bit < 8; bit <<= 1) {   // edges from corner i to the corner differing in one axis
                if ((i & bit) != 0) continue;
                int j = i | bit;
                if ((cw[i] > NEAR_W) == (cw[j] > NEAR_W)) continue;
                float t = (NEAR_W - cw[i]) / (cw[j] - cw[i]);
                addScreenPoint(out, (cx[i] + t * (cx[j] - cx[i])) / NEAR_W, (cy[i] + t * (cy[j] - cy[i])) / NEAR_W,
                        mainW, mainH);
                out[4] = NEAR_W;
                any = true;
            }
        }
        return any ? out : null;
    }

    private static void addScreenPoint(float[] out, float ndcX, float ndcY, int mainW, int mainH) {
        float px = (ndcX * 0.5f + 0.5f) * mainW;
        float py = (ndcY * 0.5f + 0.5f) * mainH; // bottom-left origin: ndcY -1 → 0, +1 → H
        out[0] = Math.min(out[0], px); out[1] = Math.min(out[1], py);
        out[2] = Math.max(out[2], px); out[3] = Math.max(out[3], py);
    }

    // Adds r to a list of disjoint rects, taking in every one it overlaps, and again as it grows.
    private static void addMerged(List<int[]> rects, int[] r) {
        boolean grew = true;
        while (grew) {
            grew = false;
            for (int i = rects.size() - 1; i >= 0; i--) {
                int[] other = rects.get(i);
                if (!rectsOverlap(r, other)) continue;
                unionInto(r, other);
                rects.remove(i);
                grew = true;
            }
        }
        rects.add(r);
    }

    // Joins the two rects whose union adds the least area, then whatever that union now overlaps.
    private static void mergeCheapestPair(List<int[]> rects) {
        int bestA = 0, bestB = 1;
        long bestAdded = Long.MAX_VALUE;
        for (int i = 0; i < rects.size(); i++) {
            int[] a = rects.get(i);
            for (int j = i + 1; j < rects.size(); j++) {
                int[] b = rects.get(j);
                long union = (long) (Math.max(a[2], b[2]) - Math.min(a[0], b[0]))
                        * (Math.max(a[3], b[3]) - Math.min(a[1], b[1]));
                long added = union - rectArea(a) - rectArea(b);
                if (added < bestAdded) {
                    bestAdded = added;
                    bestA = i;
                    bestB = j;
                }
            }
        }
        int[] joined = rects.remove(bestB);
        unionInto(joined, rects.remove(bestA));
        addMerged(rects, joined);
    }

    private static long rectArea(int[] r) {
        return (long) (r[2] - r[0]) * (r[3] - r[1]);
    }

    private static void collapse(List<int[]> rects) {
        int[] u = rects.get(0);
        for (int i = 1; i < rects.size(); i++) unionInto(u, rects.get(i));
        rects.clear();
        rects.add(u);
    }

    private static boolean rectsOverlap(int[] a, int[] b) {
        return a[0] < b[2] && b[0] < a[2] && a[1] < b[3] && b[1] < a[3];
    }

    private static void unionInto(int[] a, int[] b) {
        a[0] = Math.min(a[0], b[0]);
        a[1] = Math.min(a[1], b[1]);
        a[2] = Math.max(a[2], b[2]);
        a[3] = Math.max(a[3], b[3]);
        a[4] = Math.max(a[4], b[4]);
    }

    static boolean beyondOutlineDistance(PoseStack.Pose pose) {
        if (CustomGlintRenderer.isGuiPicture()) return false; // a picture's pose is in pixels, not blocks
        Matrix4f m = pose.pose();
        double dSq = (double) m.m30() * m.m30() + (double) m.m31() * m.m31() + (double) m.m32() * m.m32();
        return dSq > GlintClientConfig.outlineMaxDistanceSq();
    }

    //region Translucent-layer glint
    // A translucent entity shell (slime outer cube = entity_translucent) goes into the distance-SORTED
    // translucent bucket, and so does our glint (GLINT blend). The two tie in that sort at the same position,
    // so the glint keeps swapping order with the shell and ends up depth-testing against the shell's OWN
    // re-sorted depth → per-frame flicker (opaque layers like sheep wool don't: their solid depth is stable).
    // Fix: DON'T submit the translucent-layer glint into that bucket. Stash it during submit and draw it at
    // AfterWeather, on top of the shell, testing against a depth snapshot taken after every opaque surface (terrain + solid entity
    // bodies) has committed its depth but BEFORE any translucent shell draws. The glint then occlusion-tests
    // against that STABLE opaque depth (the 26.1 analog of the 1.21.1 OPAQUE_DECAL fix), rock-steady. Under a
    // shader pack the overlay path already tests against captured scene depth, so this only runs off a pack.

    @SuppressWarnings("rawtypes")
    private static final class TranslucentLayerJob {
        final EntityModel model;
        final Object state;
        final PoseStack.Pose pose;
        final CustomGlint.Data glint;
        final int light;
        TranslucentLayerJob(EntityModel model, Object state, PoseStack.Pose pose, CustomGlint.Data glint, int light) {
            this.model = model; this.state = state; this.pose = pose; this.glint = glint; this.light = light;
        }
    }

    private static final List<TranslucentLayerJob> TRANSLUCENT_LAYER_GLINTS = new ArrayList<>();
    private static TextureTarget solidDepthTarget;

    /** Render states of entities that submitted a TRANSLUCENT outer shell this frame (slimes). Identity-keyed
     *  (the render state is a pooled scratch object, reused between the body + its layers within a frame; the
     *  map is cleared each frame). Read by {@code LivingEntityRendererMixin} to SKIP the inner-body glint on
     *  such entities: the visible surface is the outer shell, so glinting the hidden inner body too just
     *  doubles it (the "glint reads on the inner cube" report). */
    private static final Map<Object, Boolean> TRANSLUCENT_SHELL_STATES = new IdentityHashMap<>();

    public static void markTranslucentShell(Object state) {
        if (state != null) TRANSLUCENT_SHELL_STATES.put(state, Boolean.TRUE);
    }

    public static boolean hasTranslucentShell(Object state) {
        return state != null && TRANSLUCENT_SHELL_STATES.containsKey(state);
    }

    // True if any translucent-layer glint is stashed this frame (so the AfterOpaqueFeatures snapshot only
    // pays for the opaque-depth snapshot when there's actually a slime-shell glint to draw).
    public static boolean hasTranslucentLayerGlints() { return !TRANSLUCENT_LAYER_GLINTS.isEmpty(); }

    // Stash a translucent entity-layer glint (slime shell, …) for the stable-depth draw in
    // drainTranslucentLayerGlints. Off shader-pack only.
    @SuppressWarnings("rawtypes")
    public static void queueTranslucentLayerGlint(EntityModel model, Object state, PoseStack.Pose pose,
                                                  CustomGlint.Data glint, int light) {
        if (pose == null || !pose.pose().isFinite()) return;
        if (model == null || state == null || glint == null) return;
        if (CustomGlintRenderer.isInShadowPass()) return;
        TRANSLUCENT_LAYER_GLINTS.add(new TranslucentLayerJob(model, state, keep(pose), glint, light));
    }

    // Snapshots the main depth at AfterOpaqueFeatures, when every opaque surface (terrain + solid
    // entity bodies) has committed but no translucent shell has drawn yet. The snapshot is bound under
    // CustomGlintRenderer.SOLID_DEPTH_ID; the translucent-layer glint (drawn on top at TAIL) occludes
    // against THIS stable depth instead of the shell's re-sorted depth. Called from CustomGlintClientInit.
    public static void captureSolidDepth() {
        guarded("captureSolidDepth", Stat.SOLID_DEPTH_COPY, Stat.GPU_SOLID_DEPTH_COPY, EntityGlintRender::captureSolidDepthUnguarded);
    }

    private static void captureSolidDepthUnguarded() {
        Minecraft mc = Minecraft.getInstance();
        RenderTarget main = mc.gameRenderer.mainRenderTarget();
        if (main == null) return;
        int w = Math.max(1, main.width), h = Math.max(1, main.height);
        if (solidDepthTarget == null) {
            solidDepthTarget = new TextureTarget("customglint solid depth", w, h, true, GpuFormat.RGBA8_UNORM);
        } else if (solidDepthTarget.width != w || solidDepthTarget.height != h) {
            solidDepthTarget.resize(w, h);
        }
        solidDepthTarget.copyDepthFrom(main);
        CustomGlintRenderer.bindSolidDepth(solidDepthTarget.getDepthTextureView());
    }

    /**
     * Draws the stashed translucent-layer glints at {@code RenderLevelStageEvent.AfterWeather} (after EVERY
     * translucent pass), ON TOP of the shell so they read clearly instead of being washed out beneath it,
     * while the RenderType's in-shader occlusion tests against the stable opaque-depth snapshot
     * ({@code captureSolidDepth}) so the design is steady, not fighting the shell's re-sorted depth. Draws
     * straight into the main target. Off the shader path only.
     */
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static void drainTranslucentLayerGlints() {
        guarded("drainTranslucentLayerGlints", Stat.TRANSLUCENT_DRAIN, Stat.GPU_TRANSLUCENT_DRAIN, EntityGlintRender::drainTranslucentLayerGlintsUnguarded);
    }

    private static void drainTranslucentLayerGlintsUnguarded() {
        if (TRANSLUCENT_LAYER_GLINTS.isEmpty()) return;
        PoseStack scratch = scratchPose();
        GlintBatch bs = CustomGlintRenderer.overlayBatch();
        try {
            for (TranslucentLayerJob job : TRANSLUCENT_LAYER_GLINTS) {
                scratch.last().set(job.pose);
                setupAnim(job.model, job.state);
                CustomGlint.Layer[] gl = job.glint.layers();
                for (int layerIdx = 0; layerIdx < gl.length; layerIdx++) {
                    boolean chroma = CustomGlint.isChromatic(gl[layerIdx]);
                    int passes = passCount(gl[layerIdx]);
                    for (int i = 0; i < passes; i++) {
                        // Chromatic: one draw, palette carries every colour, occlude against the opaque snapshot.
                        RenderType rt = chroma
                                ? CustomGlintRenderer.forEntityLayerChromaticSolid(job.glint, layerIdx)
                                : CustomGlintRenderer.forEntityTranslucentLayerGlint(job.glint, layerIdx, i);
                        if (rt != null) {
                            job.model.renderToBuffer(scratch, bs.getBuffer(rt), job.light, OverlayTexture.NO_OVERLAY,
                                    chroma ? 0xFFFFFFFF : passColor(job.glint, layerIdx, i));
                        }
                    }
                }
            }
            bs.flush();
        } finally {
            bs.discard(); // a job that threw leaves its vertices staged
            TRANSLUCENT_LAYER_GLINTS.clear();
        }
    }
    //endregion

    // A broken pose from another mod (a NaN arm swing from extreme haste, a zero-scale render) or any other
    // failure inside one of our drains must cost that frame's rings and overlays, never the game. Every public
    // drain runs through here: the first failure per drain is logged with its stack, the frame's queued jobs
    // are dropped, and the render-target overrides our drains set are cleared for whatever renders next.
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Set<String> loggedFailures = new HashSet<>();

    private static void guarded(String drain, Stat cpu, Stat gpu, Runnable body) {
        long started = GlintProfiler.begin();
        int query = GlintGpuTimer.begin();
        try {
            body.run();
        } catch (RuntimeException e) {
            if (loggedFailures.add(drain)) {
                LOGGER.error("[customglint] {} failed; skipping glow and overlay drawing this frame", drain, e);
            }
            clearBodyOutlineQueue();
            RenderSystem.outputColorTextureOverride = null;
            RenderSystem.outputDepthTextureOverride = null;
        } finally {
            GlintGpuTimer.end(query, gpu);
            GlintProfiler.end(cpu, started);
        }
    }

    static {
        GlintProfiler.gauge("glow.maskTargetPixels", () -> maskTarget == null ? 0 : (long) maskTarget.width * maskTarget.height);
    }

    // Render thread only, and no drain runs inside another. A model render that threw may have left pushes on
    // the stack, so it is popped back to its base before each use.
    private static final PoseStack SCRATCH_POSE = new PoseStack();
    // Every user sets its color, light and overlay before writing a quad.
    private static final QuadInstance SCRATCH_QUAD = new QuadInstance();

    private static PoseStack scratchPose() {
        while (!SCRATCH_POSE.isEmpty()) SCRATCH_POSE.popPose();
        return SCRATCH_POSE;
    }

    // A queued job's own copy of the pose it was submitted under, from a pool refilled at each frame start. Every
    // job is drained or dropped inside its frame, and a new Pose per job (two matrices) was a pose per glowing
    // piece, item and overlay layer per frame.
    private static final ArrayList<PoseStack.Pose> POSE_POOL = new ArrayList<>();
    private static int posesInUse;
    // The most poses one frame took since the last trim, and the frames counted toward the next.
    private static int posePeak, poseTrimFrames;

    // Once a frame, after clearBodyOutlineQueue (CustomGlintRenderer.endFrameBatches).
    static void trimPosePool() {
        if (++poseTrimFrames < CustomGlintRenderer.POOL_TRIM_FRAMES) return;
        if (POSE_POOL.size() > posePeak) {
            POSE_POOL.subList(posePeak, POSE_POOL.size()).clear();
            POSE_POOL.trimToSize();
        }
        posePeak = 0;
        poseTrimFrames = 0;
    }

    private static PoseStack.Pose keep(PoseStack.Pose pose) {
        if (posesInUse == POSE_POOL.size()) {
            POSE_POOL.add(pose.copy());
            return POSE_POOL.get(posesInUse++);
        }
        PoseStack.Pose kept = POSE_POOL.get(posesInUse++);
        kept.set(pose);
        return kept;
    }

    // Frame-start reset: drop any outlines queued but never drained (a render that threw skips the drain).
    public static void clearBodyOutlineQueue() {
        posePeak = Math.max(posePeak, posesInUse);
        posesInUse = 0;
        TRANSLUCENT_LAYER_GLINTS.clear();
        TRANSLUCENT_SHELL_STATES.clear();
        ITEM_OUTLINES.clear();
        HELD_FP_OUTLINES.clear();
        MODEL_OUTLINES.clear();
        HELD_FP_MODEL_OUTLINES.clear();
        CHROMA_MODELS.clear();
        HELD_FP_CHROMA_MODELS.clear();
        CHROMA_ITEMS.clear();
        HELD_FP_CHROMA_ITEMS.clear();
        // A first-person hand render that threw would skip endFirstPersonHand() and leave this stuck true,
        // routing later world special-items to the never-drained-in-world HELD_FP queues (glow vanishes).
        // This runs at frame start, so a thrown hand frame self-heals.
        inFirstPersonHand = false;
        // A LivingEntityRenderer.submit that threw between HEAD and RETURN would skip its own clear and leave
        // the current body model / entity state bound to the render thread. This frame-start reset self-heals
        // it (parity with inFirstPersonHand above), so a stale identity can't suppress the next entity's glint.
        CURRENT_BODY_MODEL.set(null);
        CURRENT_ENTITY.set(null);
        CustomGlintRenderer.resetBodyGlow();
    }

    // Raw setupAnim on a Model of unknown render-state type
    // (armor/special-item models carry an Object state captured at submit). Mirrors what
    // ModelFeatureRenderer.prepareModel does before each deferred model draw.
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void setupAnim(Model model, Object state) {
        if (state != null) model.setupAnim(state);
    }

    // True iff this entity carries our glow outline (per-instance glowing flag or glow colours). A cheap
    // gate, it skips the type-registry fallback resolveResolution does. Used by
    // EntityRendererMixin to CONSUME vanilla's outline (the glowing effect / team glow) when ours
    // is present, so the two never stack on one entity.
    public static boolean hasGlow(LivingEntity entity) {
        Resolution r = instanceResolver.resolve(entity);
        return r != null && (r.glowing || r.glowColors.length > 0);
    }

    // Caches for isEntitySurface, isOwnRenderType and isTranslucentSurface: toString() spells out the whole
    // RenderSetup, a few hundred characters built per call, so each is worked out once per RenderType.
    // RenderType has identity equality, so a WeakHashMap is an identity map here, and weak so the glint types
    // the LRU caches drop (and rebuild) leave with them instead of piling up until the next reload.
    private static final Map<RenderType, Boolean> SURFACE_CACHE = new WeakHashMap<>();
    private static final Map<RenderType, Boolean> OWN_CACHE = new WeakHashMap<>();
    private static final Map<RenderType, Boolean> TRANSLUCENT_CACHE = new WeakHashMap<>();

    public static void clearSurfaceCache() { SURFACE_CACHE.clear(); OWN_CACHE.clear(); TRANSLUCENT_CACHE.clear(); }

    // A translucent entity surface (slime outer shell, ...): its depth is re-sorted every frame.
    public static boolean isTranslucentSurface(RenderType rt) {
        Boolean cached = TRANSLUCENT_CACHE.get(rt);
        if (cached != null) return cached;
        boolean translucent = rt.toString().contains("translucent");
        TRANSLUCENT_CACHE.put(rt, translucent);
        return translucent;
    }

    // True for a RenderType this mod minted (every glint/glow/overlay type is named customglint:...).
    public static boolean isOwnRenderType(RenderType rt) {
        Boolean cached = OWN_CACHE.get(rt);
        if (cached != null) return cached;
        boolean own = rt.toString().contains(MOD_ID + ":");
        OWN_CACHE.put(rt, own);
        return own;
    }

    // True for a vanilla entity body / RenderLayer surface RenderType (entity_cutout,
    // entity_solid, entity_translucent, entity_cutout_no_cull, …). Excludes armor (armor_*), our own
    // glint/mask RTs, eyes, and any non-surface type, so the per-layer glint (SubmitNodeCollectionMixin)
    // and per-layer outline tee (ModelFeatureRendererMixin) only augment real entity geometry.
    public static boolean isEntitySurface(RenderType rt) {
        Boolean cached = SURFACE_CACHE.get(rt);
        if (cached != null) return cached;
        String name = rt.toString();
        boolean surface = name.startsWith("entity_") || name.startsWith("RenderType[entity_");
        SURFACE_CACHE.put(rt, surface);
        return surface;
    }

    // Identity of the entity body model currently being submitted, set by LivingEntityRendererMixin
    // for the span of LivingEntityRenderer.submit. The body is glinted there directly; the per-layer
    // glint hook (SubmitNodeCollectionMixin) reads this back to skip the body's own submitModel
    // so it isn't glinted twice. Null outside an entity submit (and for non-living renderers).
    private static final ThreadLocal<Object> CURRENT_BODY_MODEL = new ThreadLocal<>();

    public static void setCurrentBodyModel(@Nullable Object model) {
        CURRENT_BODY_MODEL.set(model);
    }

    @Nullable
    public static Object currentBodyModel() { return CURRENT_BODY_MODEL.get(); }

    // The render state of the entity currently being submitted, published by LivingEntityRendererMixin
    // for the span of LivingEntityRenderer.submit. Block-model layers (mooshroom mushrooms, snow-golem
    // pumpkin) submit through SubmitNodeCollection.submitBlockModel, which carries no entity state, so
    // the block-layer glow hook reads the owning entity back from here. Null outside an entity submit.
    private static final ThreadLocal<LivingEntityRenderState> CURRENT_ENTITY = new ThreadLocal<>();

    public static void setCurrentEntity(@Nullable LivingEntityRenderState state) {
        CURRENT_ENTITY.set(state);
    }

    // The entity render state of the active submit span, or null outside one. Lets the block-submit hook
    // bail in its HEAD (the common no-entity block submit) without a cross-class call.
    @Nullable
    public static LivingEntityRenderState currentEntity() { return CURRENT_ENTITY.get(); }

    /**
     * Glint + glow for a block-model entity layer (mooshroom mushrooms, snow-golem pumpkin, anything an
     * entity submits via {@code BlockModelRenderState.submit} → {@code submitBlockModel}). These are not
     * {@code EntityModel}s, so the {@code SubmitNodeCollectionMixin} model-layer hook misses them; this is
     * called from a separate {@code submitBlockModel} hook. Block parts expose {@link BakedQuad}s with
     * block-atlas UVs, exactly like flat item sprites.
     *
     * <p><b>Glint:</b> the {@code submitBlockModel} sink can't carry our per-vertex glint colour (it has no
     * tintedColor, and block quads are untinted), so we emit the quads ourselves through
     * {@link OrderedSubmitNodeCollector#submitCustomGeometry} into the item glint RenderType
     * ({@code forGlint(isItem=true)}, atlas-calibrated like flat items), forcing the layer's animated colour
     * onto every vertex via {@link QuadInstance}. The callback runs in the deferred translucent pass with the
     * block's own depth committed, so EQUAL-depth glint overlays correctly. The {@code parts} list is the
     * copy {@code BlockModelRenderState.submitModel} already made, so capturing it in the callback is safe.
     *
     * <p><b>Glow:</b> the parts' quads route through the existing item-quad outline path
     * ({@link #queueItemOutline}) into the same mask + composite as everything else.
     */
    public static void submitBlockLayerGlintGlow(OrderedSubmitNodeCollector collector, PoseStack poseStack,
            List<BlockStateModelPart> parts, int light, int overlay) {
        LivingEntityRenderState state = CURRENT_ENTITY.get();
        if (state == null || state.isInvisible || parts == null || parts.isEmpty()) return;
        Resolution r = state.getRenderData(RENDER_DATA);
        if (r == null) return;

        // Flatten the parts' quads ONCE and share the list across every pass (chromatic overlay, each
        // glint color in simultaneous mode, and the glow outline), the previous code re-walked the parts
        // per pass, copying the quad list up to several times per block-layer entity per frame.
        List<BakedQuad> quads = blockQuads(parts);
        if (quads.isEmpty()) return;

        if (r.data != null) {
            CustomGlint.Layer[] gl = r.data.layers();
            boolean pack = CustomGlintRenderer.isShaderPackActive();
            for (int layerIdx = 0; layerIdx < gl.length; layerIdx++) {
                boolean chroma = CustomGlint.isChromatic(gl[layerIdx]);
                int passes = passCount(gl[layerIdx]);
                for (int i = 0; i < passes; i++) {
                    int color = chroma ? 0xFFFFFFFF : passColor(r.data, layerIdx, i);
                    // Under a pack, queue the block parts' quads for the post-Iris overlay drain (block atlas
                    // drives both the noise scale and the cutout, like flat items): chromatic (else → white)
                    // AND normal (else → SOLID). Block-model entity layers are always world (never first-person).
                    if (pack) queueGlintOverlayItem(quads, poseStack.last(), r.data, layerIdx, i, color, light, false);
                    else blockGlint(collector, poseStack, quads, light, overlay, r.data, layerIdx, i, color);
                }
            }
        }

        if (r.glowing || r.glowColors.length > 0)
            queueItemOutline(quads, poseStack.last(), light, r.data, r.glowing, r.glowColors, 1.0f, true, false);
    }

    private static List<BakedQuad> blockQuads(List<BlockStateModelPart> parts) {
        List<BakedQuad> quads = new ArrayList<>();
        for (BlockStateModelPart part : parts) {
            if (part == null) continue;
            quads.addAll(part.getQuads(null));
            for (Direction d : Direction.values()) quads.addAll(part.getQuads(d));
        }
        return quads;
    }

    // Submits one glint pass over a block-model layer's parts: the parts' quads drawn through rt with
    // argb forced onto every vertex. Deferred via submitCustomGeometry so it draws in-phase.
    private static void blockGlint(OrderedSubmitNodeCollector collector, PoseStack poseStack,
            List<BakedQuad> quads, int light, int overlay, CustomGlint.Data glint,
            int layerIdx, int colorIdx, int argb) {
        RenderType rt = CustomGlintRenderer.forBlockGlint(glint, layerIdx, colorIdx);
        if (rt == null) return;
        final int color = argb; // alpha verbatim, as every glint path: a 0 alpha only comes from the editor
        collector.submitCustomGeometry(poseStack, rt, (pose, buffer) -> {
            QuadInstance qi = SCRATCH_QUAD;
            qi.setColor(color);
            qi.setLightCoords(light);
            qi.setOverlayCoords(overlay);
            for (BakedQuad q : quads) buffer.putBakedQuad(pose, q, qi);
        });
    }

    private static int resolveOutlineColor(@Nullable CustomGlint.Data data, int[] glowColors,
            float glowSpeed, boolean glowInterp) {
        // The outline ring runs half a cycle out of phase with the item's surface tint (GLOW_RING_PHASE_OFFSET),
        // so a multi-colour glow shows two colours at once, the ring lags the surface by half a step.
        if (glowColors.length > 0) return CustomGlintRenderer.computeAnimatedGlowColor(glowColors, glowSpeed, glowInterp,
                CustomGlintRenderer.GLOW_RING_PHASE_OFFSET);
        if (data != null) return CustomGlintRenderer.computeAnimatedColor(data, 0, CustomGlintRenderer.GLOW_RING_PHASE_OFFSET);
        return 0xFFFFFFFF;
    }

}
