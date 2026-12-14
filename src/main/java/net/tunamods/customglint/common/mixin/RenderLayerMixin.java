package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.layers.RenderLayer;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.LivingEntity;
import net.tunamods.customglint.common.client.EntityGlintRender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;

/**
 * renderColoredCutoutModel is the one call every cutout-overlay layer draws through (wool, saddles, stray and
 * drowned clothing, villager professions), so wrapping its draw records each surface into the figure's glow ring
 * during the real draw. A wrap rather than a redirect, so a mod redirecting the same draw (Mo' Bends' bent outer
 * layer) chains with it and its draw is the one captured.
 */
@Mixin(RenderLayer.class)
public class RenderLayerMixin {

    @WrapOperation(
        method = "m_117376_",
        at = @At(value = "INVOKE",
                 target = "Lnet/minecraft/client/model/EntityModel;m_7695_(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;IIFFFF)V"),
        require = 0, remap = false
    )
    private static void cg_teeSurfaceOutline_srg(EntityModel drawModel, PoseStack pose, VertexConsumer vc,
            int light, int overlay, float r, float g, float b, float a, Operation<Void> original,
            @Local(argsOnly = true) ResourceLocation texture, @Local(argsOnly = true) LivingEntity entity) {
        cg_teeSurface(drawModel, pose, vc, light, overlay, r, g, b, a, original, texture, entity);
    }

    @WrapOperation(
        method = "renderColoredCutoutModel(Lnet/minecraft/client/model/EntityModel;Lnet/minecraft/resources/ResourceLocation;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILnet/minecraft/world/entity/LivingEntity;FFF)V",
        at = @At(value = "INVOKE",
                 target = "Lnet/minecraft/client/model/EntityModel;renderToBuffer(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;IIFFFF)V"),
        require = 0, remap = false
    )
    private static void cg_teeSurfaceOutline_named(EntityModel drawModel, PoseStack pose, VertexConsumer vc,
            int light, int overlay, float r, float g, float b, float a, Operation<Void> original,
            @Local(argsOnly = true) ResourceLocation texture, @Local(argsOnly = true) LivingEntity entity) {
        cg_teeSurface(drawModel, pose, vc, light, overlay, r, g, b, a, original, texture, entity);
    }

    private static void cg_teeSurface(EntityModel drawModel, PoseStack pose, VertexConsumer vc, int light, int overlay,
            float r, float g, float b, float a, Operation<Void> original, ResourceLocation texture, LivingEntity entity) {
        EntityGlintRender.OutlineSpec spec = EntityGlintRender.surfaceOutlineSpec(entity, texture);
        VertexConsumer teed = EntityGlintRender.beginTee(vc, spec);
        original.call(drawModel, pose, teed, light, overlay, r, g, b, a);
        EntityGlintRender.endTee(teed, spec);
    }
}
