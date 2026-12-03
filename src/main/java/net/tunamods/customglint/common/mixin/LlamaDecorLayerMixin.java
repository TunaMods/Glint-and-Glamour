package net.tunamods.customglint.common.mixin;

import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.layers.LlamaDecorLayer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

// The carpet is armor, and an entityCutoutNoCull draw the wrapped buffer would glint with the llama's own glint.
@Mixin(LlamaDecorLayer.class)
public class LlamaDecorLayerMixin {

    @ModifyVariable(method = "m_6494_", at = @At("HEAD"), argsOnly = true, require = 0)
    private MultiBufferSource cg_unwrapBuf_srg(MultiBufferSource original) {
        return EntityGlintRender.unwrap(original);
    }

    @ModifyVariable(
        method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILnet/minecraft/world/entity/animal/horse/Llama;FFFFFF)V",
        at = @At("HEAD"), argsOnly = true, require = 0, remap = false
    )
    private MultiBufferSource cg_unwrapBuf_named(MultiBufferSource original) {
        return EntityGlintRender.unwrap(original);
    }
}
