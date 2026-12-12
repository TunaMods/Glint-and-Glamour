package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;
import net.tunamods.customglint.common.client.GnetumHudCompat;
import org.joml.Matrix4f;

import javax.annotation.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.google.common.collect.MapMaker;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Intercepts render() to capture item stack + trigger glowing outline; intercepts getFoilBuffer/getFoilBufferDirect to inject custom per-item glint. */
@Mixin(ItemRenderer.class)
public class ItemRendererMixin {

    @Inject(
        method = "render(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;ZLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;IILnet/minecraft/client/resources/model/BakedModel;)V",
        at = @At("HEAD"), require = 0, remap = false
    )
    private void cg_captureStack_named(ItemStack pItemStack, ItemDisplayContext pDisplayContext,
            boolean pLeftHand, PoseStack pPoseStack, MultiBufferSource pBuffer,
            int pCombinedLight, int pCombinedOverlay, BakedModel pModel, CallbackInfo ci) {
        cg_onRenderHead(pItemStack, pDisplayContext, pLeftHand, pPoseStack, pBuffer, pCombinedLight, pCombinedOverlay, pModel);
    }

    private static void cg_onRenderHead(ItemStack stack, ItemDisplayContext ctx, boolean lh,
            PoseStack pose, MultiBufferSource buffer, int light, int overlay, BakedModel model) {
        GlintProfiler.count(GlintProfiler.Stat.ITEM_RENDER);
        cgGlintAfterRender = false;
        CustomGlintRenderer.CURRENT_ITEM_STACK.set(stack);
        CustomGlintRenderer.CURRENT_CTX.set(ctx);

        CustomGlintRenderer.CURRENT_IS_SPECIAL.set(model != null && model.isCustomRenderer());
        if (ctx == ItemDisplayContext.GUI && (CustomGlint.readForRender(stack) != null || CustomGlint.isGlowing(stack)
                || CustomGlint.hasTrim(stack))) {
            GnetumHudCompat.disableHudCachingForCurrentElement();
        }
    }

    @Inject(
        method = "render(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;ZLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;IILnet/minecraft/client/resources/model/BakedModel;)V",
        at = @At("RETURN"), require = 0, remap = false
    )
    private void cg_clearStack_named(ItemStack pItemStack, ItemDisplayContext pDisplayContext,
            boolean pLeftHand, PoseStack pPoseStack, MultiBufferSource pBuffer,
            int pCombinedLight, int pCombinedOverlay, BakedModel pModel, CallbackInfo ci) {
        cg_captureGlowOutline(pItemStack, pDisplayContext, pLeftHand, pPoseStack, pCombinedLight, pModel);
        cg_glintAfterRender(pItemStack, pDisplayContext, pLeftHand, pPoseStack, pBuffer, pCombinedLight, pModel);
        CustomGlintRenderer.CURRENT_ITEM_STACK.set(null);
        CustomGlintRenderer.CURRENT_CTX.set(null);
        CustomGlintRenderer.CURRENT_IS_SPECIAL.set(Boolean.FALSE);
    }

    // getFoilBuffer = batched rendering (world items, item frames). @Inject stacks; isCancelled() yields.

    @Inject(
        method = "getFoilBuffer(Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/client/renderer/RenderType;ZZ)Lcom/mojang/blaze3d/vertex/VertexConsumer;",
        at = @At("HEAD"), cancellable = true, require = 0, remap = false
    )
    private static void cg_onFoilBuffer_named(MultiBufferSource buffer, RenderType renderType,
            boolean isItem, boolean hasFoil, CallbackInfoReturnable<VertexConsumer> cir) {
        if (cir.isCancelled()) return;
        long started = GlintProfiler.begin();
        VertexConsumer consumer = applyGlint(buffer, renderType, isItem);
        GlintProfiler.end(GlintProfiler.Stat.ITEM_GLINT, started);
        if (consumer != null) cir.setReturnValue(consumer);
    }

    // getFoilBufferDirect = direct/GUI (immediate-mode) rendering.

    @Inject(
        method = "getFoilBufferDirect(Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/client/renderer/RenderType;ZZ)Lcom/mojang/blaze3d/vertex/VertexConsumer;",
        at = @At("HEAD"), cancellable = true, require = 0, remap = false
    )
    private static void cg_onFoilBufferDirect_named(MultiBufferSource buffer, RenderType renderType,
            boolean noEntity, boolean withGlint, CallbackInfoReturnable<VertexConsumer> cir) {
        if (cir.isCancelled()) return;
        long started = GlintProfiler.begin();
        VertexConsumer consumer = applyGlint(buffer, renderType, noEntity);
        GlintProfiler.end(GlintProfiler.Stat.ITEM_GLINT, started);
        if (consumer != null) cir.setReturnValue(consumer);
    }

