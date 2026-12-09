package net.tunamods.customglint.common.client;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import org.joml.Matrix3x2f;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;

/**
 * One live glint-overlay quad over a glinted item's cached GUI icon, the GUI analog of one glint layer
 * (one colour) in the world {@code applyGlint}. {@code GuiRendererMixin} emits one of these per layer/colour
 * as a GLYPH on the item's node, so it draws on top of the opaque cached icon (glyphs draw after the node's
 * sorted elements). The base icon therefore no longer needs to re-bake every frame to animate the glint:
 * {@code CuboidItemModelWrapperMixin} stops forcing the foil/animated flag for flat GUI items, and this
 * overlay scrolls the glint live instead.
 *
 * <p>The shader ({@link GlintPipelines#GUI_ITEM_GLINT}) samples {@code Sampler0} (the cached slot) for the
 * silhouette mask and {@code Sampler1} (the grayscale design) for the pattern, animating via the per-vertex
 * payload packed below. See {@code core/gui_item_glint.{vsh,fsh}}.
 */
public final class GuiItemGlintRenderState implements GuiElementRenderState {

    private TextureSetup textureSetup;
    private Matrix3x2f pose;
    private int x0, y0, x1, y1;
    private float u0, u1, v0, v1;
    private int color;                    // animated layer colour, ARGB
    private int scrollXPacked, scrollYPacked; // scroll vector (design-UV, wrapped to 0..1) * 16000 (short)
    private int psPacked;                 // patternScale * 4096 (short)
    private int modeAspect;               // guiScale (low 7 bits) | atlas-mode bit 7 | atlas cell (bits 8-15)
    private @Nullable ScreenRectangle scissorArea;
    private @Nullable ScreenRectangle bounds;

    private GuiItemGlintRenderState() {}

    // One state per glint layer per colour per icon per frame, and the GUI holds them for that frame only, so
    // they are reused from frame to frame: 90 icons of 8 layers of 8 colours were 5760 states and 524 KB a frame
    // (suites 224535 and 225609, gui_glint_8x8_simultaneous). Render thread only.
    private static final ArrayList<GuiItemGlintRenderState> POOL = new ArrayList<>();
    private static int inUse, poolFrame = -1;
    // The most states one frame took since the last trim, and the frames counted toward the next.
    private static int windowPeak, windowFrames;

    // Once a frame, before the frame counter moves on (CustomGlintRenderer.endFrameBatches).
    static void trimPool() {
        if (poolFrame == CustomGlintRenderer.glintFrame()) windowPeak = Math.max(windowPeak, inUse);
        if (++windowFrames < CustomGlintRenderer.POOL_TRIM_FRAMES) return;
        if (POOL.size() > windowPeak) {
            POOL.subList(windowPeak, POOL.size()).clear();
            POOL.trimToSize();
        }
        windowPeak = 0;
        windowFrames = 0;
    }

    public static GuiItemGlintRenderState obtain(TextureSetup textureSetup, Matrix3x2f pose,
            int x0, int y0, int x1, int y1, float u0, float u1, float v0, float v1,
            int color, int scrollXPacked, int scrollYPacked, int psPacked, int modeAspect,
            @Nullable ScreenRectangle scissorArea, @Nullable ScreenRectangle bounds) {
        int frame = CustomGlintRenderer.glintFrame();
        if (frame != poolFrame) {
            poolFrame = frame;
            inUse = 0;
        }
        GuiItemGlintRenderState s;
        if (inUse < POOL.size()) {
            s = POOL.get(inUse);
        } else {
            s = new GuiItemGlintRenderState();
            POOL.add(s);
        }
        inUse++;
        s.textureSetup = textureSetup;
        s.pose = pose;
        s.x0 = x0; s.y0 = y0; s.x1 = x1; s.y1 = y1;
        s.u0 = u0; s.u1 = u1; s.v0 = v0; s.v1 = v1;
        s.color = color;
        s.scrollXPacked = scrollXPacked; s.scrollYPacked = scrollYPacked;
        s.psPacked = psPacked; s.modeAspect = modeAspect;
        s.scissorArea = scissorArea;
        s.bounds = bounds;
        return s;
    }

    @Override
    public void buildVertices(VertexConsumer vc) {
        emit(vc, x0, y0, u0, v0);
        emit(vc, x0, y1, u0, v1);
        emit(vc, x1, y1, u1, v1);
        emit(vc, x1, y0, u1, v0);
    }

    private void emit(VertexConsumer vc, int x, int y, float u, float v) {
        vc.addVertexWith2DPose(this.pose, (float) x, (float) y)
          .setUv(u, v)
          .setUv1(this.scrollXPacked, this.scrollYPacked)
          .setUv2(this.psPacked, this.modeAspect)
          .setColor(this.color);
    }

    @Override
    public RenderPipeline pipeline() {
        return GlintPipelines.GUI_ITEM_GLINT;
    }

    @Override
    public TextureSetup textureSetup() {
        return this.textureSetup;
    }

    @Override
    public @Nullable ScreenRectangle scissorArea() {
        return this.scissorArea;
    }

    @Override
    public @Nullable ScreenRectangle bounds() {
        return this.bounds;
    }
}
