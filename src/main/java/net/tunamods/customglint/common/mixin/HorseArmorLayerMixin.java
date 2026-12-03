package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.model.HorseModel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.entity.layers.HorseArmorLayer;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.animal.horse.Horse;
import net.minecraft.world.item.HorseArmorItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.client.model.Model;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;

/** Intercepts HorseArmorLayer.render at RETURN to draw custom glint and (if glowing) stencil outline on horse armor. Dual SRG/named targets, require=0 on both. */
@Mixin(HorseArmorLayer.class)
public class HorseArmorLayerMixin {

    @Shadow(aliases = {"f_117017_"}) private HorseModel<Horse> model;

    // The barding is an entityCutoutNoCull draw, which the wrapped buffer LivingEntityRendererMixin hands every layer
    // would glint with the horse's own glint.
    @ModifyVariable(method = "m_6494_", at = @At("HEAD"), argsOnly = true, require = 0)
    private MultiBufferSource cg_unwrapBuf_srg(MultiBufferSource original) {
        return EntityGlintRender.unwrap(original);
    }

    @ModifyVariable(
        method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILnet/minecraft/world/entity/animal/horse/Horse;FFFFFF)V",
        at = @At("HEAD"), argsOnly = true, require = 0, remap = false
    )
    private MultiBufferSource cg_unwrapBuf_named(MultiBufferSource original) {
        return EntityGlintRender.unwrap(original);
    }

    @Inject(method = "m_6494_", at = @At("RETURN"), require = 0)
    private void cg_horseArmorGlint_srg(PoseStack poseStack, MultiBufferSource buffer,
            int packedLight, Horse entity, float limbSwing, float limbSwingAmount,
            float partialTick, float ageInTicks, float netHeadYaw, float headPitch,
            CallbackInfo ci) {
        applyHorseArmorGlint(poseStack, buffer, packedLight, entity, this.model);
    }

    /** Named target: injects at RETURN of render in dev/deobf environments. */
    @Inject(
        method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILnet/minecraft/world/entity/animal/horse/Horse;FFFFFF)V",
        at = @At("RETURN"), require = 0, remap = false
    )
    private void cg_horseArmorGlint_named(PoseStack poseStack, MultiBufferSource buffer,
            int packedLight, Horse entity, float limbSwing, float limbSwingAmount,
            float partialTick, float ageInTicks, float netHeadYaw, float headPitch,
            CallbackInfo ci) {
        applyHorseArmorGlint(poseStack, buffer, packedLight, entity, this.model);
    }

    private static void applyHorseArmorGlint(PoseStack poseStack, MultiBufferSource buffer,
            int packedLight, Horse entity, HorseModel<Horse> model) {
        ItemStack stack = entity.getArmor();
        if (stack.isEmpty()) return;
        CustomGlint.Data glint = CustomGlint.readCached(stack);
        boolean glowing = CustomGlint.isGlowing(stack);
        if (glint == null && !glowing) return;
        if (!(stack.getItem() instanceof HorseArmorItem ha)) return;
        ResourceLocation tex = ha.getTexture();
        if (tex == null) return; // a modded HorseArmorItem can return null

        if (glint != null) {
            // HorseArmorLayer draws the whole horse model with the barding texture, so only that texture's alpha
            // says which faces are armor. A glint samples its design instead and would cover the whole horse, so
            // the barding's alpha is stenciled first (see forMountArmorStencilMask). The mask and glint flush here,
            // or every horse's mask lands before any glint and each mask clears the last one's bit.
            MultiBufferSource.BufferSource batched = EntityGlintRender.batchedSource(buffer);
            RenderType maskType = CustomGlintRenderer.forMountArmorStencilMask(tex);
            model.renderToBuffer(poseStack, buffer.getBuffer(maskType), packedLight, OverlayTexture.NO_OVERLAY, 1.0f, 1.0f, 1.0f, 1.0f);
            if (batched != null) batched.endBatch(maskType);

            EntityGlintRender.renderGlint(model, poseStack, packedLight, buffer, glint, CustomGlintRenderer.MOUNT_ARMOR);
            CustomGlintRenderer.endGlintBatches(batched);
        }

        // Keyed on the horse, so the barding and the body form one ring.
        if (glowing) {
            EntityGlintRender.captureModelSilhouette(entity, (Model) model, tex, poseStack, packedLight,
                    CustomGlintRenderer.resolveGlowColor(stack), GlowOutlineRenderer.CAT_ARMOR);
        }
    }

}