    /** Buffer for a glint layer RenderType: the batched GUI source when the open screen defers its glint
     *  (creative menu, or a screen that armed the batch), else the normal inline buffer. See applyGlint for
     *  which screens defer and where each drains. */
    private static VertexConsumer cg_glintBuf(MultiBufferSource buffer, RenderType rt, boolean guiHud) {
        if (!guiHud) return CustomGlintRenderer.glintBuffer(buffer, rt);
        GlintProfiler.count(GlintProfiler.Stat.FANOUT_LAYERS);
        VertexConsumer vc = CustomGlintRenderer.guiGlintBuffer(rt);
        CustomGlintRenderer.markGlintBuffer(vc);
        return vc;
    }

    // The fast path's two buffers through combine, so the pair is a GlintLink (no per-quad garbage) and a glint
    // buffer that is the base (a Sodium immediate source hands one builder back for both) or one the base request
    // ended collapses to the base. Reused: the list is empty again once combine returns.
    private static final List<VertexConsumer> CG_PAIR = new ArrayList<>(2);

    private static VertexConsumer cg_pair(VertexConsumer glint, VertexConsumer base) {
        CG_PAIR.add(glint);
        CG_PAIR.add(base);
        try {
            VertexConsumer combined = CustomGlintRenderer.combine(CG_PAIR);
            return combined != null ? combined : base;
        } finally {
            CG_PAIR.clear();
        }
    }

