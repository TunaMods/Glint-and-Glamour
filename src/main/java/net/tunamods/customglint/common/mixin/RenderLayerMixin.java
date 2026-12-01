package net.tunamods.customglint.common.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.renderer.entity.layers.RenderLayer;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.LivingEntity;
import net.tunamods.customglint.common.client.EntityGlintRender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Folds entity-surface render layers into the body glow outline. {@code renderColoredCutoutModel} is the
 * single chokepoint every cutout-overlay layer draws through: directly (SheepFurLayer wool, SaddleLayer,
 * MushroomCowMushroomLayer, …) and via {@code coloredCutoutModelCopyLayerRender} (StrayClothingLayer,
 * DrownedOuterLayer, VillagerProfessionLayer, …).
 *
 * <p>The capture is an IN-PHASE TEE: a {@link WrapOperation} on the surface model's {@code renderToBuffer}
 * routes the single real draw through a recording consumer when the entity glows, tracing each surface
 * against its own texture under the entity's shared CAT_ENTITY id (so wool/saddle/clothing merge into the
 * figure's one ring, the 1.21.1 equivalent of 26.1.2's {@code fanLayerGlow}). No second model render. The
 * real surface still draws unchanged; a non-glowing entity pays one extra method call. A wrap rather than a
 * redirect, so a mod that redirects the same draw (Mo' Bends' bent outer layer) chains with it, and its
 * draw is the one captured.
 */
@Mixin(RenderLayer.class)
public class RenderLayerMixin {

    @WrapOperation(
        method = "renderColoredCutoutModel(Lnet/minecraft/client/model/EntityModel;Lnet/minecraft/resources/ResourceLocation;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILnet/minecraft/world/entity/LivingEntity;I)V",
        at = @At(value = "INVOKE",
                 target = "Lnet/minecraft/client/model/EntityModel;renderToBuffer(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;III)V"),
        require = 0, remap = false
    )
    @SuppressWarnings("rawtypes")
    private static void cg_teeSurfaceOutline_named(EntityModel drawModel, PoseStack pose, VertexConsumer vc,
            int light, int overlay, int color, Operation<Void> original,
            @Local(argsOnly = true) ResourceLocation texture, @Local(argsOnly = true) LivingEntity entity) {
        EntityGlintRender.OutlineSpec spec = EntityGlintRender.surfaceOutlineSpec(entity, texture);
        EntityGlintRender.teeOutline(vc, spec, c -> original.call(drawModel, pose, c, light, overlay, color));
    }
}