package net.tunamods.customglint.module.guide.client;

import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.pip.PictureInPictureRenderState;
import net.minecraft.world.level.block.state.BlockState;

import javax.annotation.Nullable;

// A block turning in a GUI rect (GuideBlockRenderer), for the guide's block pages. spin in degrees, scale the
// block's edge in GUI pixels.
public record GuideBlockRenderState(BlockState block, float spin, int x0, int y0, int x1, int y1, float scale,
                                    @Nullable ScreenRectangle scissorArea, @Nullable ScreenRectangle bounds)
        implements PictureInPictureRenderState {
    public GuideBlockRenderState(BlockState block, float spin, int x0, int y0, int x1, int y1, float scale,
                                 @Nullable ScreenRectangle scissorArea) {
        this(block, spin, x0, y0, x1, y1, scale, scissorArea,
                PictureInPictureRenderState.getBounds(x0, y0, x1, y1, scissorArea));
    }
}