    /** Returns a VertexMultiConsumer combining all glint layers + base renderType, or null if no glint. */
    private static VertexConsumer applyGlint(MultiBufferSource buffer, RenderType renderType, boolean isItem) {
        // a glint type asked for by another mod's model (a render pass of its own) comes through here as renderType
        CustomGlintRenderer.adopt(buffer, renderType);
        // During our record-only glow-outline capture re-render, route all foil requests to the
        // bare base buffer. Otherwise vanilla's getFoilBuffer returns a VertexMultiConsumer of
        // (glint, base), and because the capturing buffer source redirects every RenderType to the
        // same underlying builder, the two delegates would share one builder and tear its vertex
        // state (vertex,vertex,color,color,...,endVertex,endVertex). Items that hardcode
        // isFoil()=true (e.g. Ice & Fire's ItemAlchemySword: dragonbone_sword_fire/ice/lightning)
        // tripped this whenever a custom glint+outline was applied: glint worked, outline didn't.
        if (CustomGlintRenderer.IN_OUTLINE.get()) return buffer.getBuffer(renderType);
        ItemStack stack = CustomGlintRenderer.CURRENT_ITEM_STACK.get();
        if (stack == null || CustomGlintRenderer.isInShadowPass()) return null;
        CustomGlint.Data glint = CustomGlint.readForRender(stack);
        if (glint == null) return null;

        // Under a shader pack a flat item's base draws alone and its glint goes in at render() RETURN
        // (cg_drawGlintUnderPack), as on 1.20.1. A fast item writer (Flerovium's) takes a plain item's quads in bulk, but
        // only into a bare builder: joined with the glint layers, the base went through putBulkData a quad at a time
        // and the pack's hook filled its extra elements a vertex at a time, a quarter of the render thread in a world
        // of glinted held items (JFR). Special / 3D items keep the joined path below, they never draw baked quads.
        if (isItem && !CustomGlintRenderer.CURRENT_IS_SPECIAL.get() && CustomGlintRenderer.irisOverridesShaders()) {
            cgGlintAfterRender = true;
            return buffer.getBuffer(renderType);
        }

        // Batch the glint into the private deferred source so many same-config icons draw in ONE endBatch
        // instead of one GuiGraphics.flush() apiece, the dominant GUI cost with the creative tab's many
        // distinct-design icons. Only two cases defer, and BOTH drain immediately after their own icon pass
        // (so the deferred glint's EQUAL depth test still matches the icons' just-committed depth): the
        // CREATIVE menu (drained before the tooltip, see AbstractContainerScreenMixin) and any screen that
        // ARMS the batch around its icon pass and drains right after (guiGlintBatchArmed, the Glint Table's
        // scrollable design + printed palettes, which draw previews AFTER super.render and so have no later
        // drain to rely on).
        //
        // The HUD hotbar (no screen open) does NOT defer: it draws glint inline, in the item's own
        // GuiGraphics.flush(), the same path the survival inventory uses. It used to defer and drain at
        // Gui.render RETURN, a whole HUD after the icons and past Gui.render's closing disableDepthTest; a
        // shader-pack reload left the hotbar's committed depth in a state that late drain read wrong, so the
        // EQUAL glint tested against the wrong depth and vanished until a screen (chat) forced it inline. The
        // ~10 hotbar icons make inline's per-item flush cost irrelevant.
        Screen cgScreen = Minecraft.getInstance().screen;
        boolean guiHud = CustomGlintRenderer.CURRENT_CTX.get() == ItemDisplayContext.GUI
                && (cgScreen instanceof CreativeModeInventoryScreen
                    || CustomGlintRenderer.guiGlintBatchArmed);

        CustomGlint.Layer[] layers = glint.layers();
        float[] buf = CustomGlintRenderer.COLOR_BUF.get();
        // A shield draws its chromatic slick through a sprite-atlas-wrapped buffer that compresses the model
        // UVs, so it needs the shield-sprite scale compensation; the raw-UV trident and flat items do not.
        boolean isShield = stack.is(Items.SHIELD);

        // Fast path, the overwhelmingly common single-layer glint that resolves to ONE glint delegate: any
        // non-simultaneous layer (it animates down to a single colour) or a simultaneous layer with ≤1 colour.
        // Returns the (glint, base) pair through cg_pair, skipping the ArrayList the general multi-delegate path
        // below allocates for every item, every frame.
        if (layers.length == 1 && !CustomGlint.isChromatic(layers[0])) {
            CustomGlint.Layer only = layers[0];
            int[] cols = only.colors();
            if (!only.simultaneous() || cols.length <= 1) {
                int color = only.simultaneous()
                        ? (cols.length == 0 ? 0xFFFFFFFF : cols[0])
                        : CustomGlintRenderer.computeAnimatedColor(glint, 0);
                // Atlased GUI batch: on a many-icon screen with the batch armed (guiHud) and this a flat item
                // icon, route the single glint layer through the ONE shared design-atlas RenderType so every
                // distinct-design icon collapses into a single draw (design/colour/scroll/scale ride the vertex
                // payload). Designs the atlas doesn't hold (overflow / load failure) return null → forGlint below.
                if (guiHud && isItem) {
                    VertexConsumer atlasGlint = CustomGlintRenderer.guiAtlasGlintBuffer(glint, 0, 0, color);
                    if (atlasGlint != null) return cg_pair(atlasGlint, buffer.getBuffer(renderType));
                }
                CustomGlintRenderer.premultiply(buf, color);
                RenderType rt = CustomGlintRenderer.forGlint(glint, 0, buf, isItem, 0);
                if (rt == null) return null;
                VertexConsumer glintBuf = cg_glintBuf(buffer, rt, guiHud);
                // glintBuf==base only when a Sodium immediate source hands back one builder for both; a
                // VertexMultiConsumer can't multiplex a builder against itself, so combine collapses it to the base. A
                // source that isn't a BufferSource and keeps one builder for every type it holds none for ends the
                // glint's builder when asked for the base; writing to it would throw "Not building!", so combine drops
                // it.
                return cg_pair(glintBuf, buffer.getBuffer(renderType));
            }
        }

        // General path: multi-layer, or a simultaneous layer fanning out one draw per colour.
        List<VertexConsumer> list = new ArrayList<>();
        for (int layerIdx = 0; layerIdx < layers.length; layerIdx++) {
            // Procedural chromatic: one shader-driven draw (the palette + seed ride the RenderType), no
            // per-colour fan-out and no texture sampling.
            if (CustomGlint.isChromatic(layers[layerIdx])) {
                // Under a shader pack the chromatic program is hijacked; flat items in every context (world,
                // first-person, GUI) are captured for the post-Iris overlay in cg_captureGlowOutline instead.
                boolean divertedItem = isItem && CustomGlintRenderer.irisOverridesShaders();
                if (!divertedItem) {
                    // Special 3D BEWLR items (shield/trident) take the special-item scale so the in-phase draw
                    // matches the shader-pack overlay; flat/held items keep the atlas/3D scale. The shield's UVs
                    // are sprite-atlas-compressed, so it takes the extra shield-sprite compensation.
                    RenderType crt;
                    if (isShield) {
                        crt = CustomGlintRenderer.forChromaticShieldGlint(glint, layerIdx);
                    } else if (CustomGlintRenderer.CURRENT_IS_SPECIAL.get()) {
                        crt = CustomGlintRenderer.forChromaticSpecialGlint(glint, layerIdx);
                    } else {
                        crt = CustomGlintRenderer.forChromaticGlint(glint, layerIdx, isItem);
                    }
                    if (crt != null) list.add(cg_glintBuf(buffer, crt, guiHud));
                }
                continue;
            }
            // An undyed (empty-palette) non-chromatic layer renders white so the design stays visible without
            // any dye being stored. The animated branch already returns white for empty; default here for the
            // simultaneous fan-out so it draws one white pass instead of nothing.
            int[] colors = layers[layerIdx].colors().length == 0 ? CustomGlintRenderer.WHITE_COLOR : layers[layerIdx].colors();
            if (layers[layerIdx].simultaneous()) {
                for (int i = 0; i < colors.length; i++) {
                    CustomGlintRenderer.premultiply(buf, colors[i]);
                    RenderType rt = CustomGlintRenderer.forGlint(glint, layerIdx, buf, isItem, i);
                    if (rt != null) list.add(cg_glintBuf(buffer, rt, guiHud));
                }
            } else {
                CustomGlintRenderer.premultiply(buf, CustomGlintRenderer.computeAnimatedColor(glint, layerIdx));
                RenderType rt = CustomGlintRenderer.forGlint(glint, layerIdx, buf, isItem, 0);
                if (rt != null) list.add(cg_glintBuf(buffer, rt, guiHud));
            }
        }
        if (list.isEmpty()) return null;
        // The base can repeat a builder we already hold (the "Duplicate delegates" crash the multi-layer Glint
        // Table preview hit); combine drops it.
        list.add(buffer.getBuffer(renderType));
        return CustomGlintRenderer.combine(list);
    }

