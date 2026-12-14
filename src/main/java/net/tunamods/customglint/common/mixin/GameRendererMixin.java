package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.GameRenderer;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Backstop for the first-person ring. FP-replacing mods (First-Person Model, Punchy) HEAD-cancel
 * renderHandsWithItems, which skips ItemInHandRendererMixin's RETURN drain. renderItemInHand calls it, is never
 * cancelled, and still has the hand-FOV projection live at its RETURN. Draining twice is safe: the first empties
 * the queue.
 */
@Mixin(GameRenderer.class)
public class GameRendererMixin {

    @Inject(method = "m_109120_", at = @At("HEAD"), require = 0)
    private void cg_beginFpHand_srg(PoseStack poseStack, Camera camera, float partialTicks, CallbackInfo ci) {
        GlowOutlineRenderer.setFpHandPass(true);
    }

    @Inject(
        method = "renderItemInHand(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/Camera;F)V",
        at = @At("HEAD"), require = 0, remap = false
    )
    private void cg_beginFpHand_named(PoseStack poseStack, Camera camera, float partialTicks, CallbackInfo ci) {
        GlowOutlineRenderer.setFpHandPass(true);
    }

    @Inject(method = "m_109120_", at = @At("RETURN"), require = 0)
    private void cg_drainHeldFp_srg(PoseStack poseStack, Camera camera, float partialTicks, CallbackInfo ci) {
        GlowOutlineRenderer.drainHeldFp();
        GlowOutlineRenderer.setFpHandPass(false);
    }

    @Inject(
        method = "renderItemInHand(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/Camera;F)V",
        at = @At("RETURN"), require = 0, remap = false
    )
    private void cg_drainHeldFp_named(PoseStack poseStack, Camera camera, float partialTicks, CallbackInfo ci) {
        GlowOutlineRenderer.drainHeldFp();
        GlowOutlineRenderer.setFpHandPass(false);
    }
}
