package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.gui.render.pip.GuiEntityRenderer;
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer;
import net.minecraft.client.renderer.state.gui.pip.GuiEntityRenderState;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Glow outlines for a mob drawn into a GUI picture: the inventory's player, a guide page's mob, a figure any
 * screen draws through {@code InventoryScreen.renderEntityInInventory}. The picture is submitted and drawn inside
 * {@code renderToTexture}, long after the level's glow drains ran, so its outlines get a drain of their own
 * here, onto the picture's texture.
 */
@Mixin(GuiEntityRenderer.class)
public class GuiEntityRendererMixin {

    private static final String RENDER_TO_TEXTURE =
            "renderToTexture(Lnet/minecraft/client/renderer/state/gui/pip/GuiEntityRenderState;"
                    + "Lcom/mojang/blaze3d/vertex/PoseStack;)V";

    @Inject(method = RENDER_TO_TEXTURE, at = @At("HEAD"), require = 0)
    private void cg_beginFigure(GuiEntityRenderState entityState, PoseStack poseStack, CallbackInfo ci) {
        CustomGlintRenderer.setGuiFigure(true);
    }

    @Inject(method = RENDER_TO_TEXTURE, at = @At("RETURN"), require = 0)
    private void cg_drainFigure(GuiEntityRenderState entityState, PoseStack poseStack, CallbackInfo ci) {
        try {
            EntityGlintRender.drainGuiFigureOutlines(
                    ((PictureInPictureRenderer<?>) (Object) this).projection.getMatrix(new Matrix4f()));
        } finally {
            CustomGlintRenderer.setGuiFigure(false);
        }
    }
}