    // For glowing items, snapshot the item's silhouette (its baked quads + camera-relative pose + light +
    // animated glow colour) so GlowOutlineRenderer can replay it into the mask and ring it. World items
    // (third-person held, dropped, frames, other players) queue for the AFTER_WEATHER drain; the
    // first-person held item queues for the hand-pass drain (drainHeldFp). GUI / inventory / HUD icons are
    // captured in GUI screen space and drained once per GUI context (drainGui) while the GUI ortho matrices are live.
    private static void cg_captureGlowOutline(ItemStack stack, ItemDisplayContext ctx, boolean leftHand,
            PoseStack pose, int light, BakedModel model) {
        // Guard against re-entry from our own special-item re-render (renderStatic below runs render()
        // again, whose RETURN re-enters this method).
        if (CustomGlintRenderer.IN_OUTLINE.get()) return;
        boolean gui = ctx == ItemDisplayContext.GUI;
        // FP-replacing mods (Punchy, First-Person Model) draw the held item with a THIRD_PERSON display
        // context during the first-person hand pass; isFpHand() routes it to the FP held queue (drained
        // under the hand-FOV projection) instead of the world queue.
        boolean firstPerson = !gui && (ctx == ItemDisplayContext.FIRST_PERSON_LEFT_HAND
                || ctx == ItemDisplayContext.FIRST_PERSON_RIGHT_HAND
                || GlowOutlineRenderer.isFpHand());
        if (model == null) return;
        boolean glow = CustomGlint.hasGlowEffect(stack);
        // Under a shader pack a chromatic item can't draw in-phase (hijacked); capture its quads here for the
        // post-Iris overlay drain.
        CustomGlint.Data cgGlint = CustomGlintRenderer.irisOverridesShaders() ? CustomGlint.readForRender(stack) : null;
        boolean chromaPack = cgGlint != null && EntityGlintRender.hasChromaticLayer(cgGlint);
        if (!glow && !chromaPack) return;
        // every queue below drops a shadow-pass capture, after a special item has been drawn again to make it
        if (CustomGlintRenderer.isInShadowPass()) return;
        long started = GlintProfiler.begin();
        try {
            cg_captureFor(stack, ctx, leftHand, pose, light, model, gui, firstPerson, glow, chromaPack ? cgGlint : null);
        } finally {
            GlintProfiler.end(GlintProfiler.Stat.ITEM_GLOW_CAPTURE, started);
        }
    }

