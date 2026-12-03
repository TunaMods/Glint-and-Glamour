package net.tunamods.customglint.module.compat.artifacts.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.tunamods.customglint.module.compat.artifacts.client.ArtifactGlint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wraps getFoilBuffer only while ArtifactGlint is armed (inside an ArtifactRenderer.render), so every other caller is
 * untouched. ItemRendererMixin's HEAD hook returns without cancelling there, since no item is being drawn.
 */
@Mixin(ItemRenderer.class)
public class FoilBufferMixin {

    @Inject(method = "m_115211_", at = @At("RETURN"), require = 0, cancellable = true)
    private static void cg_artifactGlint_srg(MultiBufferSource buffer, RenderType renderType,
            boolean isItem, boolean hasFoil, CallbackInfoReturnable<VertexConsumer> cir) {
        if (!ArtifactGlint.isArmed()) return;
        cir.setReturnValue(ArtifactGlint.wrap(cir.getReturnValue(), buffer, renderType));
    }

    @Inject(
        method = "getFoilBuffer(Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/client/renderer/RenderType;ZZ)Lcom/mojang/blaze3d/vertex/VertexConsumer;",
        at = @At("RETURN"), require = 0, remap = false, cancellable = true
    )
    private static void cg_artifactGlint_named(MultiBufferSource buffer, RenderType renderType,
            boolean isItem, boolean hasFoil, CallbackInfoReturnable<VertexConsumer> cir) {
        if (!ArtifactGlint.isArmed()) return;
        cir.setReturnValue(ArtifactGlint.wrap(cir.getReturnValue(), buffer, renderType));
    }
}
