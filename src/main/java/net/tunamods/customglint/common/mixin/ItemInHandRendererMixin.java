package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.ItemInHandRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Under a shader pack renderHandsWithItems is called from the gbuffer pass, before GameRenderer.renderItemInHand,
 * so the first-person flag has to be armed here too, or the held item is captured as a world item: its ring is
 * hidden behind the item and offset while sprinting.
 *
 * <p>Priority 1500, above Punchy and FPM's 1000, so this HEAD runs before they cancel the method.
 *
 * <p>Off-pack the ring drains here. Under a pack this RETURN can land mid-gbuffer, where Iris would composite over
 * the ring, so GameRendererMixin drains it after the composite.
 */
@Mixin(value = ItemInHandRenderer.class, priority = 1500)
public class ItemInHandRendererMixin {

    @Inject(method = "m_109314_", at = @At("HEAD"), require = 0)
    private void cg_beginFpHand_srg(float partialTicks, PoseStack poseStack,
            MultiBufferSource.BufferSource buffer, LocalPlayer player, int combinedLight, CallbackInfo ci) {
        GlowOutlineRenderer.setFpHandPass(true);
    }

    @Inject(
        method = "renderHandsWithItems(FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;Lnet/minecraft/client/player/LocalPlayer;I)V",
        at = @At("HEAD"), require = 0, remap = false
    )
    private void cg_beginFpHand_named(float partialTicks, PoseStack poseStack,
            MultiBufferSource.BufferSource buffer, LocalPlayer player, int combinedLight, CallbackInfo ci) {
        GlowOutlineRenderer.setFpHandPass(true);
    }

    @Inject(method = "m_109314_", at = @At("RETURN"), require = 0)
    private void cg_drainHeldFp_srg(float partialTicks, PoseStack poseStack,
            MultiBufferSource.BufferSource buffer, LocalPlayer player, int combinedLight, CallbackInfo ci) {
        cg_endFpHand();
    }

    @Inject(
        method = "renderHandsWithItems(FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource$BufferSource;Lnet/minecraft/client/player/LocalPlayer;I)V",
        at = @At("RETURN"), require = 0, remap = false
    )
    private void cg_drainHeldFp_named(float partialTicks, PoseStack poseStack,
            MultiBufferSource.BufferSource buffer, LocalPlayer player, int combinedLight, CallbackInfo ci) {
        cg_endFpHand();
    }

    private static void cg_endFpHand() {
        if (!CustomGlintRenderer.isShaderPackActive()) GlowOutlineRenderer.drainHeldFp();
        GlowOutlineRenderer.setFpHandPass(false);
    }
}