    // chromaGlint: the glint whose chromatic layers go to the post-Iris overlay, null when none do.
    private static void cg_captureFor(ItemStack stack, ItemDisplayContext ctx, boolean leftHand, PoseStack pose,
            int light, BakedModel model, boolean gui, boolean firstPerson, boolean glow,
            @Nullable CustomGlint.Data chromaGlint) {
        boolean chromaPack = chromaGlint != null;
        CustomGlint.Data cgGlint = chromaGlint;
        int color = glow ? CustomGlintRenderer.resolveGlowColor(stack) : 0;
        // GUI-only icon anchor (slot centre + on-screen size + texture resolution) for the drain's ring
        // sizing + slot clamp; null for world / first-person (they scissor by silhouette bounds).
        int slot = cg_captureSlot();
        float[] guiAnchor = gui ? cg_guiAnchor(pose, model, CG_ANCHORS.get(slot)) : null;

        // Special / 3D BEWLR items (trident, shield, any isCustomRenderer item) have no baked quads.
        // Re-render the whole item through renderStatic into a record-only buffer (IN_OUTLINE guards
        // recursion + suppresses the glint fan-out), capturing its animated, already-transformed
        // geometry: the proven approach from the pre-purge doItemOutline/doBewlrOutline path.
        if (model.isCustomRenderer()) {
            // Special / 3D BEWLR items (trident, shield): one re-render capture feeds both the glow ring and,
            // under a pack, the chromatic overlay (per captured texture bucket).
            cg_captureSpecialOutline(slot, stack, ctx, leftHand, pose, light, color, guiAnchor, glow,
                    chromaPack ? cgGlint : null);
            return;
        }

        // render() pushed the pose, applied the item's display transform (handleCameraTransforms ->
        // applyTransform) + the (-0.5,-0.5,-0.5) centering, drew the quads, then popped, so pose.last()
        // at this RETURN is the OUTER pose, missing both. Reproduce that exact sequence on a copy so the
        // silhouette matches the item's real on-screen scale and position.
        PoseStack tp = cg_capturePose(slot, pose);
        BakedModel rendered = model.applyTransform(ctx, tp, leftHand);
        tp.translate(-0.5F, -0.5F, -0.5F);
        if (rendered == null || rendered.isCustomRenderer()) return;

        // Trace the item's full real shape (every face, including the 1/16 extrusion rim) so the
        // outline wraps the visible 3D item instead of a single offset sprite plane. The isolated Sodium
        // flicker specks that used to leak past the edge are removed in the composite's morphological-
        // opening guard, not by dropping geometry here.
        List<BakedQuad> quads = CG_QUADS.computeIfAbsent(rendered, ItemRendererMixin::cg_collectQuads);
        if (quads.isEmpty()) return;

        // tp is this capture's own until the frame ends (cg_captureSlot), so the queued job keeps its pose without a copy.
        if (glow) {
            if (gui) {
                // Capture in GUI screen space; the ring is drained once per GUI context (CustomGlintClientInit)
                // so it composites AFTER the icon + its slot background are flushed to the main target, while
                // RenderSystem still holds the GUI ortho projection / modelview the icon was drawn under. The
                // OUTER pose translation is the icon's slot centre (GuiGraphics translated to it before the
                // display transform), and its x-axis scale is the icon's on-screen size (16 GUI px in a slot,
                // 5x that in the wand preview). Pass both so the drain sizes + clamps the ring to the real icon.
                GlowOutlineRenderer.queueGuiItem(quads, tp.last(), light, color, guiAnchor);
            } else if (firstPerson) {
                GlowOutlineRenderer.queueHeldFpItem(quads, tp.last(), light, color);
            } else {
                GlowOutlineRenderer.queueWorldItem(quads, tp.last(), light, color);
            }
        }

        // Chromatic overlay capture: expand the baked quads to camera-relative [x,y,z,u,v] under the item's
        // display transform and queue per chromatic layer. World items drain at renderLevel TAIL; first-person
        // hand items at the hand pass; GUI icons at GuiGraphics.flush, each under the matrices they drew with.
        if (chromaPack) {
            EntityGlintRender.CapturingModelConsumer cap = EntityGlintRender.frameCapture();
            for (BakedQuad q : quads) {
                cap.putBulkData(tp.last(), q, 1.0f, 1.0f, 1.0f, 1.0f, light, OverlayTexture.NO_OVERLAY);
            }
            CustomGlint.Layer[] ls = cgGlint.layers();
            for (int li = 0; li < ls.length; li++) {
                if (!CustomGlint.isChromatic(ls[li])) continue;
                if (gui) GlowOutlineRenderer.queueChromaticItemGui(cap.data, cap.count, cgGlint, li);
                else if (firstPerson) GlowOutlineRenderer.queueChromaticItemFp(cap.data, cap.count, cgGlint, li);
                else GlowOutlineRenderer.queueChromaticItem(cap.data, cap.count, cgGlint, li);
            }
        }
    }

