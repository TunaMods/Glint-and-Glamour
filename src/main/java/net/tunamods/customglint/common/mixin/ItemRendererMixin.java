package net.tunamods.customglint.common.mixin;

import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.ItemFeatureRenderer;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.world.item.ItemDisplayContext;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CgGlintHolder;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlintCarrier;
import net.tunamods.customglint.common.client.ItemGlintFoil;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;

/**
 * Draws the custom per-item glint in the 26.2 deferred item pipeline.
 *
 * <p>Item quads are queued as {@link ItemFeatureRenderer.Submit} nodes and built into the shared staged
 * vertex buffer later, in {@code ItemFeatureRenderer.buildGroup}: every submit's main quads first, then every
 * submit's foil, each through {@code prepareSubmit(submit, foil)}. The original stack is gone by then, so the
 * glint rides the node (see {@link CgGlintHolder} / {@link GlintCarrier}). For a glinted submit the foil pass
 * is cancelled and its quads recorded in {@link ItemGlintFoil}; at {@code buildGroup} RETURN they are written
 * layer-major, one draw per glint layer for the whole group (see that class for why quad-major tanked FPS).
 * The base item texture is built separately by {@code prepareMainSubmit}, so ours carries only the glint.
 *
 * <p>Extends {@link RenderTypeFeatureRenderer} (ItemFeatureRenderer's superclass) only so the inherited
 * {@code getVertexBuilder} is callable from here.
 */
@Mixin(ItemFeatureRenderer.class)
public abstract class ItemRendererMixin extends RenderTypeFeatureRenderer<ItemFeatureRenderer.Submit> {

    @Inject(method = "prepareSubmit", at = @At("HEAD"), cancellable = true, require = 0)
    private void cg_prepareSubmitHead(ItemFeatureRenderer.Submit submit, boolean foil, CallbackInfo ci) {
        if (!foil && submit.outlineColor() == 0) GlintProfiler.count(GlintProfiler.Stat.ITEM_RENDER);
        CgGlintHolder holder = (CgGlintHolder) (Object) submit;
        if (foil) {
            CustomGlint.Data glint = holder.customglint$getGlint();
            boolean inPhase = !CustomGlintRenderer.isShaderPackActive();
            TextureAtlasSprite trim = cg_trim(submit, holder);
            // The trim's own glint, from the node that holds the trim's quads, foiled or not.
            if (trim != null && inPhase && submit.outlineColor() == 0
                    && CustomGlintRenderer.itemTrimSprite(submit.quads()) != null) {
                ItemGlintFoil.addTrim(holder.customglint$getTrimGlint(), submit.pose(), submit.quads(),
                        submit.lightCoords(), submit.overlayCoords(), trim);
            }
            // Vanilla only builds a foil for a foiled submit; ours replaces it there and nowhere else.
            if (glint == null || submit.foilType() == ItemStackRenderState.FoilType.NONE) return;
            // Our glint EATS vanilla's foil, never stacks on it. Under an active shader pack nothing draws
            // in-phase (an in-phase glint goes SOLID); the overlay drain queued below draws it instead.
            ci.cancel();
            if (inPhase) {
                if (trim == null) {
                    ItemGlintFoil.add(glint, submit.pose(), submit.quads(), submit.lightCoords(), submit.overlayCoords());
                } else {
                    ItemGlintFoil.addOffTrim(glint, submit.pose(), submit.quads(), submit.lightCoords(),
                            submit.overlayCoords(), trim);
                }
            }
            return;
        }
        // The vanilla outline is its own Submit (outline phase, outlineColor != 0); only the main one queues.
        if (submit.outlineColor() != 0) return;
        // Queue the item's glow outline for the AfterWeather drain (the same isolated silhouette-mask +
        // composite pass that draws entity rings, see EntityGlintRender). The item's base quads are committed
        // to the main target before that drain, so the scene depth the mask shader samples for occlusion is
        // there.
        boolean glowing = holder.customglint$isGlowing();
        int[] glowColors = holder.customglint$getGlowColors();
        // GUI icons get their glow from the flat halo blit (GuiRendererMixin), not this 3D silhouette
        // composite, which drains at AfterWeather (a world phase) and would otherwise just queue
        // per-glowing-icon jobs every atlas bake that never draw correctly. Skip them.
        if (submit.displayContext() == ItemDisplayContext.GUI) return;
        CustomGlint.Data glint = holder.customglint$getGlint();
        boolean glows = glowing || (glowColors != null && glowColors.length > 0);
        boolean pack = CustomGlintRenderer.isShaderPackActive();
        boolean overlays = glint != null && pack;
        TextureAtlasSprite trim = pack ? cg_trim(submit, holder) : null;
        boolean trimOverlays = trim != null && CustomGlintRenderer.itemTrimSprite(submit.quads()) != null;
        if (!glows && !overlays && trim == null) return;
        // First-person hand items go to a separate queue drained only at the hand point (view-space
        // pose; the world drain would project it against the world matrix and the ring would float
        // off the item, most visible under Iris, which renders the hand inside the level framegraph).
        // OR in the hand-render window flag: a special-model quad item (a Sophisticated Backpack) submits
        // its base model with ItemDisplayContext.NONE, so the node's own context can't report first-person.
        boolean heldFp = (submit.displayContext() != null && submit.displayContext().firstPerson())
                || EntityGlintRender.inFirstPersonHand();
        if (glows) {
            EntityGlintRender.queueItemOutline(submit.quads(), submit.pose(), submit.lightCoords(),
                    glint, glowing, glowColors,
                    holder.customglint$getGlowSpeed(), holder.customglint$getGlowInterp(), heldFp,
                    holder.customglint$getGlowGroup());
        }
        // Under an active shader pack NO glint layer can draw in-phase correctly: Iris replaces our program,
        // so chromatic goes flat white and normal glint goes SOLID (every gbuffer entity program it can pick
        // is opaque, it replaces the item surface instead of adding onto it). Queue EVERY layer for the
        // post-Iris overlay drain (world drain for 3rd-person/dropped, hand drain for first-person); the
        // foil pass above draws no layer under a pack. Off the pack it draws normally.
        if (overlays) cg_queueOverlay(submit.quads(), submit, glint, heldFp, trim);
        else if (trim != null) EntityGlintRender.queueItemOverlayDepth(submit.quads(), submit.pose(), heldFp);
        // The overlay cuts each quad to its own sprite's texels, so the trim's quads are all its glint takes.
        if (trimOverlays) {
            cg_queueOverlay(cg_trimQuads(submit.quads()), submit, holder.customglint$getTrimGlint(), heldFp, null);
        }
    }

