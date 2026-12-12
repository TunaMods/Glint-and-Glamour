package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.entity.layers.HumanoidArmorLayer;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.armortrim.ArmorTrim;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.client.ClientHooks;
import net.neoforged.neoforge.client.extensions.common.IClientItemExtensions;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;

/** Intercepts HumanoidArmorLayer: a HEAD context + a {@code renderModel} {@link WrapOperation} tee the vanilla
 *  base-armor draw to capture the glow silhouette in-phase (no re-render, eliminating up to 4 extra model
 *  walks per armored entity per frame), and the RETURN {@link Inject} draws the custom glint, on vanilla +
 *  modded armor. */
@Mixin(HumanoidArmorLayer.class)
public class HumanoidArmorLayerMixin {

    // Per-piece glow capture context, set at renderArmorPiece HEAD and consumed by the renderModel tee
    // (which fires once per material layer, we tee only the first = the base shape layer 0). Render-thread
    // only; renderArmorPiece calls renderModel synchronously so the threadlocal handoff is safe.
    private static final ThreadLocal<EntityGlintRender.OutlineSpec> CG_ARMOR_SPEC = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> CG_ARMOR_RECORDED = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /** HEAD of renderArmorPiece (12-arg overload, the one render() invokes per slot): resolve the glow
     *  capture spec for this piece (or null when it doesn't glow) so the renderModel tee below knows whether
     *  to record. */
    @Inject(
        method = "renderArmorPiece(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/entity/EquipmentSlot;ILnet/minecraft/client/model/HumanoidModel;FFFFFF)V",
        at = @At("HEAD"), require = 0, remap = false
    )
    private void cg_armorOutlineCtx_named(PoseStack pPoseStack, MultiBufferSource pBuffer,
            LivingEntity entity, EquipmentSlot slot, int pPackedLight, HumanoidModel pModel,
            float limbSwing, float limbSwingAmount, float partialTick, float ageInTicks,
            float netHeadYaw, float headPitch, CallbackInfo ci) {
        GlintProfiler.enter(GlintProfiler.Stat.ARMOR_PIECE);
        CG_ARMOR_RECORDED.set(Boolean.FALSE);
        CG_ARMOR_SPEC.set(null);
        if (entity.isInvisible()) return;
        ItemStack stack = entity.getItemBySlot(slot);
        if (stack.isEmpty() || !(stack.getItem() instanceof ArmorItem) || !CustomGlint.hasGlowEffect(stack)) return;
        if (CustomGlintRenderer.armorGlintedElsewhere(stack)) return;
        ResourceLocation tex = EntityGlintRender.armorTexture(entity, stack, slot);
        if (tex != null) {
            CG_ARMOR_SPEC.set(new EntityGlintRender.OutlineSpec(entity, tex,
                    CustomGlintRenderer.resolveGlowColor(stack), GlowOutlineRenderer.CAT_ARMOR, 0));
        }
    }

    /** Tee the base-armor draw inside renderModel (the Model-typed overload that actually draws). Forwards
     *  every layer; records only the FIRST drawn layer (= material layer 0, the base shape whose texture the
     *  spec uses). Captures the glow silhouette in the same walk vanilla draws the armor with. */
    @WrapOperation(
        method = "renderModel(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILnet/minecraft/client/model/Model;ILnet/minecraft/resources/ResourceLocation;)V",
        at = @At(value = "INVOKE",
                 target = "Lnet/minecraft/client/model/Model;renderToBuffer(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;III)V"),
        require = 0, remap = false
    )
    private void cg_teeArmorBaseOutline_named(Model model, PoseStack pose, VertexConsumer vc,
            int light, int overlay, int color, Operation<Void> original) {
        EntityGlintRender.OutlineSpec spec = CG_ARMOR_SPEC.get();
        if (spec == null || CG_ARMOR_RECORDED.get()) {
            original.call(model, pose, vc, light, overlay, color);
            return;
        }
        CG_ARMOR_RECORDED.set(Boolean.TRUE);
        EntityGlintRender.teeOutline(vc, spec, c -> original.call(model, pose, c, light, overlay, color));
    }