    // The glints drawn after the item itself: a flat item's own glint under a shader pack (see applyGlint), and a trim
    // glint on a trimmed armor item's trim layer. render() popped the display transform, so it is applied again on a
    // copy, as cg_captureFor does.
    private static void cg_glintAfterRender(ItemStack stack, ItemDisplayContext ctx, boolean leftHand, PoseStack pose,
            MultiBufferSource buffer, int light, BakedModel model) {
        if (model == null || model.isCustomRenderer() || CustomGlintRenderer.IN_OUTLINE.get()) return;
        CustomGlint.Data trimGlint = CustomGlint.readTrim(stack);
        CustomGlint.Data packGlint = cgGlintAfterRender ? CustomGlint.readForRender(stack) : null;
        cgGlintAfterRender = false;
        if (trimGlint == null && packGlint == null) return;
        if (CustomGlintRenderer.isInShadowPass()) return;
        PoseStack tp = CG_AFTER_POSE;
        tp.pushPose();
        try {
            tp.last().pose().set(pose.last().pose());
            tp.last().normal().set(pose.last().normal());
            BakedModel rendered = model.applyTransform(ctx, tp, leftHand);
            tp.translate(-0.5F, -0.5F, -0.5F);
            if (rendered == null || rendered.isCustomRenderer()) return;
            if (packGlint != null) {
                long started = GlintProfiler.begin();
                cg_drawGlintUnderPack(packGlint, CG_QUADS.computeIfAbsent(rendered, ItemRendererMixin::cg_collectQuads),
                        tp.last(), light, buffer);
                GlintProfiler.end(GlintProfiler.Stat.ITEM_GLINT, started);
            }
            if (trimGlint != null) {
                List<BakedQuad> trimQuads = CG_TRIM_QUADS.computeIfAbsent(rendered, ItemRendererMixin::cg_trimQuads);
                if (!trimQuads.isEmpty()) cg_drawTrimGlint(trimGlint, trimQuads, tp.last(), light, buffer);
            }
        } finally {
            tp.popPose();
        }
    }

    // Only for the length of one cg_glintAfterRender call; nothing keeps its pose.
    private static final PoseStack CG_AFTER_POSE = new PoseStack();
    // applyGlint left this render's glint for cg_glintAfterRender. Asked there again, a getFoilBuffer call that kept
    // the joined path (another mod's, with isItem false) would be glinted twice.
    private static boolean cgGlintAfterRender;

    // The item's quads into each glint layer's own buffer on the source the base used, in phase: the layers applyGlint
    // would have joined to the base. A chromatic layer is left out, cg_captureGlowOutline queues it for the post-pack
    // overlay.
    private static void cg_drawGlintUnderPack(CustomGlint.Data glint, List<BakedQuad> quads, PoseStack.Pose displayPose,
            int light, MultiBufferSource buffer) {
        if (quads.isEmpty()) return;
        List<VertexConsumer> list = new ArrayList<>();
        CustomGlint.Layer[] layers = glint.layers();
        for (int layerIdx = 0; layerIdx < layers.length; layerIdx++) {
            if (CustomGlint.isChromatic(layers[layerIdx])) continue;
            CustomGlintRenderer.fanLayerBuffers(list, buffer, glint, layerIdx,
                    (l, c, i) -> CustomGlintRenderer.forGlint(glint, l, c, true, i));
        }
        CustomGlintRenderer.writeGlintQuads(list, quads, displayPose, light);
    }

