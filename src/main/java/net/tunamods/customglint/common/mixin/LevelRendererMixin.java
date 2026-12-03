package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Under a pack, Iris runs its scene composite (finalizeLevelRendering) at renderLevel RETURN, which erases a ring
 * drawn at AFTER_WEATHER, so the world ring drains here instead, under the AFTER_WEATHER projection snapshot.
 * Priority 1500, above Iris's 1000, puts this RETURN after Iris's finalize.
 */
@Mixin(value = LevelRenderer.class, priority = 1500)
public class LevelRendererMixin {

    @Inject(method = "m_109599_", at = @At("HEAD"), require = 0)
    private void cg_markWorldRenderStart_srg(PoseStack pose, float partialTick, long finishNano,
            boolean renderBlockOutline, Camera camera, GameRenderer gameRenderer, LightTexture light,
            Matrix4f projection, CallbackInfo ci) {
        cg_worldStart();
    }

    @Inject(method = "m_109599_", at = @At("RETURN"), require = 0)
    private void cg_drainGlowUnderShaders_srg(PoseStack pose, float partialTick, long finishNano,
            boolean renderBlockOutline, Camera camera, GameRenderer gameRenderer, LightTexture light,
            Matrix4f projection, CallbackInfo ci) {
        cg_worldEnd();
    }

    @Inject(
        method = "renderLevel(Lcom/mojang/blaze3d/vertex/PoseStack;FJZLnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/renderer/LightTexture;Lorg/joml/Matrix4f;)V",
        at = @At("HEAD"), require = 0, remap = false)
    private void cg_markWorldRenderStart_named(PoseStack pose, float partialTick, long finishNano,
            boolean renderBlockOutline, Camera camera, GameRenderer gameRenderer, LightTexture light,
            Matrix4f projection, CallbackInfo ci) {
        cg_worldStart();
    }

    @Inject(
        method = "renderLevel(Lcom/mojang/blaze3d/vertex/PoseStack;FJZLnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/renderer/LightTexture;Lorg/joml/Matrix4f;)V",
        at = @At("RETURN"), require = 0, remap = false)
    private void cg_drainGlowUnderShaders_named(PoseStack pose, float partialTick, long finishNano,
            boolean renderBlockOutline, Camera camera, GameRenderer gameRenderer, LightTexture light,
            Matrix4f projection, CallbackInfo ci) {
        cg_worldEnd();
    }

    private static void cg_worldStart() {
        CustomGlintRenderer.setRenderingWorld(true);
        GlintProfiler.enter(GlintProfiler.Stat.LEVEL_RENDER);
    }

    private static void cg_worldEnd() {
        GlintProfiler.exit(GlintProfiler.Stat.LEVEL_RENDER);
        CustomGlintRenderer.setRenderingWorld(false);
        if (CustomGlintRenderer.isShaderPackActive()) {
            GlowOutlineRenderer.drainWorldShaderPack();
        }
    }
}