    /**
     * RETURN of renderArmorPiece. Targets the 12-arg overload, the one
     * HumanoidArmorLayer.render() invokes per slot. The 6-arg overload is a @Deprecated
     * Neo back-compat shim that vanilla never calls; injecting there silently no-ops, which is
     * why armor showed no glint or glow while items rendered fine.
     */
    @Inject(
        method = "renderArmorPiece(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/entity/EquipmentSlot;ILnet/minecraft/client/model/HumanoidModel;FFFFFF)V",
        at = @At("RETURN"), require = 0, remap = false
    )
    private void cg_armorGlint_named(PoseStack pPoseStack, MultiBufferSource pBuffer,
            LivingEntity pLivingEntity, EquipmentSlot pSlot, int pPackedLight,
            HumanoidModel pModel, float limbSwing, float limbSwingAmount, float partialTick,
            float ageInTicks, float netHeadYaw, float headPitch, CallbackInfo ci) {
        applyArmorGlint((HumanoidArmorLayer<?, ?, ?>) (Object) this,
                pPoseStack, pBuffer, pLivingEntity, pSlot, pPackedLight, pModel);
        // Drop the per-piece capture context so it doesn't pin the entity reference between renders. Set, not
        // removed: a set after a remove makes a new thread-local entry, every armor piece every frame.
        CG_ARMOR_SPEC.set(null);
        CG_ARMOR_RECORDED.set(Boolean.FALSE);
        GlintProfiler.exit(GlintProfiler.Stat.ARMOR_PIECE);
    }

    private static void applyArmorGlint(HumanoidArmorLayer<?, ?, ?> layer,
            PoseStack poseStack, MultiBufferSource buffer,
            LivingEntity entity, EquipmentSlot slot, int packedLight, HumanoidModel model) {
        ItemStack stack = entity.getItemBySlot(slot);
        if (stack.isEmpty() || !(stack.getItem() instanceof ArmorItem armor)) return;
        if (CustomGlintRenderer.isInShadowPass()) return;
        if (CustomGlintRenderer.armorGlintedElsewhere(stack)) return;
        CustomGlint.Data glint = CustomGlint.readForRender(stack);
        CustomGlint.Data trimGlint = CustomGlint.readTrim(stack);
        if (glint == null && trimGlint == null) return; // glow outline is captured by the renderModel tee above
        long started = GlintProfiler.begin();
        try {
            drawArmorGlint(glint, trimGlint, armor, poseStack, buffer, entity, slot, packedLight, model, stack);
        } finally {
            GlintProfiler.end(GlintProfiler.Stat.ARMOR_GLINT, started);
        }
    }

    private static void drawArmorGlint(@Nullable CustomGlint.Data glint, @Nullable CustomGlint.Data trimGlint,
            ArmorItem armor, PoseStack poseStack, MultiBufferSource buffer, LivingEntity entity, EquipmentSlot slot,
            int packedLight, HumanoidModel model, ItemStack stack) {
        Model rendererModel = IClientItemExtensions.of(stack).getGenericArmorModel(entity, stack, slot, model);
        // A buggy/non-standard IClientItemExtensions can return null here; fall back to the vanilla
        // model passed in rather than NPE out of the inject into HumanoidArmorLayer.render (hard crash).
        if (rendererModel == null) rendererModel = model;

        // A trim with a glint of its own keeps the piece's glint off it: the trim is drawn again over that glint
        // (forTrimCover), and the trim glint goes on the cover alone. A trim without one takes the piece's glint
        // like the rest of the piece, as it does on the item. Vanilla draws the trim only for a piece in its own slot.
        ArmorTrim trim = trimGlint != null && armor.getEquipmentSlot() == slot ? stack.get(DataComponents.TRIM) : null;
        TextureAtlasSprite trimSprite = trim != null ? trimSprite(trim, armor, slot) : null;
        boolean pack = CustomGlintRenderer.irisOverridesShaders();
        // The entity glint wrapper isn't a BufferSource; the flushes below need the real one under it.
        MultiBufferSource.BufferSource source =
                EntityGlintRender.unwrap(buffer) instanceof MultiBufferSource.BufferSource bs ? bs : null;
        // The flushes order a trimmed piece's draws: armor, its glint, the cover, the trim glint. In the level pass's
        // main source the batch end already does that: it ends the shared batch (the armor) before any fixed buffer,
        // and fixed buffers go in insertion order, where the cover (permanent, made before any trim glint type) comes
        // before every trim glint type. The rest is depth: the cover is lifted, so the piece glint's EQUAL test fails
        // on it whichever goes first, and vanilla's trim (decal or not) can't land over it. Flushed per piece, with no
        // shader mod (whose own source ignores them) every trimmed piece cost up to six draw calls of its own: 24
        // trimmed, glinted mobs spent 1.6-2.4 ms in armor.glint against 0.2-0.3 with Iris installed. Any other source
        // keeps them: one we never gave the cover a buffer in, a GUI figure, First Person Model's player in the hand
        // pass.
        MultiBufferSource.BufferSource batched = source != null && !(CustomGlintRenderer.isRenderingWorld()
                && !GlowOutlineRenderer.isFpHand() && source == Minecraft.getInstance().renderBuffers().bufferSource())
                ? source : null;
        // The armor itself waits in the shared buffer (in 1.21.1 a fixed-buffer request doesn't end it), and every
        // flush below tests against its depth, so it goes down first.
        if (trimSprite != null && batched != null) batched.endLastBatch();
        if (glint != null) {
            List<RenderType> drawn = drawGlint(glint, false, pack, buffer, poseStack, packedLight, rendererModel,
                    entity, stack, slot);
            // This glint waits in fixed buffers until the entity batch ends; it has to be down before the cover.
            if (trimSprite != null && batched != null) for (RenderType rt : drawn) batched.endBatch(rt);
        }
        if (trimSprite != null) {
            RenderType cover = CustomGlintRenderer.forTrimCover();
            // Vanilla's trim waits in its fixed buffer too; the cover has to land over it, not under it.
            if (batched != null) batched.endBatch(Sheets.armorTrimsSheet(trim.pattern().value().decal()));
            rendererModel.renderToBuffer(poseStack, trimSprite.wrap(buffer.getBuffer(cover)), packedLight,
                    OverlayTexture.NO_OVERLAY);
            if (batched != null) batched.endBatch(cover);
            List<RenderType> drawn = drawGlint(trimGlint, true, pack, buffer, poseStack, packedLight,
                    rendererModel, entity, stack, slot);
            // Drawn now, under the same state as the cover its EQUAL test matches. A player drawn outside the
            // entity loop (First Person Model) never showed a trim glint left for the batch flush.
            if (batched != null) for (RenderType rt : drawn) batched.endBatch(rt);
        }
    }