    // The trim layer's quads go once more into the item trim cover, then into each trim glint layer, which
    // EQUAL-tests against the cover's depth (see CustomGlintRenderer.forItemTrimCover). White and NO_OVERLAY, as
    // vanilla draws the trim layer: it has no tint, and an icon shows no hurt or white flash. A chromatic layer is
    // left out under a shader pack, where the in-phase chromatic program is hijacked, as on the worn trim.
    private static void cg_drawTrimGlint(CustomGlint.Data glint, List<BakedQuad> trimQuads, PoseStack.Pose displayPose,
            int light, MultiBufferSource buffer) {
        // The cover first: its fixed buffer has to exist before any trim glint type's, or the first trimmed item
        // flushes its glint ahead of the cover and the EQUAL test finds no lifted depth to land on. Written before
        // any glint buffer is asked for, so a source that shares one builder can't end it under the cover.
        VertexConsumer cover = CustomGlintRenderer.glintBuffer(buffer, CustomGlintRenderer.forItemTrimCover());
        for (BakedQuad quad : trimQuads) {
            cover.putBulkData(displayPose, quad, 1.0F, 1.0F, 1.0F, 1.0F, light, OverlayTexture.NO_OVERLAY);
        }
        List<VertexConsumer> list = new ArrayList<>();
        boolean pack = CustomGlintRenderer.irisOverridesShaders();
        CustomGlint.Layer[] layers = glint.layers();
        for (int layerIdx = 0; layerIdx < layers.length; layerIdx++) {
            if (CustomGlint.isChromatic(layers[layerIdx])) {
                RenderType crt = pack ? null : CustomGlintRenderer.forChromaticItemTrimGlint(glint, layerIdx);
                if (crt != null) list.add(CustomGlintRenderer.glintBuffer(buffer, crt));
                continue;
            }
            CustomGlintRenderer.fanLayerBuffers(list, buffer, glint, layerIdx,
                    (l, c, i) -> CustomGlintRenderer.forItemTrimGlint(glint, l, c, i));
        }
        CustomGlintRenderer.writeGlintQuads(list, trimQuads, displayPose, light);
    }

    // A model's trim layer: the quads drawn from a trims/items/ sprite, the atlas a vanilla armor trim's item
    // overlay comes from (and any mod's that follows it). Per model, like CG_QUADS, and empty for an untrimmed one.
    private static final Map<BakedModel, List<BakedQuad>> CG_TRIM_QUADS = new MapMaker().weakKeys().makeMap();
    private static final String TRIM_SPRITES = "trims/items/";

    private static List<BakedQuad> cg_trimQuads(BakedModel model) {
        List<BakedQuad> trim = new ArrayList<>();
        for (BakedQuad quad : CG_QUADS.computeIfAbsent(model, ItemRendererMixin::cg_collectQuads)) {
            TextureAtlasSprite sprite = quad.getSprite();
            if (sprite != null && sprite.contents().name().getPath().startsWith(TRIM_SPRITES)) trim.add(quad);
        }
        return List.copyOf(trim);
    }