    // The item's armor trim sprite when the trim has a glint, outside the GUI (an icon's is drawn by
    // GuiRendererMixin). The trim is a layer of its own in the item model, so the piece and its trim come as two
    // nodes on one plane, and the sprite rides both (ItemModelResolverMixin).
    @Unique
    @Nullable
    private static TextureAtlasSprite cg_trim(ItemFeatureRenderer.Submit submit, CgGlintHolder holder) {
        if (submit.displayContext() == ItemDisplayContext.GUI || holder.customglint$getTrimGlint() == null) return null;
        return holder.customglint$getTrimSprite();
    }

    // trim: the item's trim sprite for the piece's own glint, which the drain then keeps off it.
    @Unique
    private static void cg_queueOverlay(List<BakedQuad> quads, ItemFeatureRenderer.Submit submit, CustomGlint.Data glint,
            boolean heldFp, @Nullable TextureAtlasSprite trim) {
        CustomGlint.Layer[] gl = glint.layers();
        for (int layerIdx = 0; layerIdx < gl.length; layerIdx++) {
            boolean chroma = CustomGlint.isChromatic(gl[layerIdx]);
            int passes = EntityGlintRender.passCount(gl[layerIdx]);
            for (int i = 0; i < passes; i++) {
                // A chromatic layer's color is unused at the drain, which draws its palette on white.
                EntityGlintRender.queueGlintOverlayItem(quads, submit.pose(), glint, layerIdx, i,
                        chroma ? 0xFFFFFFFF : EntityGlintRender.passColor(glint, layerIdx, i),
                        submit.lightCoords(), heldFp, trim);
            }
        }
    }

    // A list of its own: the node's may be the render state's scratch list, and a queued job keeps this one
    // until the drain.
    @Unique
    private static List<BakedQuad> cg_trimQuads(List<BakedQuad> quads) {
        List<BakedQuad> trimQuads = new ArrayList<>();
        for (BakedQuad quad : quads) {
            if (CustomGlintRenderer.isItemTrimSprite(quad.materialInfo().sprite())) trimQuads.add(quad);
        }
        return trimQuads;
    }

    @Inject(method = "buildGroup", at = @At("HEAD"), require = 0)
    private void cg_buildGroupHead(FeatureFrameContext context, List<ItemFeatureRenderer.Submit> submits, CallbackInfo ci) {
        ItemGlintFoil.clear(); // a group that threw mid-build must not leak into this one
    }

    @Inject(method = "buildGroup", at = @At("RETURN"), require = 0)
    private void cg_buildGroupReturn(FeatureFrameContext context, List<ItemFeatureRenderer.Submit> submits, CallbackInfo ci) {
        long started = GlintProfiler.begin();
        ItemGlintFoil.flush(this::getVertexBuilder);
        GlintProfiler.end(GlintProfiler.Stat.ITEM_GLINT, started);
    }
}
