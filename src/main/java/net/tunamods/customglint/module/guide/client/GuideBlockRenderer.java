package net.tunamods.customglint.module.guide.client;

import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.model.BlockDisplayContext;
import net.minecraft.client.renderer.texture.OverlayTexture;
import org.joml.Quaternionf;

// Draws a GuideBlockRenderState: the block turning about its vertical axis, tilted so its top shows. The GUI has
// no block draw of its own, so this is a picture-in-picture renderer like the one vanilla uses for entities.
public class GuideBlockRenderer extends PictureInPictureRenderer<GuideBlockRenderState> {
    private static final int FULL_BRIGHT = 15728880;
    private static final float TILT = 30.0f;
    private static final BlockDisplayContext DISPLAY = BlockDisplayContext.create();
    private final BlockModelRenderState model = new BlockModelRenderState();

    @Override
    public Class<GuideBlockRenderState> getRenderStateClass() {
        return GuideBlockRenderState.class;
    }

    @Override
    protected void renderToTexture(GuideBlockRenderState state, PoseStack poseStack, SubmitNodeCollector collector) {
        Minecraft mc = Minecraft.getInstance();
        mc.gameRenderer.lighting().setupFor(Lighting.Entry.ITEMS_3D);
        // Upright the way vanilla uprights an entity here, then tilted toward the reader, as the inventory's
        // mob preview tilts its camera.
        poseStack.mulPose(new Quaternionf().rotateZ((float) Math.PI));
        poseStack.mulPose(Axis.XP.rotationDegrees(-TILT));
        poseStack.mulPose(Axis.YP.rotationDegrees(state.spin()));
        poseStack.translate(-0.5f, -0.5f, -0.5f);
        model.clear();
        mc.getBlockModelResolver().update(model, state.block(), DISPLAY);
        model.submit(poseStack, collector, FULL_BRIGHT, OverlayTexture.NO_OVERLAY, 0);
    }

    // The block turns about the middle of its rect.
    @Override
    protected float getTranslateY(int height, int guiScale) {
        return height / 2.0f;
    }

    @Override
    protected String getTextureLabel() {
        return "customglint guide block";
    }
}