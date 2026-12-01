package net.tunamods.customglint.module.guide.client;

import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;

import javax.annotation.Nullable;

/**
 * Draws a block page's block turning in place, tilted toward the reader so its top shows. The GUI has no free
 * 3D draw any more, so it renders into its own picture-in-picture texture: the block's item model with no
 * display transform, so it stands as the placed block does.
 */
public class GuideBlockRenderer extends PictureInPictureRenderer<GuideBlockRenderer.State> {

    // spin in degrees. x0..y1 are screen coordinates; scale is GUI units per block.
    public record State(ItemStack block, float spin, int x0, int y0, int x1, int y1, float scale,
                        @Nullable ScreenRectangle scissorArea, @Nullable ScreenRectangle bounds)
            implements PictureInPictureRenderState {
        public State(ItemStack block, float spin, int x0, int y0, int x1, int y1, float scale,
                     @Nullable ScreenRectangle scissorArea) {
            this(block, spin, x0, y0, x1, y1, scale, scissorArea,
                    PictureInPictureRenderState.getBounds(x0, y0, x1, y1, scissorArea));
        }
    }

    private final ItemStackRenderState item = new ItemStackRenderState();

    public GuideBlockRenderer(MultiBufferSource.BufferSource bufferSource) {
        super(bufferSource);
    }

    @Override
    public Class<State> getRenderStateClass() {
        return State.class;
    }

    @Override
    protected void renderToTexture(State state, PoseStack pose) {
        Minecraft mc = Minecraft.getInstance();
        mc.getItemModelResolver().updateForTopItem(item, state.block(), ItemDisplayContext.NONE, mc.level, null, 0);
        if (item.isEmpty()) return;
        // The texture's y runs down, the world's up.
        pose.scale(1.0f, -1.0f, -1.0f);
        pose.mulPose(Axis.XP.rotationDegrees(30));
        pose.mulPose(Axis.YP.rotationDegrees(state.spin()));
        pose.translate(-0.5f, -0.5f, -0.5f);
        mc.gameRenderer.getLighting().setupFor(Lighting.Entry.ITEMS_3D);
        FeatureRenderDispatcher features = mc.gameRenderer.getFeatureRenderDispatcher();
        SubmitNodeStorage submits = features.getSubmitNodeStorage();
        item.submit(pose, submits, 15728880, OverlayTexture.NO_OVERLAY, 0);
        features.renderAllFeatures();
    }

    // Centered, so the block turns about the middle of its frame.
    @Override
    protected float getTranslateY(int height, int guiScale) {
        return height / 2.0f;
    }

    @Override
    protected String getTextureLabel() {
        return "customglint guide block";
    }
}
