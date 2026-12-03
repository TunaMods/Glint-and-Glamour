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
 * Folds entity-surface render layers into the body glow outline. {@code renderColoredCutoutModel} is the
 * single chokepoint every cutout-overlay layer draws through, directly (SheepFurLayer wool, SaddleLayer,
 * MushroomCowMushroomLayer, …) and via {@code coloredCutoutModelCopyLayerRender} (StrayClothingLayer,
 * DrownedOuterLayer, VillagerProfessionLayer, …).
 *
 * <p>The capture is an IN-PHASE TEE: a {@link WrapOperation} on the surface model's {@code renderToBuffer} routes
 * the single real draw through a recording consumer when the entity glows, tracing each surface against its
 * own texture under the entity's shared CAT_ENTITY id (so wool/saddle/clothing merge into the figure's one
 * ring). No second model render; the real surface still draws unchanged, and a non-glowing entity pays one
 * extra method call.
 *
 * <p>Dual SRG/named @WrapOperation, both {@code remap=false} so exactly one resolves per environment. A wrap
 * rather than a redirect, so a mod that redirects the same draw (Mo' Bends' bent outer layer) chains with it,
 * and its draw is the one captured.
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