    // Reused by every drawGlint, every armor piece every frame. Render thread only.
    private static final List<RenderType> CG_TYPES = new ArrayList<>();
    private static final List<VertexConsumer> CG_BUFFERS = new ArrayList<>();

    // Returns the render types it drew into, so a caller can flush them; the list is good until the next call.
    private static List<RenderType> drawGlint(CustomGlint.Data glint, boolean trim, boolean pack,
            MultiBufferSource buffer, PoseStack poseStack, int packedLight, Model rendererModel,
            LivingEntity entity, ItemStack stack, EquipmentSlot slot) {
        CustomGlint.Layer[] layers = glint.layers();
        List<RenderType> types = CG_TYPES;
        List<VertexConsumer> list = CG_BUFFERS;
        types.clear();
        list.clear();
        for (int layerIdx = 0; layerIdx < layers.length; layerIdx++) {
            if (CustomGlint.isChromatic(layers[layerIdx])) {
                // Under a shader pack the in-phase chromatic program is hijacked (flat white / nothing), so
                // capture the armor model and defer the slick to the post-Iris overlay drain instead. The overlay
                // traces the whole piece, so a chromatic trim glint is left out under a pack.
                if (pack) {
                    if (trim) continue;
                    ResourceLocation ctex = EntityGlintRender.armorTexture(entity, stack, slot);
                    if (ctex != null) {
                        EntityGlintRender.captureChromaticModel(entity, rendererModel, ctex, poseStack, packedLight, glint, layerIdx);
                    }
                } else {
                    RenderType crt = trim ? CustomGlintRenderer.forChromaticTrimGlint(glint, layerIdx)
                            : CustomGlintRenderer.forChromaticArmorGlint(glint, layerIdx);
                    if (crt != null) {
                        types.add(crt);
                        list.add(CustomGlintRenderer.glintBuffer(buffer, crt));
                    }
                }
                continue;
            }
            CustomGlintRenderer.fanLayerBuffers(list, types, buffer, glint, layerIdx, trim
                    ? (l, c, i) -> CustomGlintRenderer.forTrimGlint(glint, l, c, i)
                    : (l, c, i) -> CustomGlintRenderer.forArmorGlint(glint, l, c, i));
        }
        VertexConsumer combined = CustomGlintRenderer.combine(list);
        list.clear();
        if (combined != null) rendererModel.renderToBuffer(poseStack, combined, packedLight, OverlayTexture.NO_OVERLAY, 0xFFFFFFFF);
        return types;
    }

    // The sprite vanilla's renderTrim draws this piece's trim with, or null. Leggings use the inner texture, as in
    // HumanoidArmorLayer.usesInnerModel. A missing sprite is fully opaque and would mask the whole piece, so it
    // counts as no trim.
    @Nullable
    private static TextureAtlasSprite trimSprite(ArmorTrim trim, ArmorItem armor, EquipmentSlot slot) {
        ResourceLocation tex = slot == EquipmentSlot.LEGS ? trim.innerTexture(armor.getMaterial()) : trim.outerTexture(armor.getMaterial());
        TextureAtlasSprite sprite = Minecraft.getInstance().getModelManager().getAtlas(Sheets.ARMOR_TRIMS_SHEET).getSprite(tex);
        return MissingTextureAtlasSprite.getLocation().equals(sprite.contents().name()) ? null : sprite;
    }

}
