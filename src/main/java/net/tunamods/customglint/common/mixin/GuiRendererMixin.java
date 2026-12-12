package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.GuiItemAtlas;
import net.minecraft.client.gui.render.GuiRenderer;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.state.gui.BlitRenderState;
import net.minecraft.client.renderer.state.gui.GuiItemRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Util;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CgGlintHolder;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlintPipelines;
import net.tunamods.customglint.common.client.GnetumProbe;
import net.tunamods.customglint.common.client.GuiItemChromaticRenderState;
import net.tunamods.customglint.common.client.GuiItemGlintRenderState;
import org.joml.Matrix3x2f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Inventory-icon glow halo: a ring around a glowing item's GUI icon, in the item's glow colour(s). The
 * 26.1 analog of 1.21.1's {@code doGuiItemOutline} (which drew 4 one-pixel-offset copies of the item via
 * {@code ItemRenderer.render}). That immediate path is gone, GUI items render into a cached
 * {@link GuiItemAtlas} slot and are blitted, AND the 26.1 GUI sorts blits by (scissor, pipeline), not
 * submission order, so a "behind the item" copy can't be guaranteed.
 *
 * <p>Instead we add ONE blit of the slot texture through {@link GlintPipelines#GUI_ITEM_OUTLINE} on a quad
 * GROWN by {@link #OUTLINE_MARGIN} item-pixels (scissor grown to match), whose shader does a uniform outward
 * dilation of the item: it emits the flat glow colour in the {@code OUTLINE_MARGIN}-px border around the
 * silhouette and discards over the icon itself, so drawing on top is fine. Every sample maps back into the
 * item's own slot, so the halo can't read a neighbouring icon. Order-independent, works despite the 26.1
 * GUI sorting blits by pipeline rather than submission order.
 *
 * <p>Glow comes off the item's render state (set by {@code ItemModelResolverMixin}); the colour resolves
 * like everywhere else: glow colours first (animated), then glint layer 0, else white.
 */
@Mixin(GuiRenderer.class)
public class GuiRendererMixin {

    /** Halo thickness in ITEM pixels, the blit quad is grown by this much on every side to give the outward
     *  halo room outside the 16x16 icon. MUST equal {@code MARGIN} in {@code core/gui_item_outline.fsh}
     *  (the shader derives its SCALE and dilation radius from the same value). Tune both together. */
    private static final int OUTLINE_MARGIN = 1;

    @Shadow @Final private GuiRenderState renderState;

    @Inject(method = "submitBlitFromItemAtlas", at = @At("HEAD"), require = 0)
    private void cg_itemGlowHalo(GuiItemRenderState itemState, GuiItemAtlas.SlotView slotView, CallbackInfo ci) {
        long started = GlintProfiler.begin();
        boolean added = cg_glowHalo(itemState, slotView);
        GlintProfiler.end(GlintProfiler.Stat.GUI_GLOW, started);
        if (added && GnetumProbe.inHudPass()) GlintProfiler.count(GlintProfiler.Stat.GNETUM_HUD);
    }

    private boolean cg_glowHalo(GuiItemRenderState itemState, GuiItemAtlas.SlotView slotView) {
        ItemStackRenderState rs = itemState.itemStackRenderState();
        if (!(rs instanceof CgGlintHolder holder)) return false;
        boolean glowing = holder.customglint$isGlowing();
        int[] gc = holder.customglint$getGlowColors();
        boolean hasColors = gc != null && gc.length > 0;
        if (!glowing && !hasColors) return false;

        // Use game time (computeAnimatedGlowColor), NOT the wall-clock GUI variant, so the halo runs on the
        // same clock as the trim's tinted edge texture (GlowTintSource, also game time) and the in-world ring.
        // The halo carries GLOW_RING_PHASE_OFFSET (half a cycle) so it sits out of phase with the edge: when
        // the edge is on one colour the ring is half a step behind it, matching the in-world outline ring.
        int color;
        if (hasColors) {
            color = CustomGlintRenderer.computeAnimatedGlowColor(gc, holder.customglint$getGlowSpeed(),
                    holder.customglint$getGlowInterp(), CustomGlintRenderer.GLOW_RING_PHASE_OFFSET);
        } else {
            // Auto glow follows glint layer 0's colours on the SAME glow clock as the tint (GlowTintSource
            // animates those same colours), offset by the ring phase, not the glint's own animation.
            CustomGlint.Data glint = holder.customglint$getGlint();
            color = (glint != null && glint.layers().length > 0)
                    ? CustomGlintRenderer.computeAnimatedGlowColor(glint.layers()[0].colors(),
                            holder.customglint$getGlowSpeed(), holder.customglint$getGlowInterp(),
                            CustomGlintRenderer.GLOW_RING_PHASE_OFFSET)
                    : 0xFFFFFFFF;
        }

        // Pack guiScale into the colour's alpha byte. The shader needs the slot UV size s; the atlas slot is
        // ALWAYS 16*guiScale texels, so s = 16*guiScale/atlasSize can be computed EXACTLY shader-side from just
        // guiScale, no fwidth, no rounding, no clamp. (The earlier scheme packed the quad's on-screen px size
        // and recovered s via fwidth; on the big zoomed wand preview that value overflowed 7 bits, clamped, and
        // corrupted s, which tore the outline into cross lines. guiScale is small and exact.)
        int guiScale = CustomGlintRenderer.frameGuiScale();
        color = (color & 0x00FFFFFF) | (guiScale << 24);

        TextureSetup tex = cg_single(slotView.textureView(),
                RenderSystem.getSamplerCache().getRepeat(FilterMode.NEAREST));
        // Grow the blit quad by OUTLINE_MARGIN item-pixels on every side so the outward halo has room to draw
        // OUTSIDE the 16x16 icon. UVs stay pinned to the atlas slot, so the icon appears at SCALE inside the
        // bigger quad and the shader fills the surrounding border. (x/y are pose-local; the pose scales them.)
        int x0 = itemState.x() - OUTLINE_MARGIN, y0 = itemState.y() - OUTLINE_MARGIN;
        int x1 = itemState.x() + 16 + OUTLINE_MARGIN, y1 = itemState.y() + 16 + OUTLINE_MARGIN;
        // Clip the halo to the item's on-screen SLOT BOUNDS so it can't bleed past the slot into neighbouring
        // slots or other UI. bounds() is the 16x16 item rect transformed by the pose and already intersected
        // with the active menu scissor, i.e. exactly the slot the icon occupies on screen. The outward halo
        // still shows because item sprites carry a transparent border inside their 16x16, leaving room within
        // the slot; a sprite that bleeds to the very edge simply loses the halo on that edge rather than
        // spilling over. Falls back to scissorArea() if bounds() is somehow absent.
        ScreenRectangle scissor = itemState.bounds() != null ? itemState.bounds() : itemState.scissorArea();
        renderState.addBlitToCurrentLayer(new BlitRenderState(
                GlintPipelines.GUI_ITEM_OUTLINE, tex, itemState.pose(),
                x0, y0, x1, y1,
                slotView.u0(), slotView.u1(), slotView.v0(), slotView.v1(), color, scissor));
        return true;
    }

    /**
     * Draws the animated glint LIVE over the cached icon, for items flagged by {@code CuboidItemModelWrapperMixin}
     * as overlay items (flat GUI icons whose base is cached static instead of re-baking every frame). One
     * {@link GuiItemGlintRenderState} is emitted per glint layer/colour, the GUI analog of {@code applyGlint}'s
     * per-layer multi-consumer, added as a GLYPH so it draws on top of the opaque icon (glyphs render after
     * the node's sorted elements). The scroll scalars are wall-clock, matching the in-hand glint exactly.
     */
    @Inject(method = "submitBlitFromItemAtlas", at = @At("HEAD"), require = 0)
    private void cg_itemGlintOverlay(GuiItemRenderState itemState, GuiItemAtlas.SlotView slotView, CallbackInfo ci) {
        long started = GlintProfiler.begin();
        boolean added = cg_glintOverlay(itemState, slotView);
        GlintProfiler.end(GlintProfiler.Stat.GUI_GLINT, started);
        if (added && GnetumProbe.inHudPass()) GlintProfiler.count(GlintProfiler.Stat.GNETUM_HUD);
    }

    private boolean cg_glintOverlay(GuiItemRenderState itemState, GuiItemAtlas.SlotView slotView) {
        ItemStackRenderState rs = itemState.itemStackRenderState();
        if (!(rs instanceof CgGlintHolder holder)) return false;
        CustomGlint.Data glint = holder.customglint$isGuiGlintOverlay() ? holder.customglint$getGlint() : null;
        CustomGlint.Data trimGlint = holder.customglint$getTrimGlint();
        TextureAtlasSprite trim = trimGlint != null ? holder.customglint$getTrimSprite() : null;
        if (glint == null && trim == null) return false;

        // Where the trim sprite sits on its atlas. Its width in 16ths sizes the trim glyphs' pattern; its place,
        // when it is on the atlas's 16-texel grid, lets the piece's own glyphs find its texels and stay off them.
        GpuTextureView trimAtlas = null;
        int sixteenths = 0, trimPlace = -1;
        if (trim != null) {
            var atlas = Minecraft.getInstance().getTextureManager().getTexture(trim.atlasLocation());
            trimAtlas = atlas != null ? atlas.getTextureView() : null;
            if (trimAtlas != null) {
                float w = trimAtlas.getWidth(0), h = trimAtlas.getHeight(0);
                sixteenths = Math.round((trim.getU1() - trim.getU0()) * w / 16.0f);
                float x = trim.getU0() * w / 16.0f, y = trim.getV0() * h / 16.0f;
                int gridX = Math.round(x), gridY = Math.round(y);
                boolean square = sixteenths == Math.round((trim.getV1() - trim.getV0()) * h / 16.0f);
                if (square && Math.abs(x - gridX) < 0.01f && Math.abs(y - gridY) < 0.01f
                        && gridX <= 254 && gridY <= 254 && sixteenths <= 254) {
                    trimPlace = gridX | gridY << 8 | sixteenths << 16;
                }
            }
            if (trimAtlas == null || sixteenths < 1 || sixteenths > 127) trim = null;
        }
        GpuSampler clampNearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
        if (glint != null) {
            // guiScale only, the shader derives the slot UV size from it. (The block-atlas aspect that used to
            // ride the high bits is gone: forGlint's U:V density ratio is intrinsic, reproduced by a constant
            // 0.5 in the shader, not atlas-derived.)
            boolean offTrim = trim != null && trimPlace >= 0;
            cg_emitLayers(glint, itemState, slotView.textureView(),
                    RenderSystem.getSamplerCache().getRepeat(FilterMode.NEAREST),
                    slotView.u0(), slotView.u1(), slotView.v0(), slotView.v1(), CustomGlintRenderer.frameGuiScale(),
                    false, offTrim ? trimAtlas : null, offTrim ? trimPlace : -1);
        }
        if (trim != null) {
            // The trim's own glint, on the trim's texels alone: the same glyphs with the trim sprite's atlas as
            // the mask and the sprite's rect as their UVs (the TRIM_ICON pipelines). A flat icon fills its slot
            // with the sprite, so the sprite's corners are the glyph's.
            cg_emitLayers(trimGlint, itemState, trimAtlas, clampNearest,
                    trim.getU0(), trim.getU1(), trim.getV0(), trim.getV1(), sixteenths, true, null, -1);
        }
        return true;
    }

    // One glyph per layer and color of glint over the icon. mask is what cuts them to shape: the cached slot, with
    // scale the GUI scale, or for trimIcon the trim sprite's atlas, with scale the sprite's width in 16ths.
    // offTrim, with trimPlace, is the trim sprite's atlas for the piece's own glyphs to stay off its texels.
    private void cg_emitLayers(CustomGlint.Data glint, GuiItemRenderState itemState, GpuTextureView mask,
            GpuSampler slotSampler, float u0, float u1, float v0, float v1, int guiScale, boolean trimIcon,
            @Nullable GpuTextureView offTrim, int trimPlace) {
        GpuSampler designSampler = GlintPipelines.glintSampler();
        long millis = Util.getMillis();
        int x0 = itemState.x(), y0 = itemState.y();
        int x1 = x0 + 16, y1 = y0 + 16;
        ScreenRectangle scissor = itemState.scissorArea();
        ScreenRectangle bounds = itemState.bounds() != null ? itemState.bounds() : scissor;

        RenderPipeline pipeline = trimIcon ? GlintPipelines.GUI_ITEM_GLINT_TRIM
                : offTrim != null ? GlintPipelines.GUI_ITEM_GLINT_OFF_TRIM : GlintPipelines.GUI_ITEM_GLINT;
        CustomGlint.Layer[] layers = glint.layers();
        for (int li = 0; li < layers.length; li++) {
            CustomGlint.Layer layer = layers[li];
            // Procedural chromatic: no design texture, emit ONE glyph through the gui_chromatic pipeline,
            // palette on Sampler1, seed + colour count packed into the vertex payload (the shader composites
            // every colour itself, so no per-colour loop).
            if (CustomGlint.isChromatic(layer)) {
                int[] chromaCols = CustomGlintRenderer.chromaticColors(layer.colors());
                Identifier palId = CustomGlintRenderer.paletteTexture(chromaCols);
                var palTex = Minecraft.getInstance().getTextureManager().getTexture(palId);
                GpuTextureView palView = palTex != null ? palTex.getTextureView() : null;
                if (palView == null) continue;
                TextureSetup ctex = cg_setup(mask, slotSampler, palView, designSampler, offTrim);
                // × the flat-item match factor so the inventory icon's oil-slick density equals the in-world
                // held item's (and thus worn armor's). The world flat-item RT applies the same factor.
                int psPackedC = Math.min(32767, Math.round(
                        layer.patternScale() * CustomGlintRenderer.chromaticFlatItemMatch() * 4096.0f));
                // Pack morph speed into UV2.y's high bits (guiScale stays in the low 7), so the GUI morph
                // tracks the trim's speed exactly like the world chromatic's TextureMat[2][0].
                int speedQ = Math.max(1, Math.min(255, Math.round((float) layer.speed() * 16.0f)));
                int guiSpeedPacked = (guiScale & 127) | (speedQ << 7);
                renderState.addGlyphToCurrentLayer(new GuiItemChromaticRenderState(ctex, itemState.pose(),
                        x0, y0, x1, y1, u0, u1, v0, v1,
                        layer.seed() & 0xFFFF, chromaCols.length, psPackedC, guiSpeedPacked, scissor, bounds,
                        trimIcon ? GlintPipelines.GUI_ITEM_CHROMATIC_TRIM
                                : offTrim != null ? GlintPipelines.GUI_ITEM_CHROMATIC_OFF_TRIM : GlintPipelines.GUI_ITEM_CHROMATIC,
                        trimPlace));
                continue;
            }
            // Prefer the shared design atlas: every glinted icon's glyph then carries the SAME TextureSetup
            // (shared slot atlas + shared design atlas), so the GUI mesher batches them into ONE draw instead
            // of flushing a draw per distinct design. The design is selected in-shader from the cell index
            // packed into the payload (bit 7 = atlas mode, bits 8-15 = cell). Designs the atlas doesn't hold
            // (CHROMATIC aside, beyond capacity, or a load failure) fall back to the per-design texture.
            TextureSetup tex;
            int modeAspect;
            Integer cell = CustomGlintRenderer.guiDesignCellIndex(layer.design());
            GpuTextureView atlasView = cell != null ? CustomGlintRenderer.guiDesignAtlasView() : null;
            if (cell != null && atlasView != null) {
                tex = cg_setup(mask, slotSampler,
                        atlasView, CustomGlintRenderer.guiDesignAtlasSampler(), offTrim);
                modeAspect = (guiScale & 127) | (1 << 7) | ((cell & 255) << 8);
            } else {
                Identifier texId = CustomGlintRenderer.getTexture(layer.design());
                if (texId == null) continue;
                // Mirror the chromatic branch's guard: getTexture(texId) can return null/placeholder if the
                // design was released between a resource reload and this frame; getTextureView() would NPE.
                var designTex = Minecraft.getInstance().getTextureManager().getTexture(texId);
                GpuTextureView designView = designTex != null ? designTex.getTextureView() : null;
                if (designView == null) continue;
                tex = cg_setup(mask, slotSampler, designView, designSampler, offTrim);
                modeAspect = guiScale & 127;
            }
            int[] colors = EntityGlintRender.layerColors(layer);
            int cc = Math.max(1, colors.length);
            // patternScale as 12-bit fixed point, clamped to the int16 the payload field can hold.
            int psPacked = Math.min(32767, Math.round(layer.patternScale() * 4096.0f));
            int scrollDir = layer.scrollDir();
            float scrollOffset = layer.scrollOffset();
            if (layer.simultaneous()) {
                for (int i = 0; i < colors.length; i++) {
                    cg_emitGlint(tex, itemState.pose(), x0, y0, x1, y1, u0, u1, v0, v1, colors[i],
                            layer.speed(), i, cc, psPacked, modeAspect, scrollDir, scrollOffset, millis, scissor, bounds,
                            pipeline, trimPlace);
                }
            } else {
                cg_emitGlint(tex, itemState.pose(), x0, y0, x1, y1, u0, u1, v0, v1,
                        CustomGlintRenderer.computeAnimatedColorGui(glint, li),
                        layer.speed(), 0, cc, psPacked, modeAspect, scrollDir, scrollOffset, millis, scissor, bounds,
                        pipeline, trimPlace);
            }
        }
    }

    // The last setups built. Every glinted icon in a frame samples the same slot atlas, and with the design atlas
    // the same second texture too, so one TextureSetup serves them where each layer of each icon built its own.
    @Unique private static GpuTextureView cg_singleView, cg_doubleView0, cg_doubleView1;
    @Unique private static GpuSampler cg_singleSampler, cg_doubleSampler0, cg_doubleSampler1;
    @Unique private static TextureSetup cg_singleSetup, cg_doubleSetup;

    @Unique
    private static TextureSetup cg_single(GpuTextureView view, GpuSampler sampler) {
        if (cg_singleSetup == null || cg_singleView != view || cg_singleSampler != sampler) {
            cg_singleSetup = TextureSetup.singleTexture(view, sampler);
            cg_singleView = view;
            cg_singleSampler = sampler;
        }
        return cg_singleSetup;
    }

    @Unique
    private static TextureSetup cg_double(GpuTextureView view0, GpuSampler sampler0, GpuTextureView view1, GpuSampler sampler1) {
        if (cg_doubleSetup == null || cg_doubleView0 != view0 || cg_doubleSampler0 != sampler0
                || cg_doubleView1 != view1 || cg_doubleSampler1 != sampler1) {
            cg_doubleSetup = TextureSetup.doubleTexture(view0, sampler0, view1, sampler1);
            cg_doubleView0 = view0;
            cg_doubleSampler0 = sampler0;
            cg_doubleView1 = view1;
            cg_doubleSampler1 = sampler1;
        }
        return cg_doubleSetup;
    }

    // The two textures a glint glyph samples, with the trim sprite's atlas as a third for an OFF_TRIM pipeline.
    // The last one built is kept, as cg_double keeps its own: an icon's layers and colors all ask for the same.
    @Unique private static GpuTextureView cg_tripleView0, cg_tripleView1, cg_tripleView2;
    @Unique private static GpuSampler cg_tripleSampler0, cg_tripleSampler1;
    @Unique private static TextureSetup cg_tripleSetup;

    @Unique
    private static TextureSetup cg_setup(GpuTextureView view0, GpuSampler sampler0, GpuTextureView view1, GpuSampler sampler1,
            @Nullable GpuTextureView offTrim) {
        if (offTrim == null) return cg_double(view0, sampler0, view1, sampler1);
        if (cg_tripleSetup == null || cg_tripleView0 != view0 || cg_tripleSampler0 != sampler0
                || cg_tripleView1 != view1 || cg_tripleSampler1 != sampler1 || cg_tripleView2 != offTrim) {
            cg_tripleSetup = new TextureSetup(view0, view1, offTrim, sampler0, sampler1,
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
            cg_tripleView0 = view0;
            cg_tripleSampler0 = sampler0;
            cg_tripleView1 = view1;
            cg_tripleSampler1 = sampler1;
            cg_tripleView2 = offTrim;
        }
        return cg_tripleSetup;
    }

    private void cg_emitGlint(TextureSetup tex, Matrix3x2f pose, int x0, int y0, int x1, int y1,
            float u0, float u1, float v0, float v1, int color, double speed, int colorIdx, int cc, int psPacked,
            int modeAspect, int scrollDir, float scrollOffset, long millis, ScreenRectangle scissor, ScreenRectangle bounds,
            RenderPipeline pipeline, int trimPlace) {
        // Compute the 2D scroll vector exactly like GlintPipelines.itemAnimationMatrix so the GUI overlay
        // drifts the same direction/speed as the in-hand glint (wall-clock millis keeps them in lockstep).
        float scrollX, scrollY;
        float phase = (float) colorIdx / cc;
        if (scrollDir == CustomGlint.SCROLL_STATIC) {
            // Spread each color by its phase so a simultaneous+static layer fans the colors out instead of
            // stacking them on the same UV (matches itemAnimationMatrix's static branch).
            scrollX = scrollOffset + phase;
            scrollY = 0.0f;
        } else {
            long t = (long) (millis * 8.0 * speed);
            float f  = (float) (t % 110000L) / 110000.0f + phase;
            float f1 = (float) (t % 30000L)  /  30000.0f;
            float[] dir = GlintPipelines.scrollUnit(scrollDir);
            scrollX = (f + f1) * dir[0];
            scrollY = (f + f1) * dir[1];
        }
        // Wrap each axis to [0,1) (the design REPEATs) so it fits the int16 *16000 packing without overflow.
        scrollX -= (float) Math.floor(scrollX);
        scrollY -= (float) Math.floor(scrollY);
        int scrollXPacked = Math.round(scrollX * 16000.0f);
        int scrollYPacked = Math.round(scrollY * 16000.0f);
        renderState.addGlyphToCurrentLayer(GuiItemGlintRenderState.obtain(tex, pose,
                x0, y0, x1, y1, u0, u1, v0, v1,
                color, scrollXPacked, scrollYPacked, psPacked, modeAspect, scissor, bounds, pipeline, trimPlace));
    }
}
