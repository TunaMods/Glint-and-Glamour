package net.tunamods.customglint.common.mixin;

import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer;
import net.minecraft.client.renderer.Projection;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import org.joml.Matrix4f;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Glints and glow outlines for a mob drawn into a GUI picture: the inventory's player, a guide page's mob, a
 * figure on any screen.
 *
 * <p>The span of {@code prepare} is marked, so a glint there draws in phase while a shader pack is on
 * ({@link CustomGlintRenderer#isShaderPackActive}): a pack shades the level only. A throw in between leaves the
 * mark set until the next frame clears it.
 *
 * <p>The picture's features are submitted and then drawn inside {@code prepare}, long after the level's glow
 * drains ran, so its outlines get a drain of their own once they have drawn, onto the picture's texture. The
 * features draw in a render pass vanilla holds open, and a drain opens passes of its own, so the hook is the
 * model view pop right after that pass closes, with the picture's projection still set. 26.1.2 hooks
 * {@code GuiEntityRenderer.renderToTexture} for this; since 26.2 that method only submits.
 */
@Mixin(PictureInPictureRenderer.class)
public class PictureInPictureRendererMixin {

    @Shadow private @Nullable GpuTextureView textureView;
    @Shadow private @Nullable GpuTextureView depthTextureView;
    @Shadow @Final private Projection projection;

    @Inject(method = "prepare", at = @At("HEAD"), require = 0)
    private void cg_beginPicture(CallbackInfo ci) {
        CustomGlintRenderer.setGuiPicture(true);
    }

    @Inject(method = "prepare",
            at = @At(value = "INVOKE", target = "Lorg/joml/Matrix4fStack;popMatrix()Lorg/joml/Matrix4fStack;"),
            require = 0)
    private void cg_drainPicture(CallbackInfo ci) {
        if (textureView != null && depthTextureView != null) {
            EntityGlintRender.drainGuiFigureOutlines(textureView, depthTextureView, projection.getMatrix(new Matrix4f()));
        }
    }

    @Inject(method = "prepare", at = @At("RETURN"), require = 0)
    private void cg_endPicture(CallbackInfo ci) {
        CustomGlintRenderer.setGuiPicture(false);
    }
}
