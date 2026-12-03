package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.util.RandomSource;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.GlintQuads;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;
import net.tunamods.customglint.common.client.GnetumHudCompat;
import net.minecraftforge.client.model.IQuadTransformer;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.google.common.collect.MapMaker;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

@Mixin(ItemRenderer.class)
public class ItemRendererMixin {

    @Inject(method = "m_115143_", at = @At("HEAD"), require = 0)
    private void cg_captureStack_srg(ItemStack pItemStack, ItemDisplayContext pDisplayContext,
            boolean pLeftHand, PoseStack pPoseStack, MultiBufferSource pBuffer,
            int pCombinedLight, int pCombinedOverlay, BakedModel pModel, CallbackInfo ci) {
        cg_onRenderHead(pItemStack, pDisplayContext, pLeftHand, pPoseStack, pBuffer, pCombinedLight, pCombinedOverlay, pModel);
    }

    /** Named target: captures the stack before render begins (dev/deobf environments). */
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
        // Flat or special is kept beside the stack because applyGlint needs it and is handed no model.
        CustomGlintRenderer.pushItem(stack, model != null && !model.isCustomRenderer());
        if (ctx == ItemDisplayContext.GUI && (CustomGlint.readCached(stack) != null || CustomGlint.isGlowing(stack))) {
            GnetumHudCompat.disableHudCachingForCurrentElement();
        }
    }

    // Stack clear (RETURN)

    /** SRG target: captures the glow-outline silhouette, then clears the captured stack. */
    @Inject(method = "m_115143_", at = @At("RETURN"), require = 0)
    private void cg_clearStack_srg(ItemStack pItemStack, ItemDisplayContext pDisplayContext,
            boolean pLeftHand, PoseStack pPoseStack, MultiBufferSource pBuffer,
            int pCombinedLight, int pCombinedOverlay, BakedModel pModel, CallbackInfo ci) {
        cg_onRenderReturn(pItemStack, pDisplayContext, pLeftHand, pPoseStack, pBuffer, pCombinedLight, pModel);
    }

    @Inject(
        method = "render(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;ZLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;IILnet/minecraft/client/resources/model/BakedModel;)V",
        at = @At("RETURN"), require = 0, remap = false
    )
    private void cg_clearStack_named(ItemStack pItemStack, ItemDisplayContext pDisplayContext,
            boolean pLeftHand, PoseStack pPoseStack, MultiBufferSource pBuffer,
            int pCombinedLight, int pCombinedOverlay, BakedModel pModel, CallbackInfo ci) {
        cg_onRenderReturn(pItemStack, pDisplayContext, pLeftHand, pPoseStack, pBuffer, pCombinedLight, pModel);
    }

    // Two things happen at render() RETURN, and both need the item's display pose: the glow-outline capture and,
    // under a shader pack, the glint itself. render() pushed the pose, applied the item's display transform
    // (handleCameraTransforms, then applyTransform) + the (-0.5,-0.5,-0.5) centering, drew the quads, then popped,
    // so pose.last() at this RETURN is the outer pose, missing both. That sequence is reproduced once here, on a
    // copy, and both users read it.
    private static void cg_onRenderReturn(ItemStack stack, ItemDisplayContext ctx, boolean leftHand,
            PoseStack pose, MultiBufferSource buffer, int light, BakedModel model) {
        try {
            cg_afterRender(stack, ctx, leftHand, pose, buffer, light, model);
        } finally {
            CustomGlintRenderer.popItem();
        }
    }

    // Reused for an item that only needs its pose for the length of this call. A glow capture keeps its pose
    // until the drain, so it gets a PoseStack of its own.
    private static final PoseStack CG_SCRATCH_POSE = new PoseStack();

    private static void cg_afterRender(ItemStack stack, ItemDisplayContext ctx, boolean leftHand,
            PoseStack pose, MultiBufferSource buffer, int light, BakedModel model) {
        // Our own special-item re-render runs render() again.
        if (model == null || CustomGlintRenderer.IN_OUTLINE.get()) return;
        boolean glowing = CustomGlint.isGlowing(stack);
        boolean special = model.isCustomRenderer();
        CustomGlint.Data packGlint = !special && CustomGlintRenderer.isShaderPackActive()
                && !CustomGlintRenderer.isInShadowPass() ? CustomGlint.readCached(stack) : null;
        // The tag read before the shadow-pass check: it runs for every flat item, the check is a call into Iris.
        CustomGlint.Data trimGlint = special ? null : CustomGlint.readTrimCached(stack);
        if (trimGlint != null && CustomGlintRenderer.isInShadowPass()) trimGlint = null;
        if (!glowing && packGlint == null && trimGlint == null) return;

        boolean gui = ctx == ItemDisplayContext.GUI;
        float[] guiAnchor = glowing && gui ? cg_guiAnchor(pose, model) : null;

        if (special) {
            long started = GlintProfiler.begin();
            cg_captureSpecialOutline(stack, ctx, leftHand, pose, CustomGlintRenderer.resolveGlowColor(stack), guiAnchor);
            GlintProfiler.end(GlintProfiler.Stat.ITEM_GLOW_CAPTURE, started);
            return;
        }

        PoseStack tp = glowing ? new PoseStack() : CG_SCRATCH_POSE;
        if (!glowing) tp.pushPose();
        try {
            tp.last().pose().set(pose.last().pose());
            tp.last().normal().set(pose.last().normal());
            BakedModel rendered;
            try {
                rendered = model.applyTransform(ctx, tp, leftHand);
            } catch (Throwable ignored) {
                // Some modded models throw from applyTransform.
                return;
            }
            tp.translate(-0.5F, -0.5F, -0.5F);
            if (rendered == null || rendered.isCustomRenderer()) return;
            List<BakedQuad> quads = cg_collectQuads(rendered);
            if (quads.isEmpty()) return;

            if (glowing) {
                long started = GlintProfiler.begin();
                cg_queueGlow(stack, ctx, gui, quads, tp.last(), light, guiAnchor);
                GlintProfiler.end(GlintProfiler.Stat.ITEM_GLOW_CAPTURE, started);
            }
            if (packGlint != null) {
                long started = GlintProfiler.begin();
                cg_drawGlintUnderPack(packGlint, quads, tp.last(), light, buffer);
                GlintProfiler.end(GlintProfiler.Stat.ITEM_PACK_GLINT, started);
            }
            if (trimGlint != null) cg_drawTrimGlint(trimGlint, cg_trimQuads(rendered, quads), tp.last(), light, buffer);
        } finally {
            if (!glowing) tp.popPose();
        }
    }

    private static void cg_queueGlow(ItemStack stack, ItemDisplayContext ctx, boolean gui, List<BakedQuad> quads,
            PoseStack.Pose displayPose, int light, float[] guiAnchor) {
        int color = CustomGlintRenderer.resolveGlowColor(stack);
        // displayPose is the top of a PoseStack made for this capture and never popped/reused, so it is a
        // stable object safe to hand off (1.20.1 has no PoseStack.Pose#copy()).
        if (gui) {
            GlowOutlineRenderer.queueGuiItem(quads, displayPose, light, color, guiAnchor);
            return;
        }
        boolean firstPerson = ctx == ItemDisplayContext.FIRST_PERSON_LEFT_HAND
                || ctx == ItemDisplayContext.FIRST_PERSON_RIGHT_HAND
                || GlowOutlineRenderer.isFpHand();
        Matrix4f modelView = GlowOutlineRenderer.liveModelView();
        if (firstPerson) GlowOutlineRenderer.queueHeldFpItem(quads, displayPose, modelView, light, color);
        else GlowOutlineRenderer.queueWorldItem(quads, displayPose, modelView, light, color);
    }

    // Under an active shaderpack a flat item's glint is never combined with the base in-phase (see applyGlint:
    // the base draws alone so Embeddium's bulk encoder can't drop it when a chromatic draw flips it on for the
    // frame; the "everything glinted fills solid" bug, hotbar included). The glint is drawn here instead, into
    // its own buffer on the same MultiBufferSource the base used. Being a lone buffer rather than a multi with
    // the base is what keeps the base's writes safe.
    //
    // Draw in-phase, never defer to a post-composite replay. A replay runs after Iris finalizes,
    // where Iris's override gate is false, so it binds our program, which applies no TAA jitter. Packs that
    // jitter gbuffer vertices (BSL: TAAJitter(gl_Position.xy, gl_Position.w) in gbuffers_hand/gbuffers_entities;
    // Bliss: offsets[framemod8] * gl_Position.w * texelSize) leave jittered depth in the buffer, and these RTs
    // test EQUAL against it. The un-jittered replay then misses nearly every fragment and reads as static under
    // the item. Complementary's gbuffers_* are plain ftransform() (its TAA is reprojection-only, in composite),
    // so the replay only ever looked right there. In-phase the draw takes the pack's own GLINT program and the
    // same jitter as the base, so EQUAL matches. That is why chromatic was never affected.
    //
    // Covers the first-person hand: drawing in-phase into the live buffer means the hand pass's own projection
    // is already current, which is the whole reason the hand needed exempting while this was a replay.
    // Flat items only. Special / 3D BEWLR items keep the multi path in applyGlint.
    //
    // The glint colour rides the RenderType's ColorModulator; the vertex colour written here is ignored.
    //
    // The quads are transformed once (GlintQuads) and that is written to every layer, rather than putBulkData
    // per quad per layer. Embeddium's putBulkData intrinsic only takes BLOCK / NEW_ENTITY builders, and a glint
    // builder is POSITION_TEX, so each call fell through to vanilla's: two arrays, a Vector3f and an IntBuffer
    // view per quad, a Vector4f per vertex, and the same transform again for every layer. That was about 3 KB of
    // garbage per layer per item, 17 MB a frame for a chest of 8x8 simultaneous trims.
    private static void cg_drawGlintUnderPack(CustomGlint.Data glint, List<BakedQuad> quads,
            PoseStack.Pose displayPose, int light, MultiBufferSource buffer) {
        List<RenderType> types = CustomGlintRenderer.glintTypes(glint, CustomGlintRenderer.ITEM_FLAT);
        if (types.isEmpty()) return;
        int end = GlintQuads.transform(quads, displayPose);
        for (int i = 0; i < types.size(); i++) {
            GlintQuads.write(CustomGlintRenderer.glintBuffer(buffer, types.get(i)), end, light);
        }
    }

    // The trim layer's quads go once more into the item trim cover, then into each trim glint layer, which EQUAL-tests
    // against the cover's depth (see CustomGlintRenderer.forItemTrimCover). White and NO_OVERLAY, as vanilla draws the
    // trim layer: it has no tint, and an icon shows no hurt or white flash.
    private static void cg_drawTrimGlint(CustomGlint.Data glint, List<BakedQuad> trimQuads, PoseStack.Pose displayPose,
            int light, MultiBufferSource buffer) {
        if (trimQuads.isEmpty()) return;
        // The cover first: its fixed buffer has to exist before any trim glint type's, or the first trimmed item
        // flushes its glint ahead of the cover and the EQUAL test finds no lifted depth to land on.
        RenderType coverType = CustomGlintRenderer.forItemTrimCover();
        List<RenderType> types = CustomGlintRenderer.glintTypes(glint, CustomGlintRenderer.ITEM_TRIM);
        if (types.isEmpty()) return;
        VertexConsumer cover = CustomGlintRenderer.glintBuffer(buffer, coverType);
        for (BakedQuad quad : trimQuads) {
            cover.putBulkData(displayPose, quad, 1.0F, 1.0F, 1.0F, light, OverlayTexture.NO_OVERLAY);
        }
        int end = GlintQuads.transform(trimQuads, displayPose);
        for (int i = 0; i < types.size(); i++) GlintQuads.write(CustomGlintRenderer.glintBuffer(buffer, types.get(i)), end, light);
    }

    // A model's trim layer: the quads drawn from a trims/items/ sprite, the atlas a vanilla armor trim's item
    // overlay comes from (and any mod's that follows it). Per model, like CG_QUADS, and empty for an untrimmed one.
    private static final Map<BakedModel, List<BakedQuad>> CG_TRIM_QUADS = new MapMaker().weakKeys().makeMap();
    private static final String TRIM_SPRITES = "trims/items/";

    private static List<BakedQuad> cg_trimQuads(BakedModel model, List<BakedQuad> quads) {
        List<BakedQuad> cached = CG_TRIM_QUADS.get(model);
        if (cached != null) return cached;
        List<BakedQuad> trim = new ArrayList<>();
        for (BakedQuad quad : quads) {
            TextureAtlasSprite sprite = quad.getSprite();
            if (sprite != null && sprite.contents().name().getPath().startsWith(TRIM_SPRITES)) trim.add(quad);
        }
        List<BakedQuad> out = Collections.unmodifiableList(trim);
        CG_TRIM_QUADS.put(model, out);
        return out;
    }

    // A special item has no baked quads, so it is re-rendered into a recorder. pose is the outer pose at render()
    // RETURN; renderStatic re-applies the display transform, so the recording includes the item's animation
    // (riptide spin, block tilt). Vertices are bucketed by texture, so the ring follows each texture's alpha: a
    // trident rings the trident, not its square hull.
    private static void cg_captureSpecialOutline(ItemStack stack, ItemDisplayContext ctx, boolean leftHand,
            PoseStack pose, int color, float[] guiAnchor) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        Matrix4f modelView = GlowOutlineRenderer.liveModelView();
        PoseStack tp = CG_SCRATCH_POSE;
        tp.pushPose();
        GlowOutlineRenderer.CapturingBufferSource cap = GlowOutlineRenderer.specialCapture();
        CustomGlintRenderer.IN_OUTLINE.set(true);
        try {
            tp.last().pose().set(pose.last().pose());
            tp.last().normal().set(pose.last().normal());
            mc.getItemRenderer().renderStatic(mc.player, stack, ctx, leftHand, tp, cap, mc.level,
                    LightTexture.FULL_BRIGHT, OverlayTexture.NO_OVERLAY, 0);
        } catch (Throwable ignored) {
            // A throwing BEWLR (modded special renderer) must skip the glow capture, not crash the item render.
            return;
        } finally {
            CustomGlintRenderer.IN_OUTLINE.set(false);
            tp.popPose();
        }
        cap.queueGroups(color, modelView, ctx, guiAnchor);
    }

    /** Icon anchor for the GUI glow drain: {@code [x,y,z]} = the OUTER pose translation (the slot/preview
     *  centre, before the model's display transform), {@code [3]} = the icon's nominal half-size in GUI px
     *  (½ the pose x-axis scale; 8 for a 16-px slot, 40 for the 5x wand preview), {@code [4]} = the item
     *  texture's resolution in px (16 / 32 / 64…), read from the model's particle sprite. The drain sizes the
     *  ring per TEXTURE pixel, so a 32x32 / 64x64 item doesn't get a ring twice / four times too thick. */
    private static float[] cg_guiAnchor(PoseStack pose, BakedModel model) {
        Matrix4f m = pose.last().pose();
        float sx = (float) Math.sqrt(m.m00() * m.m00() + m.m01() * m.m01() + m.m02() * m.m02());
        float texRes = 16.0f;
        try {
            TextureAtlasSprite sp = model.getParticleIcon();
            if (sp != null && sp.contents() != null && sp.contents().width() > 0) texRes = sp.contents().width();
        } catch (Throwable ignored) {
            // Some modded models throw from the no-data getParticleIcon(); fall back to 16.
        }
        return new float[]{ m.m30(), m.m31(), m.m32(), sx * 0.5f, texRes };
    }

    private static final ThreadLocal<RandomSource> CG_QUAD_RANDOM = ThreadLocal.withInitial(RandomSource::create);

    // A model's quads per model, since both callers ask every frame for every glinted (under a pack) or glowing
    // item, and the answer depends on nothing but the model: no ModelData, and the same seed each time. Weak
    // (identity) keys, so the models a resource reload replaces leave with it. Never edited after it's put.
    private static final Map<BakedModel, List<BakedQuad>> CG_QUADS = new MapMaker().weakKeys().makeMap();

    // All directions and the general bucket, so the silhouette includes the 1/16 extrusion rim.
    private static List<BakedQuad> cg_collectQuads(BakedModel model) {
        List<BakedQuad> cached = CG_QUADS.get(model);
        if (cached != null) return cached;
        // not List.copyOf, which throws on a null a modded model might hand back
        List<BakedQuad> quads = Collections.unmodifiableList(cg_readQuads(model));
        CG_QUADS.put(model, quads);
        return quads;
    }

    private static List<BakedQuad> cg_readQuads(BakedModel model) {
        List<BakedQuad> out = new ArrayList<>();
        RandomSource random = CG_QUAD_RANDOM.get();
        // Fixed seed per bucket: vanilla getQuads seeds the same way, so quad selection stays deterministic.
        try {
            for (Direction dir : Direction.values()) {
                random.setSeed(42L);
                out.addAll(model.getQuads(null, dir, random));
            }
            random.setSeed(42L);
            out.addAll(model.getQuads(null, null, random));
        } catch (Throwable ignored) {
            // Some modded models throw from getQuads(null, ...); use whatever was collected.
        }
        return out;
    }

    // getFoilBuffer intercepts
    // getFoilBuffer = batched rendering (world items, item frames). @Inject stacks; isCancelled() yields.

    /** SRG target: intercepts getFoilBuffer in obfuscated environments. */
    @Inject(method = "m_115211_", at = @At("HEAD"), cancellable = true, require = 0)
    private static void cg_onFoilBuffer_srg(MultiBufferSource buffer, RenderType renderType,
            boolean isItem, boolean hasFoil, CallbackInfoReturnable<VertexConsumer> cir) {
        cg_foil(buffer, renderType, isItem, cir);
    }

    @Inject(
        method = "getFoilBuffer(Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/client/renderer/RenderType;ZZ)Lcom/mojang/blaze3d/vertex/VertexConsumer;",
        at = @At("HEAD"), cancellable = true, require = 0, remap = false
    )
    private static void cg_onFoilBuffer_named(MultiBufferSource buffer, RenderType renderType,
            boolean isItem, boolean hasFoil, CallbackInfoReturnable<VertexConsumer> cir) {
        cg_foil(buffer, renderType, isItem, cir);
    }

    @Inject(method = "m_115222_", at = @At("HEAD"), cancellable = true, require = 0)
    private static void cg_onFoilBufferDirect_srg(MultiBufferSource buffer, RenderType renderType,
            boolean noEntity, boolean withGlint, CallbackInfoReturnable<VertexConsumer> cir) {
        cg_foil(buffer, renderType, noEntity, cir);
    }

    @Inject(
        method = "getFoilBufferDirect(Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/client/renderer/RenderType;ZZ)Lcom/mojang/blaze3d/vertex/VertexConsumer;",
        at = @At("HEAD"), cancellable = true, require = 0, remap = false
    )
    private static void cg_onFoilBufferDirect_named(MultiBufferSource buffer, RenderType renderType,
            boolean noEntity, boolean withGlint, CallbackInfoReturnable<VertexConsumer> cir) {
        cg_foil(buffer, renderType, noEntity, cir);
    }

    private static void cg_foil(MultiBufferSource buffer, RenderType renderType, boolean isItem,
            CallbackInfoReturnable<VertexConsumer> cir) {
        if (cir.isCancelled()) return; // another mod's HEAD inject answered first
        VertexConsumer consumer = applyGlint(buffer, renderType, isItem);
        if (consumer != null) cir.setReturnValue(consumer);
    }

    /** Returns a VertexMultiConsumer combining all glint layers + base renderType, or null if no glint. */
    private static VertexConsumer applyGlint(MultiBufferSource buffer, RenderType renderType, boolean isItem) {
        // a glint type asked for by another mod's model (a render pass of its own) comes through here as renderType
        CustomGlintRenderer.adopt(buffer, renderType);
        if (CustomGlintRenderer.IN_OUTLINE.get()) return buffer.getBuffer(renderType);
        ItemStack stack = CustomGlintRenderer.currentItem();
        if (stack == null) return null;
        CustomGlint.Data glint = CustomGlint.readCached(stack);
        if (glint == null) return null;

        // Under an active shaderpack, never combine the base with our glint in a VertexMultiConsumer here:
        // Embeddium's bulk vertex encoder (which a chromatic entity/item draw flips on for the whole frame,
        // world and the GUI that renders after it) mangles the stream when our foreign glint delegate shares a
        // multi with the base. The base can lose its texture, and the glint samples one texel and fills with a
        // solid colour. Return the base alone so it always renders clean; the glint is drawn separately in
        // cg_drawGlintUnderPack at render() RETURN.
        //
        // This covers the first-person hand too: cg_drawGlintUnderPack draws in-phase into this same buffer under
        // the hand pass's live projection. Left on the multi path, the hand hits the encoder bug and the design
        // samples flat, a solid tint over the item.
        //
        // Special / 3D BEWLR items are the exception: they draw through renderToBuffer, never the bulk quad
        // encoder, so the multi is safe for them. And cg_drawGlintUnderPack skips custom renderers, so routing
        // them there would drop their glint entirely rather than fix it. The exception holds everywhere, not just
        // in the hand: the vanilla foil is already hidden for a glinted stack, so a trident or shield sent there
        // would show no glint at all.
        if (CustomGlintRenderer.isShaderPackActive() && CustomGlintRenderer.currentItemFlat()) {
            return buffer.getBuffer(renderType);
        }

        long started = GlintProfiler.begin();
        VertexConsumer combined = CustomGlintRenderer.withGlint(buffer, glint,
                isItem ? CustomGlintRenderer.ITEM_FLAT : CustomGlintRenderer.ITEM_MODEL, renderType);
        GlintProfiler.end(GlintProfiler.Stat.ITEM_GLINT, started);
        return combined;
    }

}
