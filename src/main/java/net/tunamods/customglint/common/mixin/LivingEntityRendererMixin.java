package net.tunamods.customglint.common.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.world.entity.LivingEntity;
import net.tunamods.customglint.common.client.EntityGlintRender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Two hooks on {@code LivingEntityRenderer.render}:
 *
 *  1. {@link ModifyVariable} at HEAD on the MultiBufferSource arg: wraps it with a
 *     GlintWrappingBufferSource so every {@code entity_*} RenderType the renderer or any RenderLayer
 *     (StrayClothingLayer, EyesLayer, VillagerProfessionLayer, …) requests gets a glint pass. No-op
 *     when the entity has no glint data.
 *  2. {@link WrapOperation} on the body {@code model.renderToBuffer} call: the IN-PHASE TEE. Instead of
 *     re-rendering the body model a second time to capture its glow silhouette (a full extra model walk
 *     per glowing entity every frame, the dominant cost with many glowing entities), it records the
 *     silhouette DURING the single real body draw. No-op capture-wise when the entity doesn't glow (it
 *     just forwards the draw). Worn armor / elytra / surface layers still capture via their own mixins.
 *     A wrap rather than a redirect, so other mods hooking the same body draw (Excessive Utilities' cursed
 *     tint) chain with it instead of failing to apply.
 */
@Mixin(LivingEntityRenderer.class)
public class LivingEntityRendererMixin {

    // ── HEAD: wrap buffer source so every entity_* RT picks up the glint fan-out ──────

    @ModifyVariable(
        method = "render(Lnet/minecraft/world/entity/LivingEntity;FFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V",
        at = @At("HEAD"), argsOnly = true, require = 0, remap = false
    )
    private MultiBufferSource cg_wrapBuf_named(MultiBufferSource original,
                                               LivingEntity entity, float yaw, float partialTicks,
                                               PoseStack pose, MultiBufferSource buffer, int light) {
        return EntityGlintRender.wrapForEntity(entity, original);
    }

    // ── Body draw: tee the single walk into the glow silhouette (no second model render) ──────

    @WrapOperation(
        method = "render(Lnet/minecraft/world/entity/LivingEntity;FFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V",
        at = @At(value = "INVOKE",
                 target = "Lnet/minecraft/client/model/EntityModel;renderToBuffer(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;III)V"),
        require = 0, remap = false
    )
    @SuppressWarnings("rawtypes")
    private void cg_teeBodyOutline_named(EntityModel model, PoseStack pose, VertexConsumer consumer,
                                         int light, int overlay, int color, Operation<Void> original,
                                         @Local(argsOnly = true) LivingEntity entity) {
        EntityGlintRender.renderBodyTee((LivingEntityRenderer) (Object) this, entity, consumer,
                vc -> original.call(model, pose, vc, light, overlay, color));
    }
}