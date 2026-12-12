package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.model.ElytraModel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.entity.layers.ElytraLayer;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;

import java.util.ArrayList;
import java.util.List;

/**
 * Two hooks on {@code ElytraLayer.render}:
 *  1. {@link WrapOperation} on the vanilla elytra {@code renderToBuffer}: the IN-PHASE glow TEE. The elytra
 *     wings are drawn once by vanilla (inside its {@code translate(0,0,0.125)} push/pop); we route that
 *     single walk through a recording consumer to capture the glow silhouette in place, instead of a second
 *     re-render. Keyed by the elytra STACK so it keeps its own ring. No-op capture when not glowing.
 *  2. {@link Inject} at RETURN, draws the custom GLINT (vanilla doesn't), re-applying the 0.125 offset.
 * Both honor vanilla's {@code shouldRender} so a Mekanism-style subclass layer doesn't double-draw.
 */
@Mixin(ElytraLayer.class)
public class ElytraLayerMixin {

    @Shadow private ElytraModel<?> elytraModel;

    @WrapOperation(
        method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILnet/minecraft/world/entity/LivingEntity;FFFFFF)V",
        at = @At(value = "INVOKE",
                 target = "Lnet/minecraft/client/model/ElytraModel;renderToBuffer(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;II)V"),
        require = 0, remap = false
    )
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void cg_teeElytraOutline_named(ElytraModel model, PoseStack pose, VertexConsumer vc, int light,
            int overlay, Operation<Void> original, @Local(argsOnly = true) LivingEntity entity) {
        EntityGlintRender.OutlineSpec spec = null;
        ItemStack stack = entity.getItemBySlot(EquipmentSlot.CHEST);
        if (!entity.isInvisible() && !stack.isEmpty() && CustomGlint.hasGlowEffect(stack)) {
            ResourceLocation tex = ((ElytraLayer) (Object) this).getElytraTexture(stack, entity);
            if (tex != null) {
                // Priority 1 (worn armor and the body use 0): the composite sorts low priority first, so the
                // elytra's ring draws last and stays on top of the body/armor it covers at the seam.
                spec = new EntityGlintRender.OutlineSpec(stack, tex, CustomGlintRenderer.resolveGlowColor(stack),
                        GlowOutlineRenderer.CAT_ARMOR, 1);
            }
        }
        EntityGlintRender.teeOutline(vc, spec, c -> original.call(model, pose, c, light, overlay));
    }

    @Inject(
        method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILnet/minecraft/world/entity/LivingEntity;FFFFFF)V",
        at = @At("RETURN"), require = 0, remap = false
    )
    private void cg_elytraGlint_named(PoseStack poseStack, MultiBufferSource buffer,
            int packedLight, LivingEntity entity, float limbSwing, float limbSwingAmount,
            float partialTick, float ageInTicks, float netHeadYaw, float headPitch,
            CallbackInfo ci) {
        applyElytraGlint((ElytraLayer<LivingEntity, ?>)(Object)this, poseStack, buffer, packedLight, entity, this.elytraModel);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void applyElytraGlint(ElytraLayer<LivingEntity, ?> self, PoseStack poseStack, MultiBufferSource buffer,
            int packedLight, LivingEntity entity, ElytraModel<?> elytraModel) {
        ItemStack stack = entity.getItemBySlot(EquipmentSlot.CHEST);
        if (stack.isEmpty() || CustomGlintRenderer.isInShadowPass()) return;
        // Honor the layer's own shouldRender so subclass layers (e.g. Mekanism's MekanismElytraLayer,
        // which only renders HDPE elytra) don't double-draw glint on a vanilla elytra.
        if (!((ElytraLayer)self).shouldRender(stack, entity)) return;
        CustomGlint.Data glint = CustomGlint.readForRender(stack);
        if (glint == null) return; // glow outline is captured by the in-phase tee wrap above

        CustomGlint.Layer[] layers = glint.layers();

        List<VertexConsumer> list = new ArrayList<>();
        // Under a shader pack chromatic can't draw in-phase; capture the elytra for the post-Iris overlay drain
        // instead (see EntityGlintRender.captureChromaticModel).
        boolean chromaPack = CustomGlintRenderer.irisOverridesShaders() && EntityGlintRender.hasChromaticLayer(glint);
        for (int layerIdx = 0; layerIdx < layers.length; layerIdx++) {
            if (CustomGlint.isChromatic(layers[layerIdx])) {
                if (!CustomGlintRenderer.irisOverridesShaders()) {
                    RenderType crt = CustomGlintRenderer.forChromaticArmorGlint(glint, layerIdx);
                    if (crt != null) list.add(CustomGlintRenderer.glintBuffer(buffer, crt));
                }
                continue;
            }
            CustomGlintRenderer.fanLayerBuffers(list, buffer, glint, layerIdx,
                    (l, c, i) -> CustomGlintRenderer.forArmorGlint(glint, l, c, i));
        }
        if (list.isEmpty() && !chromaPack) return;
        // Vanilla's render pops the pose before returning, so re-apply the elytra's (0, 0, 0.125) offset for
        // both the in-phase glint draw and the chromatic capture (so the captured verts match the drawn wings).
        poseStack.pushPose();
        poseStack.translate(0.0f, 0.0f, 0.125f);
        VertexConsumer combined = CustomGlintRenderer.combine(list);
        if (combined != null) {
            elytraModel.renderToBuffer(poseStack, combined, packedLight, OverlayTexture.NO_OVERLAY, 0xFFFFFFFF);
        }
        if (chromaPack) {
            ResourceLocation ctex = ((ElytraLayer) (Object) self).getElytraTexture(stack, entity);
            if (ctex != null) {
                for (int li = 0; li < layers.length; li++) {
                    if (CustomGlint.isChromatic(layers[li]))
                        EntityGlintRender.captureChromaticModel(entity, elytraModel, ctex, poseStack, packedLight, glint, li);
                }
            }
        }
        poseStack.popPose();
    }

}