    /** Capture a special / 3D BEWLR item's silhouette by re-rendering it through renderStatic into a
     *  record-only buffer. {@code pose} is the OUTER pose at render() RETURN; renderStatic re-applies the
     *  display transform, so the recorded positions are camera-relative and already include the item's
     *  animation (it lives in the pose the model draws under). IN_OUTLINE prevents recursion and makes
     *  applyGlint route to the bare (recording) buffer instead of fanning out glint layers.
     *
     *  <p>The capture buckets vertices by the texture each RenderType draws through, so the silhouette traces
     *  the item's REAL shape via that texture's alpha (a trident traces the trident, not its square model
     *  hull; an EK/IaF custom item traces its sprite, not the no-texture model parts). Textureless RTs fall
     *  back to a white fill. queueGroups routes each bucket to the world / FP / GUI drain by {@code ctx}. */
    private static void cg_captureSpecialOutline(int slot, ItemStack stack, ItemDisplayContext ctx, boolean leftHand,
            PoseStack pose, int light, int color, float[] guiAnchor, boolean glow, CustomGlint.Data chromaGlint) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        // The capture copies what it records, so nothing keeps this pose past the re-render.
        PoseStack tp = cg_capturePose(slot, pose);
        // One per thread: IN_OUTLINE stops the re-render below from capturing again, and every queue path copies.
        GlowOutlineRenderer.CapturingBufferSource cap = CG_SPECIAL_CAPTURE.get().reset(null);
        CustomGlintRenderer.IN_OUTLINE.set(true);
        try {
            mc.getItemRenderer().renderStatic(mc.player, stack, ctx, leftHand, tp, cap, mc.level,
                    LightTexture.FULL_BRIGHT, OverlayTexture.NO_OVERLAY, 0);
        } finally {
            CustomGlintRenderer.IN_OUTLINE.set(false);
        }
        if (glow) cap.queueGroups(color, ctx, guiAnchor);
        if (chromaGlint != null) cap.queueChromaticGroups(chromaGlint, ctx);
    }

    /** Icon anchor for the GUI glow drain: {@code [x,y,z]} = the OUTER pose translation (the slot/preview
     *  centre, before the model's display transform), {@code [3]} = the icon's nominal half-size in GUI px
     *  (½ the pose x-axis scale; 8 for a 16-px slot, 40 for the 5x wand preview), {@code [4]} = the item
     *  texture's resolution in px (16 / 32 / 64…), read from the model's particle sprite. The drain sizes the
     *  ring per TEXTURE pixel, so a 32x32 or 64x64 item doesn't get a ring twice/four times too thick. */
    // A glowing item's capture pose and GUI anchor, one slot per capture this frame. A queued job keeps both until its
    // drain, and every glow and chromatic queue is drained or dropped by the next frame start, so the slots are handed
    // out again from the first one each frame. A new PoseStack and anchor per glowing item was about 470 bytes a
    // frame per icon (item.glowCapture 42 KB for 90 glowing icons; 1.20.1 4.2).
    private static final List<PoseStack> CG_POSES = new ArrayList<>();
    private static final List<float[]> CG_ANCHORS = new ArrayList<>();
    private static int cgSlotsUsed, cgSlotsFrame = -1;

    private static int cg_captureSlot() {
        int frame = CustomGlintRenderer.glintFrame();
        if (frame != cgSlotsFrame) {
            // past a crowd, let the spares go rather than keep them for the session
            for (int i = CG_POSES.size() - 1; i >= Math.max(64, cgSlotsUsed); i--) {
                CG_POSES.remove(i);
                CG_ANCHORS.remove(i);
            }
            cgSlotsFrame = frame;
            cgSlotsUsed = 0;
        }
        if (cgSlotsUsed == CG_POSES.size()) {
            CG_POSES.add(new PoseStack());
            CG_ANCHORS.add(new float[5]);
        }
        return cgSlotsUsed++;
    }

    // The slot's PoseStack back at one pose, holding pose's top.
    private static PoseStack cg_capturePose(int slot, PoseStack pose) {
        PoseStack tp = CG_POSES.get(slot);
        while (!tp.clear()) tp.popPose();
        tp.setIdentity();
        tp.last().pose().set(pose.last().pose());
        tp.last().normal().set(pose.last().normal());
        return tp;
    }

    private static float[] cg_guiAnchor(PoseStack pose, BakedModel model, float[] out) {
        Matrix4f m = pose.last().pose();
        float sx = (float) Math.sqrt(m.m00() * m.m00() + m.m01() * m.m01() + m.m02() * m.m02());
        float texRes = 16.0f;
        try {
            TextureAtlasSprite sp = model.getParticleIcon();
            if (sp != null && sp.contents() != null && sp.contents().width() > 0) texRes = sp.contents().width();
        } catch (Throwable ignored) {
            // Some modded models throw from the no-data getParticleIcon(); fall back to 16.
        }
        out[0] = m.m30(); out[1] = m.m31(); out[2] = m.m32(); out[3] = sx * 0.5f; out[4] = texRes;
        return out;
    }

    private static final ThreadLocal<GlowOutlineRenderer.CapturingBufferSource> CG_SPECIAL_CAPTURE =
            ThreadLocal.withInitial(() -> new GlowOutlineRenderer.CapturingBufferSource(null));

    // A glowing item's quads, kept per baked model: collecting them builds a list per item per frame, and with the
    // seed fixed below a model hands back the same quads every time. Weak keys compare by identity, and a resource
    // reload's new models replace the old.
    private static final Map<BakedModel, List<BakedQuad>> CG_QUADS = new MapMaker().weakKeys().makeMap();

    private static final ThreadLocal<RandomSource> CG_QUAD_RANDOM = ThreadLocal.withInitial(RandomSource::create);

    private static List<BakedQuad> cg_collectQuads(BakedModel model) {
        List<BakedQuad> out = new ArrayList<>();
        RandomSource random = CG_QUAD_RANDOM.get(); // reseeded before every getQuads, so one per thread is enough
        for (Direction dir : Direction.values()) {
            // 42L is vanilla ItemRenderer's fixed getQuads seed. Reusing it means a model that varies its
            // quads by random (connected textures, weighted variants) hands back the same set it just drew.
            random.setSeed(42L);
            out.addAll(model.getQuads(null, dir, random));
        }
        random.setSeed(42L);
        out.addAll(model.getQuads(null, null, random));
        return List.copyOf(out);
    }

}
