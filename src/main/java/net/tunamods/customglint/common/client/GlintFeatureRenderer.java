package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.commands.RenderPass;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.FeatureRendererType;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.feature.submit.BatchableSubmit;
import net.minecraft.client.renderer.feature.submit.TranslucentSubmit;
import net.minecraft.client.renderer.oit.OitStage;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.neoforged.neoforge.client.ClientHooks;
import net.neoforged.neoforge.client.event.RegisterFeatureRenderersEvent;
import net.neoforged.neoforge.client.submit.RenderPhaseKeys;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Every in-phase glint draw: entity bodies and layers, worn armor, special items, flat items and block-model
 * layers, as nodes of our own feature type.
 *
 * <p>Glint is an additive overlay that EQUAL/LEQUAL-tests against the surface under it, so it has to draw
 * after that surface. 26.3 broke both places vanilla offered for that: blended RenderTypes go to the
 * order-independent-transparency phase under "improved transparency", whose draw path throws for a type with
 * no OIT pipelines, and the solid phase orders batches by a HashMap, so a glint batch can land before its
 * surface. A solid phase does walk feature TYPES in id order, though, and {@link #TYPE} is created inside
 * {@link RegisterFeatureRenderersEvent}, after every vanilla type, so our groups always draw after vanilla's
 * solid groups. Nodes batch by RenderType.
 *
 * <p>A group's vertices go into a {@link GlintBatch} of the group's own, staged in the frame's vertex buffer,
 * and draw in one run when the group executes, as 26.1.2 and 26.2 draw theirs. Through
 * {@code getVertexBuilder} every glint type was a staged draw with its builder and mesh, prepared on its own,
 * and a scene of distinct glints is a type per layer per object.
 *
 * <p>Translucent flat-item quads draw in the translucent item phase instead (off OIT only), sorted just in
 * front of their item; under OIT they fall back to the solid phase, where the glint can't reach a surface that
 * hasn't drawn yet.
 */
public final class GlintFeatureRenderer extends RenderTypeFeatureRenderer<GlintFeatureRenderer.Submit> {

    private static FeatureRendererType<Submit> TYPE;

    // Fired once per feature dispatcher (the level/hand one, the GUI item atlas, picture-in-picture). Each gets a
    // renderer, all sharing one type.
    public static void onRegister(RegisterFeatureRenderersEvent event) {
        if (TYPE == null) TYPE = FeatureRendererType.create("customglint:glint");
        event.register(TYPE, new GlintFeatureRenderer());
    }

    public sealed interface Geometry permits ModelGeometry, QuadGeometry {}

    @SuppressWarnings("rawtypes")
    public record ModelGeometry(Model model, Object state, int light, int overlay, int argb) implements Geometry {}

    // argb's alpha goes onto every vertex as given: every colour source ORs in 0xFF, so a 0 alpha only comes
    // from the editor's A slider. only: the one sprite whose quads are written, null for every quad.
    public record QuadGeometry(List<BakedQuad> quads, int light, int overlay, int argb,
                               @Nullable TextureAtlasSprite only) implements Geometry {}

    public record Submit(RenderType renderType, PoseStack.Pose pose, Geometry geometry, float distanceToCameraSq)
            implements BatchableSubmit, TranslucentSubmit {
        @Override public Object batchKey() { return renderType; }
        @Override public FeatureRendererType<Submit> featureType() { return TYPE; }
    }

    @SuppressWarnings("rawtypes")
    public static void submitModel(OrderedSubmitNodeCollector collector, Model model, Object state, PoseStack pose,
                                   RenderType rt, int light, int overlay, int argb) {
        if (TYPE == null || rt == null) return;
        collector.submitSpecial(RenderPhaseKeys.SOLID,
                new Submit(rt, pose.last().copy(), new ModelGeometry(model, state, light, overlay, argb), 0.0f));
    }

    // translucent quads go to the translucent item phase off OIT, sorted just in front of the item they cover, so
    // they draw after it.
    public static void submitQuads(OrderedSubmitNodeCollector collector, PoseStack.Pose pose, List<BakedQuad> quads,
                                   RenderType rt, int light, int overlay, int argb, boolean translucent) {
        submitQuads(collector, pose, quads, rt, light, overlay, argb, translucent, null);
    }

    private static void submitQuads(OrderedSubmitNodeCollector collector, PoseStack.Pose pose, List<BakedQuad> quads,
                                    RenderType rt, int light, int overlay, int argb, boolean translucent,
                                    @Nullable TextureAtlasSprite only) {
        if (TYPE == null || rt == null || quads.isEmpty()) return;
        PoseStack.Pose copy = pose.copy();
        QuadGeometry geometry = new QuadGeometry(quads, light, overlay, argb, only);
        if (translucent && !Minecraft.getInstance().gameRenderer.useImprovedTransparency()) {
            float itemDist = TranslucentSubmit.computeDistanceToCameraSq(copy.pose());
            collector.submitSpecial(RenderPhaseKeys.TRANSLUCENT_BLOCKS_AND_ITEMS,
                    new Submit(rt, copy, geometry, Math.nextDown(itemDist)));
        } else {
            collector.submitSpecial(RenderPhaseKeys.SOLID, new Submit(rt, copy, geometry, 0.0f));
        }
    }

    public static void submitItemGlint(OrderedSubmitNodeCollector collector, CustomGlint.Data glint, PoseStack.Pose pose,
                                       List<BakedQuad> quads, int light, int overlay, boolean translucent) {
        submitItemGlint(collector, glint, pose, quads, light, overlay, translucent, null, null);
    }

    // A trimmed armor piece whose trim has a glint: the piece's glint goes on the piece's quads alone, masked off
    // the trim per sprite (CustomGlintRenderer.itemTrimMask; a leather piece has two sprites under its trim).
    public static void submitItemGlintOffTrim(OrderedSubmitNodeCollector collector, CustomGlint.Data glint,
                                              PoseStack.Pose pose, List<BakedQuad> quads, int light, int overlay,
                                              boolean translucent, TextureAtlasSprite trim) {
        List<TextureAtlasSprite> sprites = PIECE_SPRITES;
        sprites.clear();
        for (BakedQuad quad : quads) {
            TextureAtlasSprite sprite = quad.materialInfo().sprite();
            if (CustomGlintRenderer.isItemTrimSprite(sprite) || sprites.contains(sprite)) continue;
            sprites.add(sprite);
            submitItemGlint(collector, glint, pose, quads, light, overlay, translucent, sprite,
                    CustomGlintRenderer.itemTrimMask(trim, sprite, false));
        }
    }

    // Render thread only.
    private static final List<TextureAtlasSprite> PIECE_SPRITES = new ArrayList<>();

    // The trim's own glint, on the trim's quads and texels alone.
    public static void submitItemTrimGlint(OrderedSubmitNodeCollector collector, CustomGlint.Data trimGlint,
                                           PoseStack.Pose pose, List<BakedQuad> quads, int light, int overlay,
                                           boolean translucent, TextureAtlasSprite trim) {
        if (CustomGlintRenderer.itemTrimSprite(quads) == null) return;
        submitItemGlint(collector, trimGlint, pose, quads, light, overlay, translucent, trim,
                CustomGlintRenderer.itemTrimMask(trim, trim, true));
    }

    private static void submitItemGlint(OrderedSubmitNodeCollector collector, CustomGlint.Data glint, PoseStack.Pose pose,
                                        List<BakedQuad> quads, int light, int overlay, boolean translucent,
                                        @Nullable TextureAtlasSprite only, GlintPipelines.@Nullable TrimMask trim) {
        CustomGlint.Layer[] layers = glint.layers();
        for (int layerIdx = 0; layerIdx < layers.length; layerIdx++) {
            int passes = EntityGlintRender.passCount(layers[layerIdx]);
            for (int i = 0; i < passes; i++) {
                submitQuads(collector, pose, quads, CustomGlintRenderer.forItemGlint(glint, layerIdx, i, trim), light,
                        overlay, EntityGlintRender.passColor(glint, layerIdx, i), translucent, only);
            }
        }
    }

    private final PoseStack poseStack = new PoseStack();
    private final QuadInstance quadInstance = new QuadInstance();
    // The batch of each group built this frame, by group index.
    private final List<GlintBatch> batches = new ArrayList<>();

    @Override
    @SuppressWarnings({"rawtypes", "unchecked"})
    protected void buildGroup(FeatureFrameContext context, List<Submit> submits) {
        GlintBatch batch = GlintBatch.obtainPhase(context.stagedVertexBuffer());
        boolean built = false;
        try {
            long quadsStarted = 0L; // item.glint: the quad writes of this group, as one section
            for (Submit submit : submits) {
                if (submit.geometry() instanceof ModelGeometry m) {
                    VertexConsumer buffer = batch.getBuffer(submit.renderType());
                    poseStack.last().set(submit.pose());
                    Model model = m.model();
                    if (m.state() != null) model.setupAnim(m.state());
                    // Same visibility hook ModelFeatureRenderer applies, so our re-walk matches the drawn surface.
                    var previous = ClientHooks.updateModelVisibility(model, m.state());
                    model.renderToBuffer(poseStack, buffer, m.light(), m.overlay(), m.argb());
                    ClientHooks.resetVisibility(previous);
                } else if (submit.geometry() instanceof QuadGeometry q) {
                    if (quadsStarted == 0L) quadsStarted = GlintProfiler.begin();
                    writeQuads(batch.colored(submit.renderType(), q.argb()), submit.pose(), q);
                }
            }
            if (quadsStarted != 0L) GlintProfiler.end(GlintProfiler.Stat.ITEM_GLINT, quadsStarted);
            // Into the frame's staged buffer before vanilla uploads it.
            batch.buildPhase();
            built = true;
        } finally {
            // A group that threw mid-build is not added to the renderer's groups either.
            if (built) batches.add(batch);
            else GlintBatch.releasePhase(batch);
        }
    }

    // A method of its own, so the quad loop is compiled apart from the group's.
    private void writeQuads(VertexConsumer colored, PoseStack.Pose pose, QuadGeometry q) {
        quadInstance.setLightCoords(q.light());
        quadInstance.setOverlayCoords(q.overlay());
        TextureAtlasSprite only = q.only();
        List<BakedQuad> quads = q.quads();
        for (int i = 0; i < quads.size(); i++) {
            BakedQuad quad = quads.get(i);
            if (only == null || quad.materialInfo().sprite() == only) colored.putBakedQuad(pose, quad, quadInstance);
        }
    }

    // Every type went to the group's batch, so vanilla has no draws to execute for it.
    @Override
    public void executeGroup(FeatureFrameContext context, @Nullable OitStage stage, RenderPass renderPass, int groupIndex,
                             List<Submit> submits, boolean strictlyOrdered) {
        if (groupIndex >= 0 && groupIndex < batches.size()) batches.get(groupIndex).drawPhase(renderPass);
    }

    @Override
    public void finishExecute(FeatureFrameContext context) {
        super.finishExecute(context);
        for (int i = 0; i < batches.size(); i++) GlintBatch.releasePhase(batches.get(i));
        batches.clear();
    }
}
