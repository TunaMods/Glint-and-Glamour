package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.world.entity.LivingEntity;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.EntityGlintRender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;

/**
 * The body draw is wrapped to record the glow silhouette during the real draw, instead of walking the model a
 * second time. A wrap rather than a redirect, so other mods hooking the same draw (Nothing Things' cursed tint)
 * chain with it instead of one failing to apply.
 */
@Mixin(LivingEntityRenderer.class)
public class LivingEntityRendererMixin {

    @ModifyVariable(method = "m_7392_", at = @At("HEAD"), argsOnly = true, require = 0)
    private MultiBufferSource cg_wrapBuf_srg(MultiBufferSource original,
                                             LivingEntity entity, float yaw, float partialTicks,
                                             PoseStack pose, MultiBufferSource buffer, int light) {
        GlintProfiler.enter(GlintProfiler.Stat.ENTITY_RENDER);
        return EntityGlintRender.wrapForEntity(entity, original);
    }

    @ModifyVariable(
        method = "render(Lnet/minecraft/world/entity/LivingEntity;FFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V",
        at = @At("HEAD"), argsOnly = true, require = 0, remap = false
    )
    private MultiBufferSource cg_wrapBuf_named(MultiBufferSource original,
                                               LivingEntity entity, float yaw, float partialTicks,
                                               PoseStack pose, MultiBufferSource buffer, int light) {
        GlintProfiler.enter(GlintProfiler.Stat.ENTITY_RENDER);
        return EntityGlintRender.wrapForEntity(entity, original);
    }

    @Inject(method = "m_7392_", at = @At("RETURN"), require = 0)
    private void cg_endRender_srg(LivingEntity entity, float yaw, float partialTicks, PoseStack pose,
                                  MultiBufferSource buffer, int light, CallbackInfo ci) {
        GlintProfiler.exit(GlintProfiler.Stat.ENTITY_RENDER);
    }

    @Inject(
        method = "render(Lnet/minecraft/world/entity/LivingEntity;FFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V",
        at = @At("RETURN"), require = 0, remap = false
    )
    private void cg_endRender_named(LivingEntity entity, float yaw, float partialTicks, PoseStack pose,
                                    MultiBufferSource buffer, int light, CallbackInfo ci) {
        GlintProfiler.exit(GlintProfiler.Stat.ENTITY_RENDER);
    }

    // remap=false on both, so the SRG name stays literal for production and the named one for dev.
    @WrapOperation(
        method = "m_7392_",
        at = @At(value = "INVOKE",
                 target = "Lnet/minecraft/client/model/EntityModel;m_7695_(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;IIFFFF)V"),
        require = 0, remap = false
    )
    @SuppressWarnings("rawtypes")
    private void cg_teeBodyOutline_srg(EntityModel model, PoseStack pose, VertexConsumer consumer,
                                       int light, int overlay, float red, float green, float blue, float alpha,
                                       Operation<Void> original, @Local(argsOnly = true) LivingEntity entity) {
        cg_teeBody(model, pose, consumer, light, overlay, red, green, blue, alpha, original, entity);
    }

    @WrapOperation(
        method = "render(Lnet/minecraft/world/entity/LivingEntity;FFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V",
        at = @At(value = "INVOKE",
                 target = "Lnet/minecraft/client/model/EntityModel;renderToBuffer(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;IIFFFF)V"),
        require = 0, remap = false
    )
    @SuppressWarnings("rawtypes")
    private void cg_teeBodyOutline_named(EntityModel model, PoseStack pose, VertexConsumer consumer,
                                         int light, int overlay, float red, float green, float blue, float alpha,
                                         Operation<Void> original, @Local(argsOnly = true) LivingEntity entity) {
        cg_teeBody(model, pose, consumer, light, overlay, red, green, blue, alpha, original, entity);
    }

    @SuppressWarnings("rawtypes")
    private void cg_teeBody(EntityModel model, PoseStack pose, VertexConsumer consumer, int light, int overlay,
                            float red, float green, float blue, float alpha, Operation<Void> original, LivingEntity entity) {
        LivingEntityRenderer self = (LivingEntityRenderer) (Object) this;
        VertexConsumer teed = EntityGlintRender.beginBodyTee(self, entity, consumer);
        original.call(model, pose, teed, light, overlay, red, green, blue, alpha);
        EntityGlintRender.endBodyTee(self, entity, teed);
    }
}
