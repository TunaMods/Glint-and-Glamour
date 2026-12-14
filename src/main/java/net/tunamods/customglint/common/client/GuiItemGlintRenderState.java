package net.tunamods.customglint.common.client;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import org.joml.Matrix3x2f;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;

/**
 * The live overlay of one glint layer over a glinted item's cached GUI icon, a quad per colour pass, the GUI
 * analog of one glint layer in the world {@code applyGlint}. {@code GuiRendererMixin} emits one of these per layer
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
    // A quad per pass, drawn in order: one for a layer that shows one color, one per color for a layer that
    // shows them all at once. Each pass has its ARGB color and its scroll vector (design UV, wrapped to 0..1,
    // times 16000, a short each).
    private int passes;
    private int[] passColor = new int[1], passScrollX = new int[1], passScrollY = new int[1];
    private int psPacked;                 // patternScale * 4096 (short)
    private int modeAspect;               // guiScale (low 7 bits) | atlas-mode bit 7 | atlas cell (bits 8-15)
    private @Nullable ScreenRectangle scissorArea;
    private @Nullable ScreenRectangle bounds;
    private RenderPipeline pipeline;
    private int trimXW, trimYMode;        // see trimXW, -1 off a TRIM pipeline

    private GuiItemGlintRenderState() {}

    // One state per glint layer per icon per frame, and the GUI holds them for that frame only, so they are
    // reused from frame to frame: 90 icons of 8 layers of 8 colours were 5760 states and 524 KB a frame when each
    // was made new and each color had its own (suites 224535 and 225609, gui_glint_8x8_simultaneous). A state per
    // color was also a GUI element per color, and a shader mod's hook on the GUI's vertex builder allocates per
    // element: 225 KB a frame in that scene (suite 234227). Render thread only.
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
            @Nullable ScreenRectangle scissorArea, @Nullable ScreenRectangle bounds, RenderPipeline pipeline,
            int trimXW, int trimYMode) {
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
        s.passes = 1;
        s.passColor[0] = color;
        s.passScrollX[0] = scrollXPacked;
        s.passScrollY[0] = scrollYPacked;
        s.psPacked = psPacked; s.modeAspect = modeAspect;
        s.scissorArea = scissorArea;
        s.bounds = bounds;
        s.pipeline = pipeline;
        s.trimXW = trimXW;
        s.trimYMode = trimYMode;
        return s;
    }

    // Another pass over the same quad, drawn after the ones before it.
    public void addPass(int color, int scrollXPacked, int scrollYPacked) {
        if (passes == passColor.length) {
            int size = passes * 2;
            passColor = Arrays.copyOf(passColor, size);
            passScrollX = Arrays.copyOf(passScrollX, size);
            passScrollY = Arrays.copyOf(passScrollY, size);
        }
        passColor[passes] = color;
        passScrollX[passes] = scrollXPacked;
        passScrollY[passes] = scrollYPacked;
        passes++;
    }

    @Override
    public void buildVertices(VertexConsumer vc) {
        for (int pass = 0; pass < passes; pass++) {
            emit(vc, pass, x0, y0, u0, v0);
            emit(vc, pass, x0, y1, u0, v1);
            emit(vc, pass, x1, y1, u1, v1);
            emit(vc, pass, x1, y0, u1, v0);
        }
    }

    private void emit(VertexConsumer vc, int pass, int x, int y, float u, float v) {
        vc.addVertexWith2DPose(this.pose, (float) x, (float) y)
          .setUv(u, v)
          .setUv1(this.passScrollX[pass], this.passScrollY[pass])
          .setUv2(this.psPacked, this.modeAspect)
          .setColor(this.passColor[pass]);
        if (this.trimXW >= 0) setTrimPlace(vc, this.trimXW, this.trimYMode);
    }

    // Where an icon's armor trim sprite sits on its atlas, in texels, for the TRIM pipelines. The sprite is square.
    // A float holds 24 bits whole and a normal three bytes of 0 to 254, so the place is split over the two.
    private static final int TRIM_PLACE_BITS = 14, TRIM_WIDTH_BITS = 10;
    private static final int TRIM_MAX_PLACE = (1 << TRIM_PLACE_BITS) - 1, TRIM_MAX_WIDTH = (1 << TRIM_WIDTH_BITS) - 1;
    // The trim's own glint, on its texels alone. Without it a glyph is the piece's glint, kept off them.
    public static final int TRIM_ONLY = 1 << 16;

    // x and the width, for the line width. -1 when the sprite can't be placed this way.
    public static int trimXW(int x, int y, int width, int height) {
        if (width != height || width < 1 || width > TRIM_MAX_WIDTH || x < 0 || y < 0 || x > TRIM_MAX_PLACE
                || y > TRIM_MAX_PLACE) return -1;
        return x | width << TRIM_PLACE_BITS;
    }

    // yMode is y, with TRIM_ONLY or without, for the normal: y as two bytes, the mode as the third.
    public static void setTrimPlace(VertexConsumer vc, int xw, int yMode) {
        int y = yMode & 0xFFFF;
        vc.setNormal(normalByte(y % 255), normalByte(y / 255), normalByte(yMode >> 16)).setLineWidth((float) xw);
    }

    // A normal component is a signed byte of -127 to 127, written by truncating value * 127: the half step keeps
    // that from landing one short.
    private static float normalByte(int value) {
        int k = value - 127;
        return (k + (k >= 0 ? 0.5f : -0.5f)) / 127.0f;
    }

    @Override
    public RenderPipeline pipeline() {
        return this.pipeline;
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
