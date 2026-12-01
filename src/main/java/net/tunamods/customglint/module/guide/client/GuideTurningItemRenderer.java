package net.tunamods.customglint.module.guide.client;

import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.pip.PictureInPictureRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;

import javax.annotation.Nullable;

/**
 * The Glint Guide's turning block: the block's item model in 3D, tilted toward the reader and spun. The GUI only
 * draws flat item icons, so this renders into its own picture-in-picture texture each frame, the way vanilla
 * draws a mob in the inventory. Registered for its state in GlintGuideClient.
 */
public class GuideTurningItemRenderer extends PictureInPictureRenderer<GuideTurningItemRenderer.State> {

    // x0..y1 is the area in GUI pixels; scale is GUI pixels per block.
    public record State(ItemStack stack, float spinDegrees, int x0, int y0, int x1, int y1, float scale,
                        @Nullable ScreenRectangle scissorArea, @Nullable ScreenRectangle bounds)
            implements PictureInPictureRenderState {
        public State(ItemStack stack, float spinDegrees, int x0, int y0, int x1, int y1, float scale,
                     @Nullable ScreenRectangle scissorArea) {
            this(stack, spinDegrees, x0, y0, x1, y1, scale, scissorArea,
                    PictureInPictureRenderState.getBounds(x0, y0, x1, y1, scissorArea));
        }
    }

    private final ItemStackRenderState item = new ItemStackRenderState();

    @Override
    public Class<State> getRenderStateClass() {
        return State.class;
    }

    @Override
    protected void renderToTexture(State state, PoseStack poseStack, SubmitNodeCollector collector) {
        Minecraft mc = Minecraft.getInstance();
        mc.getItemModelResolver().updateForTopItem(item, state.stack(), ItemDisplayContext.NONE, mc.level, null, 0);
        if (item.isEmpty()) return;
        mc.gameRenderer.lighting().setupFor(Lighting.Entry.ITEMS_3D);
        // y flipped into the texture's orientation, tilted 30 degrees so the top shows, then turned.
        poseStack.scale(1.0f, -1.0f, -1.0f);
        poseStack.rotate(Axis.XP.rotationDegrees(30));
        poseStack.rotate(Axis.YP.rotationDegrees(state.spinDegrees()));
        AABB box = item.getModelBoundingBox();
        poseStack.translate(-(box.minX + box.maxX) / 2, -(box.minY + box.maxY) / 2, -(box.minZ + box.maxZ) / 2);
        item.submit(poseStack, collector, 15728880, OverlayTexture.NO_OVERLAY, 0);
    }

    @Override
    protected float getTranslateY(int height, int guiScale) {
        return height / 2.0f;
    }

    @Override
    protected String getTextureLabel() {
        return "customglint guide block";
    }
}
