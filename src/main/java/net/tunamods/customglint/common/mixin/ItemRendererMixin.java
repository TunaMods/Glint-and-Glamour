package net.tunamods.customglint.common.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.renderer.feature.ItemFeatureRenderer;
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
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;

/**
 * The vanilla side of the per-item glint in the 26.3 deferred item pipeline. Our glint itself is submitted as
 * {@code GlintFeatureRenderer} nodes from {@code SubmitNodeCollectionMixin.submitItem}.
 *
 * <p>Item quads are queued as {@link ItemFeatureRenderer.Submit} nodes and built later, in
 * {@code ItemFeatureRenderer.buildGroup}, one {@code prepareSubmit(submit)} each. The original stack is gone by
 * then, so the glint rides the node (see {@link CgGlintHolder} / {@link GlintCarrier}). 26.3 bakes vanilla's
 * enchant glint into the quads' own RenderType ({@code itemGlintRenderType}), picked from the submit's foil
 * type in {@code prepareMainSubmit}; for a glinted submit that read becomes NONE, so vanilla builds the plain
 * item under our glint. {@code prepareSubmit} HEAD queues the glow outline and the shader-pack overlay.
 */
@Mixin(ItemFeatureRenderer.class)
public class ItemRendererMixin {

    // Our glint EATS vanilla's foil, never stacks on it, on and off a shader pack.
    @ModifyExpressionValue(method = "prepareMainSubmit",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/feature/ItemFeatureRenderer$Submit;foilType()Lnet/minecraft/client/renderer/item/ItemStackRenderState$FoilType;"),
            require = 0)
    private ItemStackRenderState.FoilType cg_plainBaseUnderOurGlint(ItemStackRenderState.FoilType original,
            @Local(argsOnly = true) ItemFeatureRenderer.Submit submit) {
        return ((CgGlintHolder) (Object) submit).customglint$getGlint() != null
                ? ItemStackRenderState.FoilType.NONE : original;
    }

    @Inject(method = "prepareSubmit", at = @At("HEAD"), require = 0)
    private void cg_prepareSubmitHead(ItemFeatureRenderer.Submit submit, CallbackInfo ci) {
        CgGlintHolder holder = (CgGlintHolder) (Object) submit;
        // The vanilla outline is its own Submit (outline phase, outlineColor != 0); only the main one counts.
        if (submit.outlineColor() != 0) return;
        GlintProfiler.count(GlintProfiler.Stat.ITEM_RENDER);
        // Queue the item's glow outline for the after-main-pass drain (the same isolated silhouette-mask +
        // composite pass that draws entity rings, see EntityGlintRender). The item's base quads are committed
        // to the main target before that drain, so the scene depth the mask shader samples for occlusion is
        // there.
        boolean glowing = holder.customglint$isGlowing();
        int[] glowColors = holder.customglint$getGlowColors();
        // GUI icons get their glow from the flat halo blit (GuiRendererMixin), not this 3D silhouette
        // composite, which drains after the main pass (a world phase) and would otherwise just queue
        // per-glowing-icon jobs every atlas bake that never draw correctly. Skip them.
        if (submit.displayContext() == ItemDisplayContext.GUI) return;
        CustomGlint.Data glint = holder.customglint$getGlint();
        boolean glows = glowing || (glowColors != null && glowColors.length > 0);
        boolean pack = CustomGlintRenderer.isShaderPackActive();
        boolean overlays = glint != null && pack;
        TextureAtlasSprite trim = pack ? cg_trim(holder) : null;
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
        // in-phase glint is not submitted under a pack. Off the pack it draws normally.
        if (overlays) cg_queueOverlay(submit.quads(), submit, glint, heldFp, trim);
        else if (trim != null) EntityGlintRender.queueItemOverlayDepth(submit.quads(), submit.pose(), heldFp);
        // The overlay cuts each quad to its own sprite's texels, so the trim's quads are all its glint takes.
        if (trimOverlays) {
            cg_queueOverlay(cg_trimQuads(submit.quads()), submit, holder.customglint$getTrimGlint(), heldFp, null);
        }
    }

    // The item's armor trim sprite when the trim has a glint. The sprite rides every node of the item
    // (ItemModelResolverMixin), the one that holds the trim's quads and any that does not.
    @Unique
    @Nullable
    private static TextureAtlasSprite cg_trim(CgGlintHolder holder) {
        return holder.customglint$getTrimGlint() == null ? null : holder.customglint$getTrimSprite();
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

    // A list of its own: a queued job keeps it until the drain.
    @Unique
    private static List<BakedQuad> cg_trimQuads(List<BakedQuad> quads) {
        List<BakedQuad> trimQuads = new ArrayList<>();
        for (BakedQuad quad : quads) {
            if (CustomGlintRenderer.isItemTrimSprite(quad.materialInfo().sprite())) trimQuads.add(quad);
        }
        return trimQuads;
    }
}
