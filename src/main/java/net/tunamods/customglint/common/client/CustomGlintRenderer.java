package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.shaders.Uniform;
import com.google.common.collect.MapMaker;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.block.model.BakedQuad;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.logging.LogUtils;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.GlintProfiler.Stat;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.Cleaner;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SequencedMap;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static net.tunamods.customglint.CustomGlintMod.MOD_ID;

import net.tunamods.customglint.common.CustomGlint.Data;
import net.tunamods.customglint.common.CustomGlint.Layer;

/**
 * Client-only rendering backend. Split out of {@link CustomGlint} so that the data-API class
 * remains loadable on dedicated servers (where {@link RenderStateShard} and other client classes
 * are absent).
 */
public final class CustomGlintRenderer extends RenderStateShard {

    private static final Logger LOGGER = LogUtils.getLogger();

    private static final Map<ResourceLocation, ResourceLocation> TEXTURE_CACHE = new HashMap<>();

    // Null for chromatic or a missing PNG, and the miss is cached too.
    @Nullable
    public static ResourceLocation getTexture(ResourceLocation design) {
        ResourceLocation cached = TEXTURE_CACHE.get(design);
        if (cached != null || TEXTURE_CACHE.containsKey(design)) return cached;
        ResourceLocation result = generateTexture(design);
        TEXTURE_CACHE.put(design, result);
        return result;
    }

    /**
     * Bind Sampler0 + the colour modulator for a textured glint draw. Normally the grayscale design goes on
     * Sampler0 and the colour rides {@code ColorModulator}; under a pack whose glint program ignores that
     * uniform (Photon) the colour is baked into the texture instead and the modulator stays white. See
     * {@link PhotonCompat}.
     */
    private static void bindGlintTexture(ResourceLocation design, float[] holder, float brightness) {
        if (irisOverridesShaders() && PhotonCompat.dropsGlintColor()) {
            ResourceLocation tinted = PhotonCompat.tintedDesign(design, holder, brightness);
            if (tinted != null) {
                RenderSystem.setShaderTexture(0, tinted);
                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, holder[3]);
                return;
            }
        }
        RenderSystem.setShaderTexture(0, getTexture(design));
        RenderSystem.setShaderColor(holder[0] * brightness, holder[1] * brightness,
                holder[2] * brightness, holder[3]);
    }

    public static void clearTextures() {
        Minecraft mc = Minecraft.getInstance();
        for (ResourceLocation loc : TEXTURE_CACHE.values())
            if (loc != null) mc.getTextureManager().release(loc);
        TEXTURE_CACHE.clear();
        PhotonCompat.clear();
        for (Runnable r : additionalReloadCleanup) {
            try { r.run(); } catch (Throwable t) {
                LOGGER.warn("[{}/CustomGlint] additional reload cleanup threw", MOD_ID, t);
            }
        }
        for (Map<?, GlintRT> cache : glintCaches()) {
            for (GlintRT g : cache.values()) evictRt(g.rt);
            cache.clear();
        }
        if (trimCover != null) { evictRt(trimCover); trimCover = null; }
        if (itemTrimCover != null) {
            evictRt(itemTrimCover);
            evictRt(itemTrimDepthCover);
            itemTrimCover = itemTrimDepthCover = null;
        }
        for (ResourceLocation loc : PALETTE_CACHE.values())
            if (loc != null) mc.getTextureManager().release(loc);
        PALETTE_CACHE.clear();
        PALETTE_REFS.clear();
        if (whiteTex != null) { mc.getTextureManager().release(whiteTex); whiteTex = null; }
        // The shader-TT tag set retains every RenderType it ever saw; drop it on reload (re-applied lazily)
        // so RenderTypes evicted above aren't pinned across reloads.
        SHADER_TT_TAGGED.clear();
        // Drop the entity RenderType verdict cache too, so it doesn't pin RT singletons across reloads.
        EntityGlintRender.GlintWrappingBufferSource.clearRtVerdictCache();
        // Free the private deferred GUI-glint source's per-RenderType buffers; the forGlint RTs they key on
        // were just evicted, so these native builders would dangle. The source + builders re-create lazily
        // next deferred GUI glint.
        for (ByteBufferBuilder b : GUI_GLINT_FIXED.values()) { try { b.close(); } catch (Throwable ignored) {} }
        GUI_GLINT_FIXED.clear();
        if (guiGlintSpare != null) { try { guiGlintSpare.close(); } catch (Throwable ignored) {} guiGlintSpare = null; }
        guiGlintSource = null;
        OVERFLOWED.clear();
        // Rebuild the shared GUI design atlas on the next inventory glint draw: its cells point at design
        // textures released above, and the block-atlas scale baked into its RenderType may have changed.
        invalidateGuiDesignAtlas();
        cachedAtlasW = 0;
        cachedAtlasH = 0;
        // The shield sheet repacks on reload, so the base sprite's UV extent (and its compensation) can move.
        shieldInvU = 0f;
    }

    // Block-atlas dimensions, read once and reused (the atlas only restitches on resource reload, which
    // resets these to 0 in clearTextures()). Avoids a getModelManager().getAtlas() lookup per glint draw.
    private static int cachedAtlasW = 0;
    private static int cachedAtlasH = 0;

    private static void ensureAtlasDims() {
        if (cachedAtlasW == 0) {
            TextureAtlas atlas = Minecraft.getInstance().getModelManager().getAtlas(TextureAtlas.LOCATION_BLOCKS);
            cachedAtlasW = atlas.width;
            cachedAtlasH = atlas.height;
        }
    }

    // The shield draws its glint through material.sprite().wrap() (BEWLR.renderByItem), which squeezes the
    // model's [0,1] UVs into the base shield sprite's small sub-rect of the SHIELD atlas. A glint sampled off
    // those UVs (the procedural chromatic slick) is compressed by that sub-rect's extent, so at the shared
    // special-item scale the shield's slick reads far more zoomed-in than the trident's (which draws unwrapped,
    // raw UVs). shieldInvU/V = 1/(sprite extent): multiply a special-item UV scale by it and the slick tiles
    // across the shield model's real UVs, matching the trident. Cached; recomputed after a reload.
    private static float shieldInvU = 0f, shieldInvV = 0f;

    private static void ensureShieldScale() {
        if (shieldInvU != 0f) return;
        float du = 0f, dv = 0f;
        try {
            TextureAtlasSprite s = ModelBakery.NO_PATTERN_SHIELD.sprite();
            du = s.getU1() - s.getU0();
            dv = s.getV1() - s.getV0();
        } catch (Throwable ignored) {
            // Sprite not resolvable (atlas not ready / renamed): fall back to a typical shield-sheet extent.
        }
        shieldInvU = du > 0f ? 1.0f / du : 8.0f;
        shieldInvV = dv > 0f ? 1.0f / dv : 8.0f;
    }

    private static ResourceLocation generateTexture(ResourceLocation design) {
        NativeImage gray = loadGrayscaleImage(design);
        if (gray == null) return null;
        Minecraft mc = Minecraft.getInstance();
        String safePath = design.getNamespace() + "/" + design.getPath().replace('/', '_').replace('.', '_');
        ResourceLocation loc = CustomGlint.res("glint/" + safePath);
        DynamicTexture dt = new DynamicTexture(gray);
        mc.getTextureManager().register(loc, dt);
        dt.bind();
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        return loc;
    }

    // Shared GUI design atlas (inventory glint batching)
    // A many-icon screen (creative tab, the Glint Table palettes) draws each glinted icon's glint through the
    // deferred GUI source (guiGlintBuffer); with a per-design texture, each distinct design is its own
    // RenderType and so its own draw (a palette of trims = dozens of draws/frame). Stitching every design into
    // ONE shared atlas lets every icon draw through the single guiAtlasGlintRenderType, batching them into one
    // draw no matter how many distinct designs are on screen. The per-icon design is picked in-shader from a
    // cell index carried on the vertex payload; each cell has a wrapped gutter so tiling stays clean. Ported
    // from the 26.1.2 branch (which atlases the GUI path the same way); only the image build lifts verbatim.
    private static final int GUI_ATLAS_CONTENT = 64;  // design content per cell (designs are <=64px)
    private static final int GUI_ATLAS_GUTTER  = 4;   // wrapped border per side (harmless under NEAREST; kept
                                                      // so the layout matches the shader + the 26.1.2 build)
    private static final int GUI_ATLAS_STRIDE  = GUI_ATLAS_CONTENT + 2 * GUI_ATLAS_GUTTER; // 72
    // Cell index rides one vertex short, and the atlas stays a sane texture; past this a design falls back to
    // the per-design draw (still correct, just its own draw).
    private static final int GUI_ATLAS_MAX_CELLS = 256;
    public static final ResourceLocation GUI_DESIGN_ATLAS_ID = CustomGlint.res("gui_design_atlas");
    private static boolean guiDesignAtlasBuilt = false;
    // A design missing here (chromatic, a load failure, past the cap) takes the per-design draw.
    private static final Map<ResourceLocation, Integer> GUI_DESIGN_CELLS = new HashMap<>();
    // Set by the full mod to include data-pack designs. Null: built-ins only.
    private static volatile Supplier<List<ResourceLocation>> guiAtlasDesignSource = null;

    public static void setGuiAtlasDesignSource(Supplier<List<ResourceLocation>> source) {
        guiAtlasDesignSource = source;
        invalidateGuiDesignAtlas();
    }

    /** Drops the built atlas (+ its RenderType, whose baked block-atlas scale may go stale) so the next glint
     *  draw restitches it. Call after the design list changes or a resource reload. No-op if not built. */
    public static void invalidateGuiDesignAtlas() {
        guiAtlasGlintRT = null;
        if (!guiDesignAtlasBuilt) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null) mc.getTextureManager().release(GUI_DESIGN_ATLAS_ID);
        GUI_DESIGN_CELLS.clear();
        guiDesignAtlasBuilt = false;
    }

    /** Builds the shared atlas once (lazily, on first inventory glint draw). The {@code built} flag is set
     *  first so a failed build degrades to the per-design fallback for the session instead of retrying every
     *  frame; a resource reload restitches it via {@link #clearTextures}. */
    private static void ensureGuiDesignAtlas() {
        if (guiDesignAtlasBuilt) return;
        guiDesignAtlasBuilt = true;
        List<ResourceLocation> designs;
        try {
            Supplier<List<ResourceLocation>> src = guiAtlasDesignSource;
            designs = src != null ? src.get() : Arrays.asList(CustomGlint.PATTERNS);
        } catch (Throwable t) {
            designs = Arrays.asList(CustomGlint.PATTERNS);
        }
        if (designs == null || designs.isEmpty()) designs = Arrays.asList(CustomGlint.PATTERNS);
        int count = Math.min(designs.size(), GUI_ATLAS_MAX_CELLS);
        int grid = Math.max(1, (int) Math.ceil(Math.sqrt(count)));  // cells per side, so grid*grid >= count
        int dim = grid * GUI_ATLAS_STRIDE;
        NativeImage atlas = new NativeImage(dim, dim, false);
        try {
            for (int i = 0; i < count; i++) {
                ResourceLocation design = designs.get(i);
                if (design == null || CustomGlint.isChromatic(design)) continue; // procedural: no texture
                NativeImage gray = loadGrayscaleImage(design);
                if (gray == null) continue;                                       // missing → per-design fallback
                try {
                    int col = i % grid, row = i / grid;
                    int ox = col * GUI_ATLAS_STRIDE, oy = row * GUI_ATLAS_STRIDE;
                    int sw = gray.getWidth(), sh = gray.getHeight();
                    for (int gy = 0; gy < GUI_ATLAS_STRIDE; gy++) {
                        for (int gx = 0; gx < GUI_ATLAS_STRIDE; gx++) {
                            // Cell-local coord (content origin at GUTTER,GUTTER) wrapped into the design, so the
                            // gutter holds the opposite-edge texels for seam-free tiling.
                            int lx = gx - GUI_ATLAS_GUTTER, ly = gy - GUI_ATLAS_GUTTER;
                            int cx = ((lx % GUI_ATLAS_CONTENT) + GUI_ATLAS_CONTENT) % GUI_ATLAS_CONTENT;
                            int cy = ((ly % GUI_ATLAS_CONTENT) + GUI_ATLAS_CONTENT) % GUI_ATLAS_CONTENT;
                            atlas.setPixelRGBA(ox + gx, oy + gy,
                                    gray.getPixelRGBA(cx * sw / GUI_ATLAS_CONTENT, cy * sh / GUI_ATLAS_CONTENT));
                        }
                    }
                    GUI_DESIGN_CELLS.put(design, i);
                } finally {
                    gray.close();
                }
            }
            // DynamicTexture takes ownership of `atlas` on register (don't close it on the success path).
            DynamicTexture dt = new DynamicTexture(atlas);
            Minecraft.getInstance().getTextureManager().register(GUI_DESIGN_ATLAS_ID, dt);
            dt.bind();
            // CLAMP (fract + the gutter do the tiling in-shader; the sampler must not wrap across cells) +
            // NEAREST (the per-design path's filter, so the atlased glint reads identically).
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        } catch (Throwable t) {
            atlas.close();
            GUI_DESIGN_CELLS.clear();
            LOGGER.warn("[{}/CustomGlint] GUI design atlas build failed; falling back to per-design glint draws", MOD_ID, t);
        }
    }

    @Nullable
    public static Integer guiDesignCellIndex(ResourceLocation design) {
        ensureGuiDesignAtlas();
        return GUI_DESIGN_CELLS.get(design);
    }

    // The caller closes the image.
    @Nullable
    private static NativeImage loadGrayscaleImage(ResourceLocation design) {
        // The chromatic design is procedural (no PNG). Callers branch to forChromatic* before reaching the
        // texture path; this guard keeps any stragglers (compat stencil paths) from probing the resource
        // manager; they get null and skip, so chromatic silently no-ops there rather than crashing.
        if (CustomGlint.isChromatic(design)) return null;
        Minecraft mc = Minecraft.getInstance();
        NativeImage source;
        try {
            var resource = mc.getResourceManager().getResource(design);
            if (resource.isEmpty()) return null;
            try (InputStream stream = resource.get().open()) {
                source = NativeImage.read(stream);
            }
        } catch (IOException e) {
            return null;
        }
        NativeImage gray = null;
        try {
            gray = new NativeImage(source.getWidth(), source.getHeight(), false);
            for (int y = 0; y < source.getHeight(); y++) {
                for (int x = 0; x < source.getWidth(); x++) {
                    int px = source.getPixelRGBA(x, y);   // ABGR: (A<<24)|(B<<16)|(G<<8)|R
                    int r =  px        & 0xFF;
                    int g = (px >>  8) & 0xFF;
                    int b = (px >> 16) & 0xFF;
                    int a = (px >> 24) & 0xFF;
                    int lum = (r + g + b) / 3;
                    gray.setPixelRGBA(x, y, (a << 24) | (lum << 16) | (lum << 8) | lum);
                }
            }
        } catch (Throwable t) {
            if (gray != null) gray.close();
            throw t;
        } finally {
            source.close();
        }
        return gray;
    }

    /** Atlased GUI item-glint core shader: samples the shared design atlas cell selected per-vertex, so every
     *  glinted inventory icon batches into one draw. Declared before its shard to avoid a forward reference,
     *  mirroring {@code glintCutoutShader}. Assigned in {@link #registerShaders}. */
    private static ShaderInstance guiItemGlintShader;
    private static final ShaderStateShard GUI_ATLAS_GLINT_SHADER_SHARD =
            new ShaderStateShard(() -> guiItemGlintShader);
    private static RenderType guiAtlasGlintRT;

    /** The single shared RenderType for atlased GUI glint: every glinted inventory icon whose design is in the
     *  atlas draws through this ONE type, so the deferred GUI drain collapses them into a single draw. The atlas
     *  is Sampler0; colour/scroll/scale/cell ride the vertex payload; TextureMat carries the constant per-axis
     *  block-atlas scale (matching forGlint). EQUAL depth against the icons' committed depth, like forGlint.
     *  Null until the gui_item_glint shader loads. Nulled on reload so its baked scale can't go stale. */
    public static RenderType guiAtlasGlintRenderType() {
        if (guiItemGlintShader == null) return null;
        if (guiAtlasGlintRT == null) {
            GlintProfiler.count(Stat.RT_BUILD);
            ensureAtlasDims();
            final float scaleU = 8.0f * cachedAtlasW / 1024.0f;   // same calibration as forGlint's isItem scale
            final float scaleV = 8.0f * cachedAtlasH / 512.0f;
            guiAtlasGlintRT = RenderType.create(
                    MOD_ID + ":gui_atlas_glint",
                    DefaultVertexFormat.NEW_ENTITY,
                    VertexFormat.Mode.QUADS,
                    256, false, false,
                    RenderType.CompositeState.builder()
                            .setShaderState(GUI_ATLAS_GLINT_SHADER_SHARD)
                            .setTextureState(new TextureStateShard(GUI_DESIGN_ATLAS_ID, false, false))
                            .setWriteMaskState(COLOR_WRITE)
                            .setCullState(NO_CULL)
                            .setDepthTestState(EQUAL_DEPTH_TEST)
                            .setTransparencyState(GLINT_TRANSPARENCY)
                            // TextureMat diagonal = the constant per-axis block-atlas scale; the scroll is
                            // per-vertex, so this stays constant across the whole batch. scaling() (not raw m00/
                            // m11 setters) so joml's identity-property flag is cleared and the scale isn't ignored.
                            .setTexturingState(new TexturingStateShard(MOD_ID + ":gui_atlas_glint_tx",
                                    () -> setTextureMatrix(TEX_MATRIX.get().scaling(scaleU, scaleV, 1.0f)),
                                    RenderSystem::resetTextureMatrix))
                            .createCompositeState(false));
        }
        return guiAtlasGlintRT;
    }

    /** Per-vertex injector for the atlased GUI glint. The icon's own quads render once into this (wrapping the
     *  shared atlas RT's deferred buffer); it forces every vertex to carry this icon-layer's premultiplied
     *  colour, pre-fract'd scroll, patternScale and atlas cell, which a batched draw can't pass per item.
     *  Position + UV0 pass through; overlay/light (setUv1/setUv2) are REPLACED. Mirrors GlowOutlineRenderer's
     *  SilhouetteConsumer. Reused per icon (a GUI icon renders synchronously), like COLOR_BUF / TEX_MATRIX. */
    public static final class GuiAtlasGlintConsumer implements VertexConsumer {
        private VertexConsumer delegate;
        private int cr, cg, cb;      // premultiplied colour, 0..255
        private int sx16, sy16;      // scroll x16000, pre-fract'd to [0,16000)
        private int ps4096, cell;    // patternScale x4096 (clamped) ; atlas cell index

        GuiAtlasGlintConsumer set(VertexConsumer delegate, int cr, int cg, int cb,
                                  int sx16, int sy16, int ps4096, int cell) {
            this.delegate = delegate; this.cr = cr; this.cg = cg; this.cb = cb;
            this.sx16 = sx16; this.sy16 = sy16; this.ps4096 = ps4096; this.cell = cell;
            return this;
        }
        @Override public VertexConsumer addVertex(float x, float y, float z) { delegate.addVertex(x, y, z); return this; }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { delegate.setColor(cr, cg, cb, 255); return this; }
        @Override public VertexConsumer setUv(float u, float v) { delegate.setUv(u, v); return this; }
        @Override public VertexConsumer setUv1(int u, int v) { delegate.setUv1(sx16, sy16); return this; }
        @Override public VertexConsumer setUv2(int u, int v) { delegate.setUv2(ps4096, cell); return this; }
        @Override public VertexConsumer setNormal(float nx, float ny, float nz) { delegate.setNormal(nx, ny, nz); return this; }
    }
    private static final ThreadLocal<GuiAtlasGlintConsumer> GUI_ATLAS_CONSUMER =
            ThreadLocal.withInitial(GuiAtlasGlintConsumer::new);

    /** The atlased GUI-glint consumer for one icon-layer (wrapping the shared atlas RT's deferred buffer), or
     *  null if this design isn't atlased so the caller falls back to {@link #forGlint}. {@code color} is the
     *  animated ARGB (alpha = the layer's opacity); it is premultiplied here to match forGlint's ColorModulator. */
    public static VertexConsumer guiAtlasGlintBuffer(Data glint, int layerIdx, int colorIdx, int color) {
        Layer layer = glint.layers()[layerIdx];
        Integer cell = guiDesignCellIndex(layer.design());
        if (cell == null) return null;
        RenderType rt = guiAtlasGlintRenderType();
        if (rt == null) return null;
        float a = ((color >> 24) & 0xFF) / 255.0f;
        int cr = Math.round(((color >> 16) & 0xFF) * a);
        int cg = Math.round(((color >>  8) & 0xFF) * a);
        int cb = Math.round(( color        & 0xFF) * a);
        // Pre-fract the scroll to [0,1): the fsh fract-folds it into the cell, so dropping the integer part is
        // exact, and it keeps x16000 positive and inside the signed short the vertex payload uses.
        float[] sc = scrollAmount(layer, colorIdx);
        int sx16 = Math.round((sc[0] - (float) Math.floor(sc[0])) * 16000.0f);
        int sy16 = Math.round((sc[1] - (float) Math.floor(sc[1])) * 16000.0f);
        // patternScale in 1/4096ths, clamped to the signed-short range the setUv2 payload slot holds
        // (32767/4096 ≈ scale 8, well past the editor's ceiling).
        int ps4096 = Math.max(0, Math.min(32767, Math.round(layer.patternScale() * 4096.0f)));
        GlintProfiler.count(Stat.GUI_ATLAS);
        GlintProfiler.count(Stat.FANOUT_LAYERS);
        VertexConsumer atlas = GUI_ATLAS_CONSUMER.get().set(guiGlintBuffer(rt), cr, cg, cb, sx16, sy16, ps4096, cell);
        markGlintBuffer(atlas);
        return atlas;
    }

    // Set by RenderBuffersMixin; null until RenderBuffers is built.
    public static SequencedMap<RenderType, ByteBufferBuilder> fixedBufferRegistry;
    public static final ThreadLocal<ItemStack> CURRENT_ITEM_STACK = new ThreadLocal<>();
    /** The display context of the item currently being rendered (set at ItemRenderer.render HEAD). Lets
     *  {@code applyGlint} tell a HUD/GUI icon apart from a world/held item so the HUD glint can be routed
     *  to the batched {@link #guiGlintBuffer} source instead of drawing inline per item. */
    public static final ThreadLocal<ItemDisplayContext> CURRENT_CTX = new ThreadLocal<>();
    // True while a special / 3D BEWLR item (shield, trident) is rendering. Those call getFoilBuffer with
    // noEntity=true (so applyGlint sees isItem=true = the flat-item atlas scale), but they're 3D models whose
    // UV spans a large region, so the atlas scale reads far too dense, and mismatches the shader-pack special
    // overlay. Set at render HEAD from the model's isCustomRenderer() so chromatic can pick the special scale.
    public static final ThreadLocal<Boolean> CURRENT_IS_SPECIAL = ThreadLocal.withInitial(() -> Boolean.FALSE);
    public static final ThreadLocal<float[]> COLOR_BUF = ThreadLocal.withInitial(() -> new float[4]);

    public static void premultiply(float[] buf, int argb) {
        float a = ((argb >> 24) & 0xFF) / 255.0f;
        buf[0] = ((argb >> 16) & 0xFF) / 255.0f * a;
        buf[1] = ((argb >>  8) & 0xFF) / 255.0f * a;
        buf[2] = ( argb        & 0xFF) / 255.0f * a;
        buf[3] = 1.0f;
    }

    // color is the shared COLOR_BUF scratch: hand it straight to a factory, never keep the reference.
    @FunctionalInterface
    public interface LayerRenderType {
        @Nullable RenderType get(int layerIdx, float[] color, int colorIdx);
    }

    /** Appends one TEXTURED (non-chromatic) layer's draw buffers to {@code out}: one buffer per colour when
     *  the layer shows all of them at once, else one for the current animated colour. Every worn/held render
     *  path fans a layer the same way and differs only in which factory it calls. {@link #fanGlintBuffers} is this for
     *  every layer of a glint, chromatic ones included. */
    public static void fanLayerBuffers(List<VertexConsumer> out, MultiBufferSource source, Data glint,
                                       int layerIdx, LayerRenderType factory) {
        fanLayerBuffers(out, null, source, glint, layerIdx, factory);
    }

    // types collects each RenderType drawn, for a caller that flushes them itself.
    public static void fanLayerBuffers(List<VertexConsumer> out, @Nullable List<RenderType> types,
                                       MultiBufferSource source, Data glint, int layerIdx, LayerRenderType factory) {
        Layer layer = glint.layers()[layerIdx];
        float[] buf = COLOR_BUF.get();
        if (layer.simultaneous()) {
            int[] colors = layer.colors().length == 0 ? WHITE_COLOR : layer.colors();
            for (int i = 0; i < colors.length; i++) {
                premultiply(buf, colors[i]);
                addLayerBuffer(out, types, source, factory.get(layerIdx, buf, i));
            }
        } else {
            premultiply(buf, computeAnimatedColor(glint, layerIdx));
            addLayerBuffer(out, types, source, factory.get(layerIdx, buf, 0));
        }
    }

    private static void addLayerBuffer(List<VertexConsumer> out, @Nullable List<RenderType> types,
                                       MultiBufferSource source, @Nullable RenderType rt) {
        if (rt == null) return;
        if (types != null) types.add(rt);
        out.add(glintBuffer(source, rt));
    }

    // A chromatic layer's RenderType where it draws in phase.
    @FunctionalInterface
    public interface ChromaticRenderType {
        @Nullable RenderType get(Data glint, int layerIdx);
    }

    /** Appends every layer's draw buffers to {@code out}: a textured layer's through {@link #fanLayerBuffers}, a
     *  chromatic layer's from {@code chromatic}. Where a shader pack's programs draw, the chromatic one is the pack's
     *  too, so those layers are left out and the caller captures them for the overlay drawn after the pack. */
    public static void fanGlintBuffers(List<VertexConsumer> out, MultiBufferSource source, Data glint,
                                       ChromaticRenderType chromatic, LayerRenderType textured) {
        Layer[] layers = glint.layers();
        for (int layerIdx = 0; layerIdx < layers.length; layerIdx++) {
            if (!CustomGlint.isChromatic(layers[layerIdx])) {
                fanLayerBuffers(out, source, glint, layerIdx, textured);
            } else if (!irisOverridesShaders()) {
                RenderType rt = chromatic.get(glint, layerIdx);
                if (rt != null) out.add(glintBuffer(source, rt));
            }
        }
    }

    // Deferred GUI glint batching
    // A many-icon screen (the creative tab, the Glint Table palettes) draws each icon through
    // GuiGraphics.renderItem, which calls GuiGraphics.flush() after EVERY icon, so inline glint pays one flush
    // per item and same-design icons never batch. Route those icons' glint into this private source instead:
    // vanilla's per-item flush never touches it, so every same-config glint accumulates into ONE RenderType
    // buffer and drains in a single endBatch ({@link #drainGuiGlint}) right after the screen's icon pass
    // (AbstractContainerScreenMixin for the creative menu; guiGlintBatchArmed for the Glint Table), while the
    // GUI ortho + the icons' depth are still committed. forGlint's color rides a per-(design,colors,…) holder,
    // so same-key icons always resolve the same colour in a frame; deferring the draw is colour-safe. The HUD
    // hotbar and every other screen keep the inline path. See ItemRendererMixin#applyGlint for why the hotbar
    // must NOT defer: a late drain at Gui.render RETURN tested EQUAL against depth a shader-pack reload had
    // disturbed, so the hotbar glint vanished.
    private static final SequencedMap<RenderType, ByteBufferBuilder> GUI_GLINT_FIXED = new LinkedHashMap<>();
    private static MultiBufferSource.BufferSource guiGlintSource;
    private static ByteBufferBuilder guiGlintSpare;

    /** Set by a screen that draws its own item icons (outside the vanilla slot pass) and wants their glint
     *  batched, the Glint Table's design/printed palettes. While armed, {@code applyGlint} routes GUI-context
     *  glint into {@link #guiGlintBuffer} regardless of the open screen; the screen must drain + disarm right
     *  after its icon pass (before it draws anything on top of those icons). */
    public static boolean guiGlintBatchArmed = false;

    /** A glint-layer buffer in the private deferred GUI source (each RenderType gets its own builder so
     *  layers/colours accumulate without flushing one another). The base item RT still goes through the
     *  normal GUI source. */
    public static VertexConsumer guiGlintBuffer(RenderType rt) {
        GlintProfiler.count(Stat.GUI_DEFERRED);
        guiGlintBuilder(rt);
        if (guiGlintSource == null) {
            GlintProfiler.count(Stat.BUILDER_ALLOC);
            guiGlintSpare = new ByteBufferBuilder(256);
            // Built as immediateWithBuffers builds one, not through it: ImmediatelyFast overwrites that factory to
            // hand back its batching source, which made a set, a map node and a BufferBuilder per glint type per
            // batch (about 300 KB a frame for 90 batched 8x8 icons, JFR). Same as GlowOutlineRenderer.MASK_BUFFERS.
            guiGlintSource = new MultiBufferSource.BufferSource(guiGlintSpare, GUI_GLINT_FIXED) {};
        }
        return guiGlintSource.getBuffer(rt);
    }

    private static void guiGlintBuilder(RenderType rt) {
        if (GUI_GLINT_FIXED.containsKey(rt)) return;
        GlintProfiler.count(Stat.BUILDER_ALLOC);
        GUI_GLINT_FIXED.put(rt, new ByteBufferBuilder(rt.bufferSize()));
    }

    /** Draws all deferred GUI glint accumulated this frame in one batch per RenderType. Called right after a
     *  many-icon screen's icon pass (AbstractContainerScreenMixin before the tooltip; the Glint Table after
     *  its armed palette pass), where the GUI ortho projection and the icons' committed depth (forGlint
     *  EQUAL-depth-tests against it) are both still live. No-op until the first deferred glint creates the source. */
    public static void drainGuiGlint() {
        if (guiGlintSource == null) return;
        long started = GlintProfiler.begin();
        guiGlintSource.endBatch();
        GlintProfiler.end(Stat.GUI_DRAIN, started);
    }

    /** Reused scroll matrix for the glint texturing shards. Each shard's setup→draw→clear is atomic
     *  per RenderType flush, so a single per-thread instance (reset via {@code translation(...)}) avoids
     *  allocating a fresh {@link Matrix4f} on every batch flush of every glinted surface. */
    private static final ThreadLocal<Matrix4f> TEX_MATRIX = ThreadLocal.withInitial(Matrix4f::new);

    // RenderSystem.setTextureMatrix copies m into a new Matrix4f on every glint draw (34 KB a frame for a screen of
    // 8x8 icons, JFR). On the render thread the texture matrix is written in place instead, as resetTextureMatrix
    // already does to it.
    private static void setTextureMatrix(Matrix4f m) {
        if (RenderSystem.isOnRenderThread()) RenderSystem.getTextureMatrix().set(m);
        else RenderSystem.setTextureMatrix(m);
    }

    // One glint batch drawn, timed from its texture shard's setup to that shard's clear. RenderType.draw sets up
    // every shard (texture first), uploads and draws, then clears them in the same order, so the two bracket the
    // whole draw. Batches never nest.
    private static long glintDrawStarted;

    private static int glintDrawGpu = -1;

    private static void beginGlintDraw() {
        glintDrawStarted = GlintProfiler.begin();
        glintDrawGpu = GlintGpuTimer.begin();
    }

    private static void endGlintDraw() {
        GlintGpuTimer.end(glintDrawGpu, Stat.GPU_GLINT_DRAW);
        glintDrawGpu = -1;
        GlintProfiler.end(Stat.GLINT_DRAW, glintDrawStarted);
        glintDrawStarted = 0L;
    }

    // Scroll direction to UV drift
    // The glint motif drifts along one of eight compass directions (or freezes when STATIC). The pattern
    // *appears* to move opposite to the UV drift, so these are negated from screen direction; texture-V runs
    // DOWN so North (pattern up) drifts +V. Shared immutable vectors avoid a per-flush float[] allocation.
    private static final float SQ = 0.70710677f; // 1/√2
    private static final float[] SU_E  = {-1f, 0f},  SU_NE = {-SQ, SQ}, SU_N  = {0f, 1f},  SU_NW = {SQ, SQ},
                                 SU_W  = { 1f, 0f},  SU_SW = { SQ,-SQ}, SU_S  = {0f,-1f},  SU_SE = {-SQ,-SQ},
                                 SU_STATIC = {0f, 0f};
    private static final ThreadLocal<float[]> SCROLL_BUF = ThreadLocal.withInitial(() -> new float[2]);

    private static float[] scrollUnit(int dir) {
        return switch (dir) {
            case CustomGlint.SCROLL_E  -> SU_E;
            case CustomGlint.SCROLL_NE -> SU_NE;
            case CustomGlint.SCROLL_N  -> SU_N;
            case CustomGlint.SCROLL_NW -> SU_NW;
            case CustomGlint.SCROLL_W  -> SU_W;
            case CustomGlint.SCROLL_SW -> SU_SW;
            case CustomGlint.SCROLL_S  -> SU_S;
            case CustomGlint.SCROLL_SE -> SU_SE;
            default -> SU_STATIC;
        };
    }

    /** Per-color UV drift for {@code layer} at the current wall-clock time. Animated dirs scroll along
     *  {@link #scrollUnit}; STATIC freezes at {@code scrollOffset} and fans simultaneous colors out by phase
     *  (else each color samples the same frozen UV and stacks exactly atop the others). */
    private static float[] scrollAmount(Layer layer, int colorIdx) {
        float[] out = SCROLL_BUF.get();
        float phase = (float) colorIdx / Math.max(1, layer.colors().length);
        if (layer.scrollDir() == CustomGlint.SCROLL_STATIC) {
            out[0] = layer.scrollOffset() + phase;
            out[1] = 0.0f;
        } else {
            long t = (long) (Util.getMillis() * 8.0 * layer.speed());
            // Two scroll octaves at vanilla's glint periods (slow 110000ms + fast 30000ms) summed for drift.
            float f  = (float) (t % 110000L) / 110000.0F + phase;
            float f1 = (float) (t % 30000L)  /  30000.0F;
            float[] dir = scrollUnit(layer.scrollDir());
            out[0] = (f + f1) * dir[0];
            out[1] = (f + f1) * dir[1];
        }
        return out;
    }

    /** Item-glint directional-drift texture matrix (atlas-calibrated scale). Drift first, then scale about the
     *  texture centre so growing patternScale doesn't slide the motif off (centre-pivot). */
    private static void setItemScrollMatrix(Layer layer, int colorIdx, float scaleU, float scaleV) {
        float[] sc = scrollAmount(layer, colorIdx);
        Matrix4f m = TEX_MATRIX.get().translation(sc[0], sc[1], 0.0F);
        m.translate(0.5f, 0.5f, 0.0f);
        m.scale(scaleU * layer.patternScale(), scaleV * layer.patternScale(), 1.0f);
        m.translate(-0.5f, -0.5f, 0.0f);
        setTextureMatrix(m);
    }

    /** Armor / horse / mount / entity / EK-decoration directional-drift texture matrix (uniform model-UV scale).
     *  Shared so every model-space glint tiles the design at one scale; the off-pack EK decoration cutout calls
     *  it too so it matches worn armor and the on-pack overlay. */
    public static void setModelScrollMatrix(Layer layer, int colorIdx) {
        float[] sc = scrollAmount(layer, colorIdx);
        Matrix4f m = TEX_MATRIX.get().translation(sc[0], sc[1], 0.0F);
        m.translate(0.5f, 0.5f, 0.0f);
        m.scale(layer.patternScale());
        m.translate(-0.5f, -0.5f, 0.0f);
        setTextureMatrix(m);
    }

    // A RenderType and the float[4] color its texture shard reads when it draws (null for the chromatic and
    // one-pass types, which carry their colors themselves). frame is the last frame it was handed out in.
    private static final class GlintRT {
        final RenderType rt;
        final float[] holder;
        int frame;
        @Nullable String palette;
        GlintRT(RenderType rt, @Nullable float[] holder) { this.rt = rt; this.holder = holder; this.frame = glintFrame; }
        RenderType use(@Nullable float[] frameColor) {
            frame = glintFrame;
            if (holder != null && frameColor != null) System.arraycopy(frameColor, 0, holder, 0, 4);
            return rt;
        }
    }

    private static int glintFrame;

    // Inside LevelRenderer.renderLevel (LevelRendererMixin). World glow jobs are drained there and dropped at the next
    // frame start, so a figure drawn outside it (the inventory's player, a mob in the guide or the profiler) has its
    // glow queued for the GUI drain instead (GlowOutlineRenderer.figureInGui). Queued as world jobs they were dropped
    // undrawn: no figure in a screen ever glowed, on 1.20.1 either.
    private static boolean renderingWorld;

    public static boolean isRenderingWorld() { return renderingWorld; }

    public static void setRenderingWorld(boolean value) { renderingWorld = value; }

    public static void beginGlintFrame() {
        glintFrame++;
        shaderPackFrame = -1;
        StartedFixedBuffers.beginFrame();
        GLINT_LAYER_BUFFERS.clear(); // a draw that threw between its glint buffers and its combine
        wornPieceDepth = 0; // a worn piece's render that threw never reached its RETURN
        renderingWorld = false; // likewise a renderLevel that threw
        if ((glintFrame & 31) == 0) {
            trimGlintCaches();
            sweepIdleFixedBuffers();
        }
    }

    // A worn piece another mod draws with its own renderer (Mekanism's special armor, Artifacts), from that
    // renderer's HEAD to its RETURN. Those draw through entity_* RenderTypes, so without this the body glint
    // wrapper took each piece for more of the body and spread the wearer's glint over it too: once per piece
    // per layer, which no vanilla armor piece gets, and 20 MB a frame for twelve MekaSuits.
    private static int wornPieceDepth;

    public static void beginWornPiece() { wornPieceDepth++; }

    public static void endWornPiece() { if (wornPieceDepth > 0) wornPieceDepth--; }

    public static boolean drawingWornPiece() { return wornPieceDepth > 0; }

    public static int glintFrame() { return glintFrame; }

    public static boolean usedRecently(int frame) { return glintFrame - frame <= 1; }

    // A value key rather than a String, since the factories look one up per layer per color every frame: hashing
    // this is one Layer.hashCode, and comparing it is an identity check on the layer readForRender hands back.
    // variant holds the surface and its switches (one constant per factory, plus mode/late bits); extra is any
    // other thing the RenderType binds (an armor or model texture, a brightness), null when none.
    //
    // Looked up through one shared probe (probe), so a hit allocates nothing: a new key per lookup stayed on the heap
    // where the factory is called through fanLayerBuffers' lambda (forHorseArmorGlint under WornGlintTee, JFR). A miss
    // copies the probe before anything else runs, since building a RenderType can call another factory.
    private static final class GlintKey {
        private int variant, layerIdx, colorIdx;
        private Layer layer;
        @Nullable private Object extra;

        GlintKey set(int variant, Layer layer, int layerIdx, int colorIdx, @Nullable Object extra) {
            this.variant = variant;
            this.layer = layer;
            this.layerIdx = layerIdx;
            this.colorIdx = colorIdx;
            this.extra = extra;
            return this;
        }

        GlintKey copy() { return new GlintKey().set(variant, layer, layerIdx, colorIdx, extra); }

        @Override public boolean equals(Object o) {
            return o instanceof GlintKey k && variant == k.variant && layerIdx == k.layerIdx && colorIdx == k.colorIdx
                    && Objects.equals(layer, k.layer) && Objects.equals(extra, k.extra);
        }

        @Override public int hashCode() {
            int h = variant;
            h = 31 * h + Objects.hashCode(layer);
            h = 31 * h + layerIdx;
            h = 31 * h + colorIdx;
            return 31 * h + Objects.hashCode(extra);
        }
    }

    private static final GlintKey PROBE = new GlintKey();

    private static GlintKey probe(int variant, Layer layer, int layerIdx, int colorIdx, @Nullable Object extra) {
        return PROBE.set(variant, layer, layerIdx, colorIdx, extra);
    }

    // variant surfaces, one per factory. The low bits are the factory's own switches.
    private static final int V_ITEM = 0, V_ARMOR = 1 << 4, V_HORSE = 2 << 4, V_ENT_SHADER_CUT = 3 << 4,
            V_MOUNT = 4 << 4, V_ELYTRA = 5 << 4, V_MOUNT_CHROMA = 6 << 4, V_ELYTRA_CHROMA = 7 << 4,
            V_GLINT_OVERLAY = 8 << 4, V_CHROMA_OVERLAY = 9 << 4, V_TRIM = 10 << 4, V_TRIM_CHROMA = 11 << 4,
            V_ITEM_TRIM = 12 << 4, V_WORN_TRANSLUCENT = 13 << 4;
    // B_ENTITY_FORMAT: a model glint built NEW_ENTITY (off a pack, see modelGlintEntityFormat)
    private static final int B_TRIANGLES = 1, B_LATE = 2, B_ISITEM = 4, B_ENTITY_FORMAT = 8;

    private static int modeBit(VertexFormat.Mode mode) { return mode == VertexFormat.Mode.TRIANGLES ? B_TRIANGLES : 0; }

    /** Hard cap on each glint RenderType cache. A creative player cycling colours/designs on the wand
     *  generates a distinct key per config; without a bound these maps (and the native
     *  {@link ByteBufferBuilder} each cached RT pins in {@code fixedBuffers}) grow for the whole session.
     *  256 covers any realistic on-screen variety; the eldest entry is evicted (buffer closed) past it. */
    private static final int RT_CACHE_CAP = 256;

    // Access-ordered LRU. Eviction closes the RenderType's native fixed buffer (evictRt).
    //
    // Never evicts an entry handed out this frame: its vertices are still in that buffer waiting for the batch
    // flush, and closing it drops them (or worse, frees memory a started builder still writes). The eldest entry
    // is the least recently used, so when it was used this frame every entry was, and the cache grows to the
    // frame's working set instead.
    //
    // Last frame's entries are kept too. Guarding this frame alone let a cache past its cap evict, early in a
    // frame, entries the rest of that frame was about to ask for again, so the whole working set was rebuilt every
    // frame (1.20.1, under a pack: 288 tint uploads a frame).
    private static final class GlintCache<K> extends LinkedHashMap<K, GlintRT> {
        GlintCache() { super(64, 0.75f, true); }
        @Override protected boolean removeEldestEntry(Map.Entry<K, GlintRT> eldest) {
            if (size() <= RT_CACHE_CAP || usedRecently(eldest.getValue().frame)) return false;
            release(eldest.getValue());
            return true;
        }

        // removeEldestEntry drops one entry per insert, so a cache a busy screen grew past the cap kept every entry
        // (and its native builder) until enough later inserts came along: 728 item types after a profile run. This
        // brings it back to the cap once those entries have gone unused, oldest first, stopping at the first one in
        // use (access order puts every newer one after it).
        void trim() {
            if (size() <= RT_CACHE_CAP) return;
            Iterator<Map.Entry<K, GlintRT>> it = entrySet().iterator();
            while (size() > RT_CACHE_CAP && it.hasNext()) {
                GlintRT g = it.next().getValue();
                if (usedRecently(g.frame)) return;
                it.remove();
                release(g);
            }
        }

        private static void release(GlintRT g) {
            evictRt(g.rt);
            if (g.holder != null) PhotonCompat.release(g.holder);
            if (g.palette != null) releasePalette(g.palette);
        }
    }

    // Every RenderType cache, for the reload and the trim: one missing from either keeps its native builders.
    private static List<Map<?, GlintRT>> glintCaches() {
        return List.of(BY_GLINT_ITEM, BY_ITEM_TRIM_GLINT, BY_ARMOR_GLINT, BY_HORSE_ARMOR_GLINT, BY_MOUNT_ARMOR_GLINT,
                BY_TRIM_GLINT, BY_CHROMATIC, BY_CHROMATIC_OVERLAY, BY_GLINT_OVERLAY);
    }

    private static void trimGlintCaches() {
        for (Map<?, GlintRT> cache : glintCaches()) ((GlintCache<?>) cache).trim();
    }

    private static final Map<GlintKey, GlintRT> BY_GLINT_ITEM         = new GlintCache<>();
    private static final Map<GlintKey, GlintRT> BY_ITEM_TRIM_GLINT    = new GlintCache<>();
    private static final Map<GlintKey, GlintRT> BY_ARMOR_GLINT        = new GlintCache<>();
    private static final Map<GlintKey, GlintRT> BY_HORSE_ARMOR_GLINT  = new GlintCache<>();
    private static final Map<GlintKey, GlintRT> BY_MOUNT_ARMOR_GLINT  = new GlintCache<>();
    private static final Map<GlintKey, GlintRT> BY_TRIM_GLINT         = new GlintCache<>();

    // One-pass color layers
    // glint_multi.fsh draws every color of a simultaneous layer in one pass and writes what one pass per color
    // would have added, so a five-color layer costs one pass of geometry, vertex upload and blending.
    //
    // Off a shader pack only. Under one, the pack's own glint program draws the layer and knows nothing of ours,
    // so the layer keeps one pass per color. The factories decide it, not the call sites: color 0 of a combined
    // layer returns the one-pass RenderType and every other color returns null, which every caller already
    // skips, so the fan-out loops in core, compat and other mods need no change. Only the factories built on
    // rendertype_glint (items, worn armor, entity bodies, trims) combine; the cutout and elytra model glints keep one
    // pass per color.
    public static final int ALL_COLORS = -1;
    // a color the one-pass RenderType already drew; the factories return null for it
    private static final int SKIP_PASS = -2;

    private static ShaderInstance glintMultiShader;
    private static final ShaderStateShard GLINT_MULTI_SHADER_SHARD = new ShaderStateShard(() -> glintMultiShader);
    // The same program registered for NEW_ENTITY, for the model glints (see modelGlintRT).
    private static ShaderInstance glintMultiEntityShader;
    private static final ShaderStateShard GLINT_MULTI_ENTITY_SHADER_SHARD =
            new ShaderStateShard(() -> glintMultiEntityShader);

    public static boolean combinesColors(Layer layer) {
        int n = layer.colors().length;
        return glintMultiShader != null && layer.simultaneous() && n > 1 && n <= CustomGlint.MAX_COLORS_PER_LAYER
                && !irisOverridesShaders();
    }

    private static int passColorIdx(Layer layer, int colorIdx) {
        if (colorIdx < 0 || !combinesColors(layer)) return colorIdx;
        return colorIdx == 0 ? ALL_COLORS : SKIP_PASS;
    }

    // A static layer fans its colors out along U alone (see scrollAmount).
    private static final float[] SU_STATIC_PHASE = {1f, 0f};

    private static TextureStateShard multiTextureShard(ResourceLocation design, Layer layer, float brightness) {
        int[] colors = layer.colors();
        int n = Math.min(colors.length, CustomGlint.MAX_COLORS_PER_LAYER);
        // Colors 0..3 then 4..7, one per mat4 column (four floats each, column-major), premultiplied as
        // premultiply packs ColorModulator, then scaled by the brightness bindGlintTexture applies.
        float[] colorsA = new float[16], colorsB = new float[16], premul = new float[4];
        for (int i = 0; i < n; i++) {
            premultiply(premul, colors[i]);
            premul[0] *= brightness; premul[1] *= brightness; premul[2] *= brightness;
            System.arraycopy(premul, 0, i < 4 ? colorsA : colorsB, (i % 4) * 4, 4);
        }
        // scrollAmount shifts each color by 1/colors.length of a phase, along the scroll direction, or along U for
        // a static layer. This is that shift between neighboring colors.
        float[] dir = layer.scrollDir() == CustomGlint.SCROLL_STATIC ? SU_STATIC_PHASE : scrollUnit(layer.scrollDir());
        float stepU = dir[0] / colors.length, stepV = dir[1] / colors.length;
        return new TextureStateShard(design, false, false) {
            @Override public void setupRenderState() {
                beginGlintDraw();
                RenderSystem.setShaderTexture(0, getTexture(design));
                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
                // The shader shard is set up after this one, so both registrations get the colors.
                if (MULTI_UNIFORMS != null) MULTI_UNIFORMS.set(colorsA, colorsB, n, stepU, stepV);
                if (MULTI_ENTITY_UNIFORMS != null) MULTI_ENTITY_UNIFORMS.set(colorsA, colorsB, n, stepU, stepV);
            }
            @Override public void clearRenderState() {
                endGlintDraw();
                super.clearRenderState();
                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            }
        };
    }

    // glint_multi's per-layer uniforms, one set per registration.
    private record MultiUniforms(@Nullable Uniform colorsA, @Nullable Uniform colorsB, @Nullable Uniform count,
                                 @Nullable Uniform step) {
        static MultiUniforms of(ShaderInstance shader) {
            return new MultiUniforms(shader.getUniform("GlintColorsA"), shader.getUniform("GlintColorsB"),
                    shader.getUniform("GlintColorCount"), shader.getUniform("GlintPhaseStep"));
        }

        void set(float[] a, float[] b, int n, float stepU, float stepV) {
            if (colorsA != null) colorsA.set(a);
            if (colorsB != null) colorsB.set(b);
            if (count != null) count.set(n);
            if (step != null) step.set(stepU, stepV);
        }
    }

    @Nullable private static MultiUniforms MULTI_UNIFORMS, MULTI_ENTITY_UNIFORMS;

    // The chromatic design has no PNG: a custom core shader (registered via RegisterShadersEvent)
    // synthesises an oil-slick from value-noise. Per-layer payload (seed / morph-speed / colour count)
    // rides spare TextureMat slots [2][0]/[2][1]/[2][3]; up to 8 colours ride a 1px palette strip on
    // Sampler1. One RenderType per (colours, speed, scale, seed, surface): a single draw, no per-colour
    // fan-out. Caches mirror the texture-glint LRU caps + reload eviction.
    private static ShaderInstance chromaticShader;
    private static final ShaderStateShard CHROMATIC_SHADER_SHARD =
            new ShaderStateShard(() -> chromaticShader);
    // A value key for the same reason as GlintKey. tag names the surface and is a String constant, so comparing
    // it on a lookup is an identity check.
    private record ChromaKey(String tag, int layerIdx, Layer layer, float scaleU, float scaleV, VertexFormat.Mode mode,
                             boolean late) {}
    private static final Map<ChromaKey, GlintRT> BY_CHROMATIC = new GlintCache<>();

    /** Chromatic slick plus the armor-shape alpha-test on Sampler2; the horse-armor counterpart of
     *  {@link #glintCutoutShader}. See {@link #forMountChromaticGlint}. */
    private static ShaderInstance chromaticCutoutShader;
    private static final ShaderStateShard CHROMATIC_CUTOUT_SHADER_SHARD =
            new ShaderStateShard(() -> chromaticCutoutShader);

    /** Chromatic slick declared for NEW_ENTITY, no camera-ward bias and no mask, so it can test EQUAL against a
     *  cutout base's own depth; the chromatic counterpart of {@link #glintModelShader}. See
     *  {@link #forElytraChromaticGlint}. */
    private static ShaderInstance chromaticModelShader;
    private static final ShaderStateShard CHROMATIC_MODEL_SHADER_SHARD =
            new ShaderStateShard(() -> chromaticModelShader);

    /** Vanilla rendertype_glint plus an alpha-test against a second sampler; see {@link #forMountArmorGlint}. */
    private static ShaderInstance glintCutoutShader;
    private static final ShaderStateShard GLINT_CUTOUT_SHADER_SHARD =
            new ShaderStateShard(() -> glintCutoutShader);

    /** Vanilla rendertype_glint declared for NEW_ENTITY, no camera-ward bias and no mask, so it can test EQUAL
     *  against a cutout base's own depth; see {@link #forElytraGlint}. */
    private static ShaderInstance glintModelShader;
    private static final ShaderStateShard GLINT_MODEL_SHADER_SHARD =
            new ShaderStateShard(() -> glintModelShader);

    /** Like {@link #glintCutoutShader} but cuts against the UNION of two mask textures (Sampler1 + Sampler2):
     *  the Epic Knights decoration counterpart, since dyeable EK decorations split their shape across a base +
     *  overlay file. The RT factory lives in the compat module and builds its shard off {@link #glintCutoutDecoShader()};
     *  see {@code EpicKnightsGlintRT#forDecorationGlintCutout}. */
    private static ShaderInstance glintCutoutDecoShader;
    public static ShaderInstance glintCutoutDecoShader() { return glintCutoutDecoShader; }

    // Post-Iris chromatic overlay (shader-pack path only): the in-phase chromatic program is replaced/hijacked
    // by an active pack, so under a pack the chromatic surfaces are re-rendered AFTER the pack finishes, through
    // this NEW_ENTITY overlay shader, onto an isolated target that is then composited back (chromaticComposite).
    // See GlowOutlineRenderer.queueChromaticModel / accumulateChromaticWorld / compositeChromaticWorld.
    private static ShaderInstance chromaticOverlayShader;
    private static ShaderInstance chromaticCompositeShader;
    private static final ShaderStateShard CHROMATIC_OVERLAY_SHADER_SHARD =
            new ShaderStateShard(() -> chromaticOverlayShader);
    private static final Map<GlintKey, GlintRT> BY_CHROMATIC_OVERLAY = new GlintCache<>();

    // Post-Iris TEXTURED-glint overlay (shader-pack path): the non-chromatic counterpart of the chromatic
    // overlay. A pack hijacks the in-phase glint_cutout program, so horse-armor textured glint re-renders
    // through this NEW_ENTITY overlay after the pack finishes and composites back (see forGlintEntityOverlay).
    private static ShaderInstance glintOverlayShader;
    private static final ShaderStateShard GLINT_OVERLAY_SHADER_SHARD =
            new ShaderStateShard(() -> glintOverlayShader);
    private static final Map<GlintKey, GlintRT> BY_GLINT_OVERLAY = new GlintCache<>();

    public static ShaderInstance chromaticCompositeShader() { return chromaticCompositeShader; }

    // Iris draws the first-person hand under a projection scaled by this in z (HandRenderer.DEPTH, javap of 1.8.14),
    // so the hand lands in the main depth texture squashed toward the middle of the range.
    public static final float IRIS_HAND_DEPTH_SCALE = 0.125f;

    /** How the overlay programs read the depth texture they occlude against: 1 for the world's own depth,
     *  {@link #IRIS_HAND_DEPTH_SCALE} for the first-person hand a pack drew. */
    public static void setOverlayDepthScale(float scale) {
        if (chromaticOverlayShader != null) chromaticOverlayShader.safeGetUniform("DepthScale").set(scale);
        if (glintOverlayShader != null) glintOverlayShader.safeGetUniform("DepthScale").set(scale);
    }

    /** 1px-tall palette strips (one RGBA texel per colour) bound to Sampler1, keyed by colour set. Counted by the
     *  cached RenderTypes that bind one: a strip is released when the last of them is evicted, so it stays bounded
     *  by the RenderType caches and is never released under a RenderType still drawing with it (an LRU of its own
     *  used to free strips past 256 sets while a cached chromatic RenderType still bound them). */
    private static final Map<String, ResourceLocation> PALETTE_CACHE = new HashMap<>();
    private static final Map<String, Integer> PALETTE_REFS = new HashMap<>();

    private static void releasePalette(String key) {
        Integer refs = PALETTE_REFS.get(key);
        if (refs == null) return;
        if (refs > 1) { PALETTE_REFS.put(key, refs - 1); return; }
        PALETTE_REFS.remove(key);
        ResourceLocation loc = PALETTE_CACHE.remove(key);
        if (loc != null) {
            try { Minecraft.getInstance().getTextureManager().release(loc); } catch (Throwable ignored) {}
        }
    }
    private static ResourceLocation whiteTex; // 1×1 opaque-white dummy for Sampler0 (the shader never reads it)

    /** Mod-bus listener (hooked from {@link CustomGlintClientInit}): registers every core shader the glint
     *  pipeline owns. The procedural chromatic one is POSITION_TEX so it slots into the same fixed-buffer
     *  paths as the texture glints; each of the others declares the format its own draw path needs, noted
     *  at its registration below. A failure here leaves the matching shader field null and the {@code forX}
     *  factory returns null, so that path silently skips instead of crashing. */
    public static void registerShaders(RegisterShadersEvent event) {
        try {
            event.registerShader(
                    new ShaderInstance(event.getResourceProvider(),
                            CustomGlint.res("chromatic"),
                            DefaultVertexFormat.POSITION_TEX),
                    shader -> chromaticShader = shader);
            // Post-Iris overlay (NEW_ENTITY: replays captured armor/entity vertices) + its fullscreen composite.
            event.registerShader(
                    new ShaderInstance(event.getResourceProvider(),
                            CustomGlint.res("chromatic_overlay"),
                            DefaultVertexFormat.NEW_ENTITY),
                    shader -> chromaticOverlayShader = shader);
            event.registerShader(
                    new ShaderInstance(event.getResourceProvider(),
                            CustomGlint.res("chromatic_composite"),
                            DefaultVertexFormat.POSITION_TEX),
                    shader -> chromaticCompositeShader = shader);
            // Post-Iris textured-glint overlay (NEW_ENTITY: replays captured horse-armor vertices), reuses the
            // chromatic composite to blend over the pack image. See forGlintEntityOverlay.
            event.registerShader(
                    new ShaderInstance(event.getResourceProvider(),
                            CustomGlint.res("glint_overlay"),
                            DefaultVertexFormat.NEW_ENTITY),
                    shader -> glintOverlayShader = shader);
            // Cutout glint for armor whose model is not its shape (horse armor); see forMountArmorGlint.
            // NEW_ENTITY, NOT POSITION_TEX: the glint must share the base armor's vertex pipeline so Sodium
            // builds both coplanar meshes through the same EntityRenderer.renderCuboid path (see the shader
            // header + forMountArmorGlint for the Sodium z-fight rationale).
            event.registerShader(
                    new ShaderInstance(event.getResourceProvider(),
                            CustomGlint.res("glint_cutout"),
                            DefaultVertexFormat.NEW_ENTITY),
                    shader -> glintCutoutShader = shader);
            // Model glint (elytra): design only, NEW_ENTITY, no camera-ward bias, so it tests EQUAL against the
            // base's cutout depth and self-occludes overlapping wings instead of doubling. See forElytraGlint.
            event.registerShader(
                    new ShaderInstance(event.getResourceProvider(),
                            CustomGlint.res("glint_model"),
                            DefaultVertexFormat.NEW_ENTITY),
                    shader -> glintModelShader = shader);
            // Decoration cutout (Epic Knights): design + UNION alpha-test against a base + overlay decoration
            // texture. Reuses glint_cutout's vertex program (same NEW_ENTITY format + camera-ward bias for
            // Sodium's renderCuboid path); only the fragment stage differs (two masks). See
            // EpicKnightsGlintRT#forDecorationGlintCutout.
            event.registerShader(
                    new ShaderInstance(event.getResourceProvider(),
                            CustomGlint.res("glint_cutout_deco"),
                            DefaultVertexFormat.NEW_ENTITY),
                    shader -> glintCutoutDecoShader = shader);
            // Chromatic slick + armor-shape cutout for horse armor (procedural design, no PNG). NEW_ENTITY so it
            // rides Sodium's renderCuboid alongside the armor; see forMountChromaticGlint.
            event.registerShader(
                    new ShaderInstance(event.getResourceProvider(),
                            CustomGlint.res("chromatic_cutout"),
                            DefaultVertexFormat.NEW_ENTITY),
                    shader -> chromaticCutoutShader = shader);
            // Model chromatic (elytra): procedural slick, NEW_ENTITY, no camera-ward bias, so it tests EQUAL
            // against the base's cutout depth and self-occludes overlapping wings. See forElytraChromaticGlint.
            event.registerShader(
                    new ShaderInstance(event.getResourceProvider(),
                            CustomGlint.res("chromatic_model"),
                            DefaultVertexFormat.NEW_ENTITY),
                    shader -> chromaticModelShader = shader);
            // Atlased GUI item glint: one shared design atlas so every inventory glint icon batches into a
            // single draw. NEW_ENTITY so the item's own quads emit through putBulkData; colour/scroll/scale/
            // cell ride the vertex payload (a batched draw has no per-item uniform). See guiAtlasGlintRenderType.
            event.registerShader(
                    new ShaderInstance(event.getResourceProvider(),
                            CustomGlint.res("gui_item_glint"),
                            DefaultVertexFormat.NEW_ENTITY),
                    shader -> guiItemGlintShader = shader);
        } catch (Exception e) {
            LOGGER.error("[{}/CustomGlint] failed to register glint core shaders", MOD_ID, e);
        }
        // Its own try, and cleared first so a program that fails to load on a reload doesn't leave the closed one
        // in use. Without it, simultaneous layers draw one pass per color.
        glintMultiShader = null;
        MULTI_UNIFORMS = null;
        try {
            event.registerShader(
                    new ShaderInstance(event.getResourceProvider(), CustomGlint.res("glint_multi"),
                            DefaultVertexFormat.POSITION_TEX),
                    shader -> {
                        MULTI_UNIFORMS = MultiUniforms.of(shader);
                        glintMultiShader = shader;
                    });
        } catch (Exception e) {
            LOGGER.error("[{}/CustomGlint] failed to register one-pass glint shader", MOD_ID, e);
        }
        // Same programs, NEW_ENTITY, for the one-pass model glints. Without it they keep the POSITION_TEX one.
        glintMultiEntityShader = null;
        MULTI_ENTITY_UNIFORMS = null;
        try {
            event.registerShader(
                    new ShaderInstance(event.getResourceProvider(), CustomGlint.res("glint_multi_entity"),
                            DefaultVertexFormat.NEW_ENTITY),
                    shader -> {
                        MULTI_ENTITY_UNIFORMS = MultiUniforms.of(shader);
                        glintMultiEntityShader = shader;
                    });
        } catch (Exception e) {
            LOGGER.error("[{}/CustomGlint] failed to register the NEW_ENTITY one-pass glint shader", MOD_ID, e);
        }
    }

    private static ResourceLocation getWhiteTexture() {
        if (whiteTex != null) return whiteTex;
        NativeImage img = new NativeImage(1, 1, false);
        img.setPixelRGBA(0, 0, 0xFFFFFFFF);
        DynamicTexture dt = new DynamicTexture(img);
        ResourceLocation loc = CustomGlint.res("chromatic_white");
        Minecraft.getInstance().getTextureManager().register(loc, dt);
        whiteTex = loc;
        return loc;
    }

    private static String colorsKey(int[] colors) {
        StringBuilder sb = new StringBuilder(colors.length * 7);
        for (int c : colors) sb.append(Integer.toHexString(c)).append('_');
        return sb.isEmpty() ? "rainbow" : sb.toString();
    }

    /** Palette strip for Sampler1: width = max(1, colours), one opaque RGBA texel per colour (RGB only;
     *  the shader applies its own brightness). With no colours a 1px white keeps Sampler1 bound; the shader
     *  reads colour-count 0 and falls back to a full-spectrum rainbow, so the strip's contents go unused. */
    // Called once per RenderType built; that RenderType's cache entry hands the reference back (releasePalette).
    private static ResourceLocation getPaletteTexture(int[] colors) {
        String key = colorsKey(colors);
        PALETTE_REFS.merge(key, 1, Integer::sum);
        ResourceLocation existing = PALETTE_CACHE.get(key);
        if (existing != null) return existing;
        int w = Math.max(1, colors.length);
        NativeImage img = new NativeImage(w, 1, false);
        for (int i = 0; i < w; i++) {
            int c = i < colors.length ? colors[i] : 0xFFFFFFFF;
            // NativeImage is ABGR little-endian; force opaque and keep RGB.
            int rgb = c & 0xFFFFFF;
            int abgr = 0xFF000000 | ((rgb & 0xFF) << 16) | (rgb & 0xFF00) | ((rgb >> 16) & 0xFF);
            img.setPixelRGBA(i, 0, abgr);
        }
        DynamicTexture dt = new DynamicTexture(img);
        ResourceLocation loc = CustomGlint.res("chromatic_palette/" + key);
        Minecraft.getInstance().getTextureManager().register(loc, dt);
        PALETTE_CACHE.put(key, loc);
        return loc;
    }

    private static float packSeed(int seed) {
        return (seed & 0xFFFF) / 256.0f; // 0..256 range; vsh forwards it, fsh derives a 2D offset from it
    }

    /** Render colour for an undyed (empty-palette) non-chromatic layer: white, so a blank trim's design
     *  stays visible without any dye being stored. Shared by the item/armor/elytra/entity glint loops. */
    public static final int[] WHITE_COLOR = { 0xFFFFFFFF };

    /** A colourless chromatic trim (the creative-tab template) renders this neutral white→grey→dark slick
     *  instead of the full-spectrum rainbow fallback, the recognisable "greyscale" look from 26.1.2. */
    private static final int[] CHROMATIC_EMPTY_PALETTE = { 0xFFFFFFFF, 0xFF8A8A8A, 0xFF3A3A3A };

    public static int[] chromaticColors(int[] colors) {
        return colors.length == 0 ? CHROMATIC_EMPTY_PALETTE : colors;
    }

    /** Chromatic texture matrix: the 2D part scales the noise UV exactly like the texture glint (no scroll;
     *  the slick flows in-shader via GameTime); the spare column-2 slots carry the per-layer payload the
     *  immutable RenderType can't pass as a uniform. UV0.z is 0 so column 2 never affects {@code noiseCoord}. */
    private static void setChromaticMatrix(Layer layer, float scaleU, float scaleV, int colorCount) {
        Matrix4f m = TEX_MATRIX.get().translation(0.0f, 0.0f, 0.0f);
        m.translate(0.5f, 0.5f, 0.0f);
        m.scale(scaleU * layer.patternScale(), scaleV * layer.patternScale(), 1.0f);
        m.translate(-0.5f, -0.5f, 0.0f);
        m.m20((float) layer.speed());      // TextureMat[2][0] = morph speed
        m.m21((float) colorCount);         // TextureMat[2][1] = colour count (0 → rainbow)
        m.m23(packSeed(layer.seed()));     // TextureMat[2][3] = per-trim seed
        setTextureMatrix(m);
    }

    /** Builds (or returns cached) a chromatic RenderType for one layer. {@code layering} matches the surface
     *  the glint draws on (NO_LAYERING for items / horse / entity, VIEW_OFFSET_Z_LAYERING for worn armor),
     *  exactly mirroring the texture-glint depth setup so the EQUAL_DEPTH_TEST pass lines up. */
    // tag names the surface and must be a String constant, since the cache compares it on every lookup.
    private static RenderType chromaticRT(Layer layer, String tag, int layerIdx, float scaleU, float scaleV,
                                          LayeringStateShard layering) {
        return chromaticRT(layer, tag, layerIdx, scaleU, scaleV, layering, VertexFormat.Mode.QUADS);
    }

    // {@code mode} lets a caller request a TRIANGLES-mode RT for renderers that draw a triangle list (Epic
    // Fight's skinned meshes) instead of vanilla QUADS. A QUADS RT fed a triangle stream shatters into facets.
    private static RenderType chromaticRT(Layer layer, String tag, int layerIdx, float scaleU, float scaleV,
                                          LayeringStateShard layering, VertexFormat.Mode mode) {
        return chromaticRT(layer, tag, layerIdx, scaleU, scaleV, layering, mode, false);
    }

    // {@code lateForShaders} routes a translucent-surface chromatic glint (slime outer shell) into the
    // OPAQUE_DECAL shader bucket with LEQUAL depth; see forHorseArmorGlint for the full slime rationale.
    private static RenderType chromaticRT(Layer layer, String tag, int layerIdx, float scaleU, float scaleV,
                                          LayeringStateShard layering, VertexFormat.Mode mode,
                                          boolean lateForShaders) {
        ChromaKey ck = new ChromaKey(tag, layerIdx, layer, scaleU, scaleV, mode, lateForShaders);
        GlintRT hit = BY_CHROMATIC.get(ck);
        if (hit != null) {
            registerLiveFixedBuffer(hit.rt);
            return hit.use(null);
        }
        int[] colors = chromaticColors(layer.colors());
        final int colorCount = Math.min(colors.length, 8);   // 8 = the palette texels the chromatic fsh reads
        final ResourceLocation white = getWhiteTexture();
        final ResourceLocation palette = getPaletteTexture(colors);
        GlintProfiler.count(Stat.RT_BUILD);
        // Built once, when the RenderType is: it names the RenderType and its texturing shard.
        String k = tag + "|L" + layerIdx + "|" + colorsKey(colors) + "|" + layer.speed() + "|" + layer.patternScale()
                + "|" + layer.seed() + "|" + scaleU + "|" + scaleV + "|" + mode + (lateForShaders ? "|late" : "");
        // A model surface draws NEW_ENTITY through chromatic_model (chromatic declared for NEW_ENTITY), for Sodium's
        // cuboid writer: see modelGlintEntityFormat. In-phase chromatic only draws off a pack, so no pack check.
        boolean entityFormat = chromaticModelShader != null && MODEL_CHROMATIC_TAGS.contains(tag);
        RenderType rt = RenderType.create(
                MOD_ID + ":custom_chromatic|" + k.hashCode(),
                entityFormat ? DefaultVertexFormat.NEW_ENTITY : DefaultVertexFormat.POSITION_TEX,
                mode,
                256,
                false,
                false,
                RenderType.CompositeState.builder()
                        .setShaderState(entityFormat ? CHROMATIC_MODEL_SHADER_SHARD : CHROMATIC_SHADER_SHARD)
                        .setTextureState(paletteShard(white, palette, null, 1.0f))
                        // Shell glint never writes depth; back-face CULL self-occludes the convex shell
                        // instead (see forHorseArmorGlint for the full rationale).
                        .setWriteMaskState(COLOR_WRITE)
                        .setCullState(lateForShaders ? CULL : NO_CULL)
                        .setDepthTestState(lateForShaders ? LEQUAL_DEPTH_TEST : EQUAL_DEPTH_TEST)
                        // NO_LAYERING on the shell: the old VIEW_OFFSET_Z_LAYERING punch is pack-dependent,
                        // so some packs let the shell overdraw its glint. Opaque chromatic keeps its layering.
                        .setLayeringState(lateForShaders ? NO_LAYERING : layering)
                        .setTransparencyState(GLINT_TRANSPARENCY)
                        .setTexturingState(new TexturingStateShard(MOD_ID + ":custom_chromatic_texturing|" + k.hashCode(),
                                () -> setChromaticMatrix(layer, scaleU, scaleV, colorCount), RenderSystem::resetTextureMatrix))
                        .createCompositeState(false));
        putCapturedFixedBuffer(rt);
        GlintRT entry = new GlintRT(rt, null);
        entry.palette = colorsKey(colors);
        BY_CHROMATIC.put(ck, entry);
        registerLiveFixedBuffer(rt);
        if (lateForShaders) tagAsOpaqueDecalForShaders(rt);
        return rt;
    }

    /** Noise UV scale for armor / elytra / horse-armor / entity-body chromatic. Lower = bigger slick cells.
     *  The 26.1.2 value (8.0) made the pattern far too dense on models (a body part spans a large UV region,
     *  unlike a tiny atlas-sprite item), tiny/repeating even at 0.1x patternScale; dropped so the default
     *  patternScale reads as a large oil-slick and the slider tunes up from there. Items keep their own
     *  atlas-calibrated scale (atlasW/16), so they're unaffected. */
    private static final float CHROMATIC_MODEL_UV_SCALE = 0.5f;

    // chromaticRT tags drawn over model parts (worn armor, entity bodies, trims, the trident and shield models, any
    // other model item: "item|false" is vanilla's isItem false), not an item's baked quads
    private static final Set<String> MODEL_CHROMATIC_TAGS =
            Set.of("armor", "entity", "trim", "special", "shield", "item|false");

    /** Flat item / 3D held-item chromatic glint (EQUAL depth, no polygon offset). isItem mirrors
     *  {@link #forGlint}'s atlas-calibrated scale so the slick density matches the texture glints. */
    public static RenderType forChromaticGlint(Data glint, int layerIdx, boolean isItem) {
        if (chromaticShader == null) return null;
        // Flat item: uvScale = atlasW/16 (per-axis atlasH/16) cancels the block-atlas sprite compression so a
        // 16px sprite spans patternScale UV units → DENSITY(7)·patternScale cells per icon, GUI + world alike
        // (26.1.2's value). 3D items keep uvScale 1.0. (Special BEWLR items, shield/trident, take the denser
        // special-item scale via forChromaticSpecialGlint instead, so applyGlint routes them there.)
        float scaleU = 1.0f, scaleV = 1.0f;
        if (isItem) {
            ensureAtlasDims();
            scaleU = cachedAtlasW / 16.0f;
            scaleV = cachedAtlasH / 16.0f;
        }
        return chromaticRT(glint.layers()[layerIdx], isItem ? "item|true" : "item|false", layerIdx, scaleU, scaleV, NO_LAYERING);
    }

    /** Noise scale for special 3D BEWLR items (trident/shield). These are much smaller than an armor surface,
     *  so the big-surface model scale ({@link #CHROMATIC_MODEL_UV_SCALE}) reads far too coarse on them; a
     *  higher scale gives a denser slick, and the patternScale slider tunes up from here. */
    private static final float CHROMATIC_SPECIAL_ITEM_UV_SCALE = 3.0f;

    /** In-phase chromatic glint for a special 3D BEWLR item (shield/trident): the special-item noise scale
     *  ({@link #CHROMATIC_SPECIAL_ITEM_UV_SCALE}), so it matches the shader-pack overlay
     *  ({@link #forChromaticSpecialGlintOverlay}): same slick on and off a pack. NO_LAYERING like the 3D item. */
    public static RenderType forChromaticSpecialGlint(Data glint, int layerIdx) {
        return forChromaticSpecialGlint(glint, layerIdx, true);
    }

    // modelParts as forGlint's: false for a special item drawn from baked quads (a backpack), whose slick stays
    // POSITION_TEX (the "special|quads" tag is outside MODEL_CHROMATIC_TAGS).
    public static RenderType forChromaticSpecialGlint(Data glint, int layerIdx, boolean modelParts) {
        if (chromaticShader == null) return null;
        return chromaticRT(glint.layers()[layerIdx], modelParts ? "special" : "special|quads", layerIdx,
                CHROMATIC_SPECIAL_ITEM_UV_SCALE, CHROMATIC_SPECIAL_ITEM_UV_SCALE, NO_LAYERING);
    }

    /** In-phase chromatic glint for a shield. The shield's foil buffer is sprite-atlas-wrapped (BEWLR), which
     *  compresses its UVs, so at the shared special-item scale the slick reads massively zoomed-in. Dividing by
     *  the sprite extent ({@link #ensureShieldScale}) tiles the slick across the shield model's real UVs, so it
     *  matches the (unwrapped) trident. */
    public static RenderType forChromaticShieldGlint(Data glint, int layerIdx) {
        if (chromaticShader == null) return null;
        ensureShieldScale();
        return chromaticRT(glint.layers()[layerIdx], "shield", layerIdx,
                CHROMATIC_SPECIAL_ITEM_UV_SCALE * shieldInvU, CHROMATIC_SPECIAL_ITEM_UV_SCALE * shieldInvV, NO_LAYERING);
    }

    /** Worn-armor chromatic glint (EQUAL depth + VIEW_OFFSET_Z_LAYERING, matching armorCutoutNoCull). */
    public static RenderType forChromaticArmorGlint(Data glint, int layerIdx) {
        if (chromaticShader == null) return null;
        return chromaticRT(glint.layers()[layerIdx], "armor", layerIdx, CHROMATIC_MODEL_UV_SCALE, CHROMATIC_MODEL_UV_SCALE,
                VIEW_OFFSET_Z_LAYERING);
    }

    /** TRIANGLES-mode worn-armor chromatic glint, for renderers that draw armor through a triangle-list
     *  RenderType (Epic Fight runs {@code armorCutoutNoCull} through {@code getTriangulated}). Same
     *  {@code VIEW_OFFSET_Z_LAYERING} as {@link #forChromaticArmorGlint}; only the primitive mode differs. */
    public static RenderType forChromaticArmorGlintTriangles(Data glint, int layerIdx) {
        if (chromaticShader == null) return null;
        return chromaticRT(glint.layers()[layerIdx], "armor", layerIdx, CHROMATIC_MODEL_UV_SCALE, CHROMATIC_MODEL_UV_SCALE,
                VIEW_OFFSET_Z_LAYERING, VertexFormat.Mode.TRIANGLES);
    }

    /**
     * Post-Iris chromatic overlay RenderType for worn armor / entity bodies (shader-pack path). Drawn during
     * the deferred drain into the offscreen chromatic target, NOT in-phase: NEW_ENTITY format (replays captured
     * {@code [x,y,z,u,v]} vertices), Sampler0 = the model texture (cutout alpha-test), Sampler1 = the palette,
     * Sampler2 = scene depth (bound by the drain). Occlusion + cutout are decided in-shader, so no GPU depth
     * test and no polygon offset; {@code NO_CULL} + the in-shader front-surface test keep only visible faces.
     * {@code mode} follows the captured topology (TRIANGLES for Epic Fight skinned armor, QUADS otherwise).
     */
    public static RenderType forChromaticArmorGlintOverlay(Data glint, int layerIdx, ResourceLocation modelTex,
            VertexFormat.Mode mode, float brightness) {
        return chromaticOverlayRT(glint, layerIdx, "armor_ov", CHROMATIC_MODEL_UV_SCALE, CHROMATIC_MODEL_UV_SCALE,
                modelTex, mode, brightness);
    }

    /**
     * Post-Iris chromatic overlay for flat / quad items (held third-person, dropped, item frames). Sampler0 =
     * the block atlas (the item sprite's alpha carves the cutout, like the glow item silhouette), and the noise
     * scale cancels the atlas-sprite compression ({@code atlasW/16}, per-axis) so the slick density matches the
     * in-phase item chromatic. QUADS (baked item quads replayed as {@code [x,y,z,u,v]}).
     */
    public static RenderType forChromaticItemGlintOverlay(Data glint, int layerIdx) {
        ensureAtlasDims();
        return chromaticOverlayRT(glint, layerIdx, "item_ov", cachedAtlasW / 16.0f, cachedAtlasH / 16.0f,
                TextureAtlas.LOCATION_BLOCKS, VertexFormat.Mode.QUADS, 1.0f);
    }

    /** Post-Iris chromatic overlay for a special 3D item (trident/shield), tracing its own {@code tex}. Uses
     *  the denser special-item noise scale so a small item isn't a coarse blob (see the constant). */
    public static RenderType forChromaticSpecialGlintOverlay(Data glint, int layerIdx, ResourceLocation tex) {
        return chromaticOverlayRT(glint, layerIdx, "special_ov", CHROMATIC_SPECIAL_ITEM_UV_SCALE,
                CHROMATIC_SPECIAL_ITEM_UV_SCALE, tex, VertexFormat.Mode.QUADS, 1.0f);
    }

    private static RenderType chromaticOverlayRT(Data glint, int layerIdx, String tag, float scaleU, float scaleV,
            ResourceLocation surfaceTex, VertexFormat.Mode mode, float brightness) {
        if (chromaticOverlayShader == null) return null;
        Layer layer = glint.layers()[layerIdx];
        final ResourceLocation tex = surfaceTex != null ? surfaceTex : getWhiteTexture();
        // The overlay shader multiplies the slick by ColorModulator.a, so a sub-1 brightness dims it. Used to
        // knock the slime shell's slick down (it composites over a translucent surface and reads too hot at 1.0);
        // opaque armor / items pass 1.0.
        GlintKey gk = probe(V_CHROMA_OVERLAY | modeBit(mode), layer, layerIdx, 0, new OverlayExtra(tag, tex, brightness));
        GlintRT hit = BY_CHROMATIC_OVERLAY.get(gk);
        if (hit != null) return hit.use(null);
        gk = gk.copy(); // the probe is shared; a miss keeps its own key from here
        int[] colors = chromaticColors(layer.colors());
        final int colorCount = Math.min(colors.length, 8);   // 8 = the palette texels the chromatic fsh reads
        final ResourceLocation palette = getPaletteTexture(colors);
        GlintProfiler.count(Stat.RT_BUILD);
        String k = tag + "|" + layerIdx + "|" + layerKey(layer) + "|" + tex + "|" + mode + "|" + brightness;
        RenderType built = RenderType.create(
                MOD_ID + ":custom_chromatic_overlay|" + k.hashCode(),
                DefaultVertexFormat.NEW_ENTITY,
                mode,
                1024,
                false,
                false,
                RenderType.CompositeState.builder()
                        .setShaderState(CHROMATIC_OVERLAY_SHADER_SHARD)
                        .setTextureState(paletteShard(tex, palette, null, brightness))
                        // Depth WRITE + LEQUAL against the target's own depth: where two chromatic pieces cover
                        // the same pixel (chestplate skirt over leggings waistband), the NEARER surface wins and
                        // draws once; without this both wrote and the additive composite doubled them into a
                        // bright seam whose winner flipped with the view angle. (Back faces also fail LEQUAL, a
                        // free second guard alongside the in-shader scene occlusion.) The target depth is cleared
                        // each frame in accumulateChromaticWorld. Scene-vs-world occlusion still rides Sampler2.
                        .setWriteMaskState(COLOR_DEPTH_WRITE)
                        .setCullState(NO_CULL)
                        .setDepthTestState(LEQUAL_DEPTH_TEST)
                        .setLayeringState(NO_LAYERING)
                        // Straight write into the cleared isolated target (NOT additive) so it holds exactly the
                        // slick rgb + alpha=1 where drawn; the composite then adds that to the scene. Additive
                        // here left the target alpha near 0, so the SRC_ALPHA composite multiplied it to nothing.
                        .setTransparencyState(NO_TRANSPARENCY)
                        .setTexturingState(new TexturingStateShard(MOD_ID + ":custom_chromatic_overlay_texturing|" + k.hashCode(),
                                () -> setChromaticMatrix(layer, scaleU, scaleV, colorCount),
                                RenderSystem::resetTextureMatrix))
                        .createCompositeState(false));
        GlintRT entry = new GlintRT(built, null);
        entry.palette = colorsKey(colors);
        BY_CHROMATIC_OVERLAY.put(gk, entry);
        return built;
    }

    // What an overlay RenderType binds besides its layer: its surface tag, the texture it traces, its brightness.
    private record OverlayExtra(String tag, ResourceLocation tex, float brightness) {}

    /**
     * Post-Iris TEXTURED-glint overlay for horse armor (shader-pack path): the non-chromatic counterpart of
     * {@link #forChromaticArmorGlintOverlay}. A pack hijacks the in-phase {@code glint_cutout} program (its
     * Sampler1 armor-cutout binding is dropped, so every fragment discards and the glint vanishes), so the horse
     * model is captured and re-drawn through this overlay AFTER the pack composites, onto the shared chromatic
     * target. Sampler0 = the armor texture (cutout alpha), Sampler1 = the scrolled design, Sampler2 = scene depth
     * (bound by the drain). Occlusion + cutout are decided in-shader, so there is no GPU-depth-test dependence
     * and no polygon offset; the animated {@code frameColor} rides a per-key holder like {@link #forMountArmorGlint}.
     */
    public static RenderType forGlintEntityOverlay(Data glint, int layerIdx, float[] frameColor, int colorIdx,
                                                   ResourceLocation armorTex, VertexFormat.Mode mode) {
        if (glintOverlayShader == null) return null;
        Layer layer = glint.layers()[layerIdx];
        ResourceLocation design = layer.design();
        GlintKey gk = probe(V_GLINT_OVERLAY | modeBit(mode), layer, layerIdx, colorIdx, armorTex);
        GlintRT hit = BY_GLINT_OVERLAY.get(gk);
        if (hit != null) return hit.use(frameColor);
        gk = gk.copy(); // the probe is shared; a miss keeps its own key from here
        if (getTexture(design) == null) return null;
        GlintProfiler.count(Stat.RT_BUILD);
        String k = "glint_ov|" + layerIdx + "|" + layerKey(layer) + "|" + colorIdx + "|" + armorTex + "|" + mode;
        float[] holder = new float[4];
        RenderType built = RenderType.create(
                MOD_ID + ":custom_glint_overlay|" + k.hashCode(),
                DefaultVertexFormat.NEW_ENTITY,
                mode,
                1024,
                false,
                false,
                RenderType.CompositeState.builder()
                        .setShaderState(GLINT_OVERLAY_SHADER_SHARD)
                        // Sampler0 the armor (cutout alpha), Sampler1 the scrolled glint pattern.
                        .setTextureState(designShard(design, 1, armorTex, holder))
                        // Additive, no depth write, no GPU depth test: matches the in-phase forMountArmorGlint so
                        // multiple layers/colours SUM into the target instead of overwriting each other (the
                        // chromatic overlay's straight write + depth test left only the last layer, and clobbered
                        // a chromatic slick in a mixed glint). Cutout + occlusion are decided in-shader (Sampler0
                        // alpha + Sampler2 scene depth), so the GPU depth test isn't needed.
                        .setWriteMaskState(COLOR_WRITE)
                        .setCullState(NO_CULL)
                        .setDepthTestState(NO_DEPTH_TEST)
                        .setLayeringState(NO_LAYERING)
                        .setTransparencyState(GLINT_TRANSPARENCY)
                        .setTexturingState(new TexturingStateShard(MOD_ID + ":custom_glint_overlay_texturing|" + k.hashCode(),
                                () -> setModelScrollMatrix(layer, colorIdx), RenderSystem::resetTextureMatrix))
                        .createCompositeState(false));
        GlintRT g = new GlintRT(built, holder);
        BY_GLINT_OVERLAY.put(gk, g);
        return g.use(frameColor);
    }

    /** Horse-armor / entity-body chromatic glint (EQUAL depth + NO_LAYERING, matching entityCutoutNoCull). */
    public static RenderType forChromaticEntityGlint(Data glint, int layerIdx) {
        if (chromaticShader == null) return null;
        return chromaticRT(glint.layers()[layerIdx], "entity", layerIdx, CHROMATIC_MODEL_UV_SCALE, CHROMATIC_MODEL_UV_SCALE,
                NO_LAYERING);
    }

    /** TRIANGLES-mode entity-body chromatic glint, for renderers that draw through a triangle-list
     *  RenderType (Epic Fight patched meshes). A QUADS chromatic RT fed a triangle stream shatters. */
    public static RenderType forChromaticEntityGlintTriangles(Data glint, int layerIdx) {
        if (chromaticShader == null) return null;
        return chromaticRT(glint.layers()[layerIdx], "entity", layerIdx, CHROMATIC_MODEL_UV_SCALE, CHROMATIC_MODEL_UV_SCALE,
                NO_LAYERING, VertexFormat.Mode.TRIANGLES);
    }

    /** Translucent-surface entity chromatic glint (slime outer shell): LEQUAL depth + OPAQUE_DECAL shader
     *  bucket so it survives the deferred translucent geometry under a pack. See {@link #forEntityGlintTranslucent}. */
    public static RenderType forChromaticEntityGlintTranslucent(Data glint, int layerIdx, boolean triangles) {
        if (chromaticShader == null) return null;
        return chromaticRT(glint.layers()[layerIdx], "entity", layerIdx, CHROMATIC_MODEL_UV_SCALE, CHROMATIC_MODEL_UV_SCALE,
                NO_LAYERING, triangles ? VertexFormat.Mode.TRIANGLES : VertexFormat.Mode.QUADS, true);
    }

    /**
     * Removes {@code rt} from both the captured {@link #fixedBufferRegistry} and the live BufferSource's
     * {@code fixedBuffers}, closing each {@link ByteBufferBuilder} so its off-heap memory is freed.
     * Called on LRU eviction and resource reload. The old code discarded the {@code remove()} return
     * value, leaking one native buffer per cached RenderType on every reload. Public so compat modules
     * (e.g. {@code EpicKnightsGlintRT}) can release their own cached RTs the same way.
     */
    public static void evictRt(RenderType rt) {
        if (rt == null) return;
        OWN.remove(rt);
        releaseFixedBuffers(rt);
    }

    // Takes rt's builders out of every source this mod put one into, closing each. The next use puts them back.
    private static void releaseFixedBuffers(RenderType rt) {
        StartedFixedBuffers.fixedChanged();
        for (Map.Entry<Map<RenderType, ByteBufferBuilder>, List<ByteBufferBuilder>> e : ADOPTED.entrySet()) {
            ByteBufferBuilder b = e.getKey().remove(rt);
            if (b != null) {
                e.getValue().remove(b);
                closeFixed(b);
            }
        }
        // The deferred GUI source keeps a builder per type it was handed, which would otherwise outlive the type.
        ByteBufferBuilder gui = GUI_GLINT_FIXED.remove(rt);
        if (gui != null) closeFixed(gui);
        if (fixedBufferRegistry != null) {
            ByteBufferBuilder b = fixedBufferRegistry.remove(rt);
            if (b != null) closeFixed(b);
        }
        try {
            SequencedMap<RenderType, ByteBufferBuilder> live =
                    Minecraft.getInstance().renderBuffers().bufferSource().fixedBuffers;
            if (live != null) {
                ByteBufferBuilder b2 = live.remove(rt);
                if (b2 != null) closeFixed(b2);
            }
        } catch (Throwable ignored) {
            // immutable fixedBuffers (Iris/Sodium); never received our buffer to begin with
        }
    }

    private static void closeFixed(ByteBufferBuilder b) {
        GlintProfiler.count(Stat.FIXED_REMOVE);
        GlintProfiler.count(Stat.BUILDER_FREE);
        b.close();
    }

    /** Inserts {@code rt}'s persistent buffer into the captured vanilla {@code fixedBufferRegistry}, the
     *  mutable map captured at {@code RenderBuffers.<init>}. Should it ever be an immutable one, the put is a
     *  no-op (the shader path doesn't pull from these buffers) rather than a crash. */
    public static void putCapturedFixedBuffer(RenderType rt) {
        if (rt == null) return;
        stamp(rt);
        if (fixedBufferRegistry == null || fixedBufferRegistry.containsKey(rt)) return;
        putFixedBuffer(fixedBufferRegistry, rt);
    }

    /**
     * Registers {@code rt}'s persistent buffer into the live BufferSource's {@code fixedBuffers}
     * when absent. Iris and Sodium swap the vanilla BufferSource for one whose {@code fixedBuffers}
     * is an IMMUTABLE fastutil map: its {@code put} throws {@link UnsupportedOperationException}
     * (the inline {@code live.put(...)} this replaced crashed armor/entity/item/outline glint the
     * instant Iris was installed: {@code Object2ObjectFunction.put} → UOE). Swallow that: under an
     * active shader pack our RTs render through the forward/shader path, which never pulls from this
     * BufferSource's fixed buffers, so the registration isn't needed there anyway. The vanilla
     * {@code fixedBufferRegistry} (captured in RenderBuffersMixin) still holds the RT for the
     * no-shader path.
     *
     * <p>Call it every time the type is handed out, not once at creation: a type no draw has asked for in
     * {@link #IDLE_FRAMES} frames has its builders taken back (sweepIdleFixedBuffers), and the next call puts
     * them back, in the captured registry too.
     */
    public static void registerLiveFixedBuffer(RenderType rt) {
        if (rt == null) return;
        if (stamp(rt) && fixedBufferRegistry != null && !fixedBufferRegistry.containsKey(rt)) {
            putFixedBuffer(fixedBufferRegistry, rt);
        }
        MultiBufferSource.BufferSource bs = Minecraft.getInstance().renderBuffers().bufferSource();
        SequencedMap<RenderType, ByteBufferBuilder> live = bs.fixedBuffers;
        if (live == null || live.containsKey(rt)) return;
        putFixedBuffer(live, rt);
    }

    // A type that must keep its builder (and so its place in the flush order) while idle: the trim covers, which
    // have to flush before every trim glint type, are created first and never swept.
    private static void keepFixedBuffer(RenderType rt) {
        Live l = OWN.get(rt);
        if (l != null) l.permanent = true;
    }

    private static final class Live {
        int frame; // last frame a draw asked for the type
        boolean permanent;
        // the sweep took its builders back; the next use puts them back
        boolean released;
    }

    // Marks rt used this frame. True when it holds no builders yet (new, or released by the sweep).
    private static boolean stamp(RenderType rt) {
        Live l = OWN.get(rt);
        if (l == null) {
            OWN.put(rt, l = new Live());
            l.frame = glintFrame;
            return true;
        }
        l.frame = glintFrame;
        if (!l.released) return false;
        l.released = false;
        return true;
    }

    // Every fixed buffer costs an endBatch(RenderType) on every BufferSource.endBatch(), used or not, and a GUI
    // flushes after each item it draws. Types were only let go when their cache evicted them, so the main source
    // held every glint type of the last few screens (372 after a profile run's chromatic scenes, 745 after the
    // 8x8 one) and each icon flush walked them all. 1.20.1's useFixedBuffer sweep: a type idle IDLE_FRAMES frames
    // gives its builders back and stays cached; checked every 32 frames, from beginGlintFrame.
    private static final int IDLE_FRAMES = 120;

    private static void sweepIdleFixedBuffers() {
        // forEach: IdentityHashMap's entry iterator makes an Entry per element (JFR, no-perf-mods run).
        OWN.forEach((rt, l) -> {
            if (l.permanent || l.released || glintFrame - l.frame <= IDLE_FRAMES) return;
            l.released = true;
            releaseFixedBuffers(rt);
        });
    }

    // Fixed-buffer maps that refused a put (the immutable ones under Iris/Sodium, or a batching source's). Asked
    // once, not every frame. Weak, so a source another mod drops isn't pinned here.
    private static final Set<Map<RenderType, ByteBufferBuilder>> REFUSED =
            Collections.newSetFromMap(new MapMaker().weakKeys().makeMap());

    // A builder for rt in fixed, or null when the map refuses it. One the map refuses is closed: it holds native
    // memory nothing else would free.
    @Nullable
    private static ByteBufferBuilder putFixedBuffer(Map<RenderType, ByteBufferBuilder> fixed, RenderType rt) {
        if (REFUSED.contains(fixed)) return null;
        GlintProfiler.count(Stat.BUILDER_ALLOC);
        ByteBufferBuilder buf = new ByteBufferBuilder(rt.bufferSize());
        try {
            fixed.put(rt, buf);
            StartedFixedBuffers.fixedChanged();
            GlintProfiler.count(Stat.FIXED_PUT);
            return buf;
        } catch (UnsupportedOperationException e) {
            GlintProfiler.count(Stat.BUILDER_FREE);
            buf.close();
            REFUSED.add(fixed);
            return null;
        }
    }

    // Other buffer sources
    // A glint layer is drawn through one VertexMultiConsumer with its item (or body), so every glint type needs a
    // builder of its own in the source it's drawn into. registerLiveFixedBuffer only gives it one in the main
    // source. In any other source with vanilla's getBuffer the type lands on the shared builder, and the next
    // request for a type that source doesn't hold (the next layer, or the item itself) ends that builder while the
    // multi-consumer still writes to it: "Not building!". ImmediatelyFast's batching sources keep a builder per
    // type, but draw every type their fixed buffers don't hold first, with the sort-on-upload ones (the item's own
    // translucent sheet) last, so a glint type outside them drew before its item and its EQUAL depth test matched
    // nothing: no glint on the hotbar. Putting the type into the source's fixed buffers fixes both.
    //
    // The maps this mod put a builder into, with the builders it put there. Weak keys, so a source another mod
    // drops isn't pinned; a builder is native memory nothing else frees, so each map gets a cleaner that closes
    // the ones still in it once the map is gone.
    private static final Map<Map<RenderType, ByteBufferBuilder>, List<ByteBufferBuilder>> ADOPTED =
            new MapMaker().weakKeys().makeMap();
    private static final Cleaner ADOPTED_CLEANER = Cleaner.create();
    // every type this mod made a fixed buffer for and has not evicted
    private static final Map<RenderType, Live> OWN = new IdentityHashMap<>();

    public static void adopt(MultiBufferSource src, RenderType rt) {
        if (!(src instanceof MultiBufferSource.BufferSource source)) return;
        Map<RenderType, ByteBufferBuilder> fixed = source.fixedBuffers;
        // Only this mod's own types. Vanilla's fixed buffers hold the item sheets too, and an item's own sheet moved
        // into that source's fixed buffers is drawn without the GUI lighting it keeps for the others: dim icons.
        // The main source gets its builders from registerLiveFixedBuffer, the private GUI source from guiGlintBuffer.
        if (fixed == null || !OWN.containsKey(rt) || fixed == fixedBufferRegistry || fixed == GUI_GLINT_FIXED
                || fixed.containsKey(rt)) return;
        ByteBufferBuilder buf = putFixedBuffer(fixed, rt);
        if (buf == null) return;
        GlintProfiler.count(Stat.ADOPT);
        List<ByteBufferBuilder> held = ADOPTED.get(fixed);
        if (held == null) {
            List<ByteBufferBuilder> list = new ArrayList<>();
            ADOPTED.put(fixed, list);
            // must not capture fixed, or the map never becomes unreachable
            ADOPTED_CLEANER.register(fixed, () -> { for (ByteBufferBuilder b : list) b.close(); });
            held = list;
        }
        held.add(buf);
    }

    // Sources with vanilla's getBuffer whose fixed buffers refused a glint type (MultiBufferSource.immediate gives a
    // source an immutable map). Their glint layers draw from the private GUI source instead, and wait there until
    // the source flushes its item: drainOverflowFor, from BufferSourceMixin.
    private static final Set<MultiBufferSource.BufferSource> OVERFLOWED =
            Collections.newSetFromMap(new MapMaker().weakKeys().makeMap());

    // Sources whose getBuffer is vanilla's, and so end the shared builder on a switch. One that overrides it (Iris's
    // FullyBufferedMultiBufferSource, ImmediatelyFast's) keeps its own builder per type and orders the draws itself.
    private static final ClassValue<Boolean> SHARED_HANDOFF = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("getBuffer", RenderType.class).getDeclaringClass() == MultiBufferSource.BufferSource.class;
            } catch (NoSuchMethodException e) {
                return false;
            }
        }
    };

    /** The buffer for one glint layer of a draw into {@code src}: a builder of its own in {@code src} when
     *  {@code src} can hold one, else one in the private GUI source that draws right after {@code src} flushes. */
    public static VertexConsumer glintBuffer(MultiBufferSource src, RenderType rt) {
        // Every glint layer of every fan-out comes through here (or guiAtlasGlintBuffer, or ItemRendererMixin's
        // deferred GUI path), so glint.layerBuffers counts them in one place. The item trim cover isn't a layer.
        boolean layer = rt != itemTrimCover && rt != itemTrimDepthCover;
        if (layer) GlintProfiler.count(Stat.FANOUT_LAYERS);
        adopt(src, rt);
        VertexConsumer vc;
        if (src instanceof MultiBufferSource.BufferSource bs && bs.fixedBuffers != null && OWN.containsKey(rt)
                && !bs.fixedBuffers.containsKey(rt) && SHARED_HANDOFF.get(bs.getClass())) {
            GlintProfiler.count(Stat.OVERFLOW);
            OVERFLOWED.add(bs);
            if (!layer) {
                // both covers ahead of every trim glint type there too (see forItemTrimCover)
                guiGlintBuilder(itemTrimCover);
                guiGlintBuilder(itemTrimDepthCover);
            }
            vc = guiGlintBuffer(rt);
        } else {
            vc = src.getBuffer(rt);
        }
        if (layer) markGlintBuffer(vc);
        return vc;
    }

    /** {@code source} has drawn everything it started: draw the glint layers its items sent to the private GUI
     *  source, now that the items' depth is there for them to test against. */
    public static void drainOverflowFor(MultiBufferSource.BufferSource source) {
        if (!OVERFLOWED.isEmpty() && OVERFLOWED.remove(source)) drainGuiGlint();
    }

    /** True for a builder its source already ended. A source of another mod's that keeps one builder for every
     *  type it holds no buffer of its own for ends it when the next type is asked for, and a write to it throws. */
    public static boolean isEnded(VertexConsumer vc) {
        return vc instanceof BufferBuilder b && !b.building;
    }

    // The glint layer buffers handed out since the last combine (glintBuffer, guiAtlasGlintBuffer and
    // ItemRendererMixin's deferred GUI path mark them). combine writes quads to them directly through GlintLink, and
    // clears it; so does prune, for the walks that draw each buffer on its own. Identity, and never allocates per
    // entry. Render thread only.
    private static final Set<VertexConsumer> GLINT_LAYER_BUFFERS = Collections.newSetFromMap(new IdentityHashMap<>());

    public static void markGlintBuffer(VertexConsumer vc) {
        GLINT_LAYER_BUFFERS.add(vc);
    }

    // Drops ended builders and repeats of one builder, in place. Another mod's source, or a Sodium immediate one,
    // can hand the same builder back for several RenderTypes, and VertexMultiConsumer throws "Duplicate delegates"
    // on a repeat. The per-buffer Sodium walks prune too, so a repeat doesn't draw twice.
    public static void prune(List<VertexConsumer> list) {
        pruneKeepingMarks(list);
        GLINT_LAYER_BUFFERS.clear();
    }

    private static void pruneKeepingMarks(List<VertexConsumer> list) {
        int n = 0;
        next:
        for (int i = 0; i < list.size(); i++) {
            VertexConsumer vc = list.get(i);
            if (isEnded(vc)) continue;
            for (int j = 0; j < n; j++) {
                if (list.get(j) != vc) continue;
                // A buffer listed twice is the shared builder of a source with no builder of its own for a glint type,
                // now begun for whatever was asked for last (the draw's own type, for applyGlint). It takes the plain
                // putBulkData, so its vertices stay whole for that type.
                GLINT_LAYER_BUFFERS.remove(vc);
                continue next;
            }
            list.set(n++, vc);
        }
        // From the end, not subList(n, size).clear(): that view is an allocation per combine (33 KB a frame in
        // gui_trims, JFR).
        for (int i = list.size() - 1; i >= n; i--) list.remove(i);
    }

    // The links the last combine built, by position from the chain's end. A link whose ends are the same objects is
    // handed back instead of a new one: a world batch draws every item of a type into the same builders, so the same
    // pair comes up again and again. Sodium works out a Double's fast-path flag once, at construction, from its two
    // ends, so only ends whose answer can't change are reused: builders (format fixed for their life) and links built
    // from them. Our glow recorders answer by their tee state and always get a new link. Render thread only.
    private static GlintLink[] LAST_LINKS = new GlintLink[8];

    private static boolean reusableEnd(VertexConsumer vc) {
        return vc instanceof BufferBuilder;
    }

    // Null when nothing in list is left to write to.
    @Nullable
    public static VertexConsumer combine(List<VertexConsumer> list) {
        return combine(list, false);
    }

    // combine for a draw that only writes baked quads (putBulkData), never a model walk: a lone glint layer comes back
    // wrapped so its quads skip Sodium's boxing too. A model walk wants the bare builder, which Sodium writes in bulk.
    @Nullable
    public static VertexConsumer combineForQuads(List<VertexConsumer> list) {
        return combine(list, true);
    }

    @Nullable
    private static VertexConsumer combine(List<VertexConsumer> list, boolean quadsOnly) {
        Set<VertexConsumer> glint = GLINT_LAYER_BUFFERS;
        try {
            pruneKeepingMarks(list);
            if (list.isEmpty()) return null;
            if (quadsOnly && list.size() == 1 && glint.contains(list.get(0))) return new GlintLink.Single(list.get(0));
            // A chain of two-way consumers, never vanilla's n-way one, which forwards every call through a capturing
            // lambda. Sodium still writes a chain of them on its fast path when every end is a builder. Each link is a
            // GlintLink, which also takes putBulkData without Sodium's boxing and vanilla's per-quad garbage. Built from
            // the right, so the buffers are written in list order, as the n-way one wrote them.
            VertexConsumer chain = list.get(list.size() - 1);
            boolean chainGlint = glint.contains(chain);
            int k = 0;
            for (int i = list.size() - 2; i >= 0; i--, k++) {
                VertexConsumer vc = list.get(i);
                boolean vcGlint = glint.contains(vc);
                if (k == LAST_LINKS.length) LAST_LINKS = Arrays.copyOf(LAST_LINKS, k * 2);
                GlintLink last = LAST_LINKS[k];
                GlintLink link = last != null && last.joins(vc, vcGlint, chain, chainGlint) && reusableEnd(vc)
                        && (reusableEnd(chain) || chain instanceof GlintLink)
                        ? last : new GlintLink(vc, vcGlint, chain, chainGlint);
                LAST_LINKS[k] = link;
                chain = link;
                chainGlint = false; // from here the second end is a link, which takes putBulkData itself
            }
            return chain;
        } finally {
            glint.clear();
        }
    }

    // layers (from combine) for a model that writes one vertex at a time whatever is installed, as Uranus's boxes do.
    // A single glint layer is a bare builder, which Sodium fills fast from a vanilla model part but which takes a
    // per-vertex model through the six element calls when it is POSITION_TEX (under a shader pack, or an item model's
    // layer); that one is wrapped. A chain already writes its glint ends directly.
    public static VertexConsumer forVertexWrites(VertexConsumer layers) {
        return GlintQuads.positionTexBuilder(layers) ? new GlintLink.Single(layers) : layers;
    }

    // quads, already in the pose's space after transform, written once into every buffer in glints (glint layers
    // only, no base). For a draw that knows its quads, so a lone glint layer doesn't go through putBulkData.
    public static void writeGlintQuads(List<VertexConsumer> glints, List<BakedQuad> quads, PoseStack.Pose pose, int light) {
        prune(glints);
        if (glints.isEmpty() || quads.isEmpty()) return;
        int end = GlintQuads.transform(quads, pose);
        for (int i = 0; i < glints.size(); i++) GlintQuads.write(glints.get(i), end, light);
    }

    // end is what GlintQuads.transform returned for the quads still in its scratch.
    public static void writeGlintQuads(List<VertexConsumer> glints, int end, int light) {
        prune(glints);
        for (int i = 0; i < glints.size(); i++) GlintQuads.write(glints.get(i), end, light);
    }

    // The layer part of a RenderType's name. Only built on a cache miss: the caches key on the Layer itself.
    private static String layerKey(Layer l) {
        return l.design() + "|" + Arrays.toString(l.colors()) + "|" + l.speed()
                + "|" + l.patternScale() + "|" + l.scrollDir() + "|" + l.scrollOffset()
                + "|" + l.interpolate() + "|" + l.simultaneous() + "|" + l.seed();
    }

    /**
     * Shared builder for the model-space textured glints (worn armor, horse/entity body, trim), NEW_ENTITY or
     * POSITION_TEX per {@code entityFormat} (see {@link #modelGlintEntityFormat}).
     * All draw the design on Sampler0 through {@code rendertype_glint} (or its NEW_ENTITY twin) with the model-UV scroll matrix and cache
     * a persistent fixed buffer; they differ only in the depth / layering / write-mask their coplanar neighbour
     * demands (each caller's TRIED comment explains its own choice), the primitive {@code mode}, the RT name, and
     * the late-for-shaders tag. Mirrors {@link #chromaticRT} on the chromatic side. The caller owns the cache map
     * probe, the colour {@code holder}, {@link #registerLiveFixedBuffer}, and any {@link #tagAsOpaqueDecalForShaders};
     * this method only builds + captures the RenderType.
     */
    // Off a shader pack the model glints are NEW_ENTITY, the format of the model they draw over. Sodium 0.8 draws a
    // ModelPart through its cuboid writer only when every buffer it writes takes that format
    // (BufferBuilderExtension.sodium$canUseIntrinsics(format) is a format identity check, and VertexMultiConsumer
    // Double asks both ends), so a POSITION_TEX glint layer in a base + glint chain sent the base model, glint and
    // all, down vanilla's per-vertex Cube.compile (Mekanism's Java models, glinted mob bodies, surface layers). A
    // glint walk of its own also took vanilla's path while its base took Sodium's, two position computations for one
    // EQUAL depth test. glint_model and glint_multi_entity draw what rendertype_glint and glint_multi draw. Under a
    // pack the vanilla rendertype_glint stays: the pack replaces that program, never ours.
    private static boolean modelGlintEntityFormat(int colorIdx) {
        if (irisOverridesShaders() || glintModelShader == null) return false;
        return colorIdx != ALL_COLORS || glintMultiEntityShader != null;
    }

    private static RenderType modelGlintRT(Layer layer, int colorIdx, String namePrefix, String key,
            VertexFormat.Mode mode, float[] holder, DepthTestStateShard depthTest,
            LayeringStateShard layering, WriteMaskStateShard writeMask, CullStateShard cull, float brightness,
            String texturingName, boolean entityFormat) {
        GlintProfiler.count(Stat.RT_BUILD);
        ResourceLocation tex = layer.design();
        int phase = Math.max(colorIdx, 0);
        ShaderStateShard shader = colorIdx == ALL_COLORS
                ? (entityFormat ? GLINT_MULTI_ENTITY_SHADER_SHARD : GLINT_MULTI_SHADER_SHARD)
                : (entityFormat ? GLINT_MODEL_SHADER_SHARD : RENDERTYPE_GLINT_SHADER);
        RenderType rt = RenderType.create(
                namePrefix + "|" + key.hashCode() + (entityFormat ? "|e" : ""),
                entityFormat ? DefaultVertexFormat.NEW_ENTITY : DefaultVertexFormat.POSITION_TEX,
                mode,
                256,
                false,
                false,
                RenderType.CompositeState.builder()
                        .setShaderState(shader)
                        .setTextureState(glintTextureShard(tex, holder, brightness, layer, colorIdx))
                        .setWriteMaskState(writeMask)
                        .setCullState(cull)
                        .setDepthTestState(depthTest)
                        .setLayeringState(layering)
                        .setTransparencyState(GLINT_TRANSPARENCY)
                        .setTexturingState(new TexturingStateShard(texturingName,
                                () -> setModelScrollMatrix(layer, phase), RenderSystem::resetTextureMatrix))
                        .createCompositeState(false));
        putCapturedFixedBuffer(rt);
        return rt;
    }

    // The texture shard of a POSITION_TEX glint: the design tinted by holder, or every color at once for ALL_COLORS.
    private static TextureStateShard glintTextureShard(ResourceLocation tex, float[] holder, float brightness,
                                                       Layer layer, int colorIdx) {
        if (colorIdx == ALL_COLORS) return multiTextureShard(tex, layer, brightness);
        return new TextureStateShard(tex, false, false) {
            @Override public void setupRenderState() {
                beginGlintDraw();
                bindGlintTexture(tex, holder, brightness);
            }
            @Override public void clearRenderState() {
                endGlintDraw();
                super.clearRenderState();
                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            }
        };
    }

    // A chromatic shard: Sampler0 base (the white dummy, or a surface the overlay traces), Sampler1 the palette strip,
    // Sampler2 an optional cutout mask, and the colour modulator at alpha.
    private static TextureStateShard paletteShard(ResourceLocation base, ResourceLocation palette,
                                                  @Nullable ResourceLocation mask, float alpha) {
        return new TextureStateShard(base, false, false) {
            @Override public void setupRenderState() {
                beginGlintDraw();
                RenderSystem.setShaderTexture(0, base);
                RenderSystem.setShaderTexture(1, palette);
                if (mask != null) RenderSystem.setShaderTexture(2, mask);
                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, alpha);
            }
            @Override public void clearRenderState() {
                endGlintDraw();
                super.clearRenderState();
                RenderSystem.setShaderTexture(1, 0);
                if (mask != null) RenderSystem.setShaderTexture(2, 0);
                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            }
        };
    }

    // A textured NEW_ENTITY glint shard: the design on designUnit (0 or 1), the mask, if any, on the other, tinted by
    // holder. The design texture is looked up when drawn, since a resource reload replaces it.
    private static TextureStateShard designShard(ResourceLocation design, int designUnit,
                                                 @Nullable ResourceLocation mask, float[] holder) {
        int maskUnit = 1 - designUnit;
        return new TextureStateShard(designUnit == 0 || mask == null ? design : mask, false, false) {
            @Override public void setupRenderState() {
                beginGlintDraw();
                RenderSystem.setShaderTexture(designUnit, getTexture(design));
                if (mask != null) RenderSystem.setShaderTexture(maskUnit, mask);
                RenderSystem.setShaderColor(holder[0], holder[1], holder[2], holder[3]);
            }
            @Override public void clearRenderState() {
                endGlintDraw();
                super.clearRenderState();
                if (designUnit == 1 || mask != null) RenderSystem.setShaderTexture(1, 0);
                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            }
        };
    }

    private static <K> RenderType buildAndCache(Map<K, GlintRT> cache, K key, @Nullable float[] holder,
            @Nullable float[] frameColor, String name, Function<String, RenderType> build) {
        GlintProfiler.count(Stat.RT_BUILD);
        GlintRT g = new GlintRT(build.apply(name), holder);
        cache.put(key, g);
        return g.use(frameColor);
    }

    // The String a glint RenderType is named after. Built once, when the RenderType is.
    private static String glintName(String prefix, Layer layer, int layerIdx, int colorIdx, Object suffix) {
        return prefix + layerKey(layer) + "|" + colorIdx + "|" + layerIdx + "|" + suffix;
    }

    public static RenderType forArmorGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        return forArmorGlint(glint, layerIdx, frameColor, colorIdx, VertexFormat.Mode.QUADS);
    }

    /** TRIANGLES-mode worn-armor glint, for renderers that draw armor through a triangle-list RenderType
     *  (Epic Fight runs {@code armorCutoutNoCull} through {@code EpicFightRenderTypes.getTriangulated}). Keeps
     *  {@code forArmorGlint}'s EQUAL + {@code VIEW_OFFSET_Z_LAYERING} depth so the glint aligns with the
     *  offset-written armor depth; only the primitive mode differs (a QUADS RT fed a triangle stream shatters
     *  into facets). */
    public static RenderType forArmorGlintTriangles(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        return forArmorGlint(glint, layerIdx, frameColor, colorIdx, VertexFormat.Mode.TRIANGLES);
    }

    public static RenderType forArmorGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx,
            VertexFormat.Mode mode) {
        return forArmorGlint(glint, layerIdx, frameColor, colorIdx, mode, false);
    }

    // late: a separate RenderType in the shader pack's last (LINES) bucket. The worn-armor path used it to keep a
    // trimmed piece's glint in the trim cover's bucket; the cover moved to WATER_MASK (see tagAfterDecalsForShaders)
    // and a LINES armor glint would now draw over it, so the armor layer passes false.
    public static RenderType forArmorGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx,
            VertexFormat.Mode mode, boolean late) {
        Layer layer = glint.layers()[layerIdx];
        int ci = passColorIdx(layer, colorIdx);
        if (ci == SKIP_PASS) return null;
        // Key MUST include the primitive mode: a QUADS and a TRIANGLES RT for the same layer/color are
        // distinct fixed buffers; collapsing them would trip Mixin's "Duplicate delegates" guard. The layer
        // index is in it so two equal layers on one piece get two RenderTypes for the same reason.
        boolean entityFormat = modelGlintEntityFormat(ci);
        GlintKey gk = probe(V_ARMOR | modeBit(mode) | (late ? B_LATE : 0) | (entityFormat ? B_ENTITY_FORMAT : 0),
                layer, layerIdx, ci, null);
        GlintRT hit = BY_ARMOR_GLINT.get(gk);
        if (hit != null) {
            registerLiveFixedBuffer(hit.rt);
            return hit.use(frameColor);
        }
        gk = gk.copy(); // the probe is shared; a miss keeps its own key from here
        if (getTexture(layer.design()) == null) return null;
        String key = glintName("armor|", layer, layerIdx, ci, mode + (late ? "|late" : ""));
        float[] holder = new float[4];
        RenderType cached = (
                // TRIED: EQUAL_DEPTH_TEST (attempt 1: shared buffer only, no fixedBufferRegistry;
                // attempt 2: immediate BufferBuilder + bs.endBatch() pre-flush before glint render;
                // attempt 3: rename type to "~customglint:..." so it sorts after
                //   "minecraft:armor_cutout_no_cull" in fixedBuffers flush order, theory being
                //   armor depth wasn't written yet, all three → glint completely invisible)
                // LEQUAL required for visibility but bleeds through transparent cutout holes.
                // Root cause of attempt 1-3 failure: armorCutoutNoCull itself uses
                // VIEW_OFFSET_Z_LAYERING (polygonOffset -1,-10), writing depth as D-ε. All prior
                // EQUAL attempts also removed VIEW_OFFSET_Z_LAYERING, so the glint tested at raw
                // D while the buffer held D-ε, they never matched. Fix: EQUAL + keep
                // VIEW_OFFSET_Z_LAYERING so the glint also tests at D-ε, matching exactly.
                modelGlintRT(layer, ci, MOD_ID + ":custom_armor_glint", key, mode, holder,
                        EQUAL_DEPTH_TEST, VIEW_OFFSET_Z_LAYERING, COLOR_WRITE, NO_CULL, 1.0f,
                        MOD_ID + ":custom_armor_glint_texturing", entityFormat));
        GlintRT g = new GlintRT(cached, holder);
        BY_ARMOR_GLINT.put(gk, g);
        registerLiveFixedBuffer(cached);
        if (late) tagAsLateRenderForShaders(cached);
        return g.use(frameColor);
    }

    /**
     * Entity body glint (pigs, cows, zombies, … anything rendered through entityCutoutNoCull).
     * Aliases {@link #forHorseArmorGlint}: same render-state requirements (EQUAL depth + NO_LAYERING),
     * since LivingEntityRenderer body draws have no polygon offset. Separate method only for caller clarity.
     */
    public static RenderType forEntityGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        return forHorseArmorGlint(glint, layerIdx, frameColor, colorIdx);
    }

    /** TRIANGLES-mode entity-body glint, for renderers that draw through a triangle-list RenderType (Epic
     *  Fight patched meshes). A QUADS glint RT fed a triangle vertex stream reassembles the primitives wrong
     *  and shatters into facets; matching the primitive mode assembles it correctly. */
    public static RenderType forEntityGlintTriangles(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        return forHorseArmorGlint(glint, layerIdx, frameColor, colorIdx, VertexFormat.Mode.TRIANGLES);
    }

    /**
     * Entity glint for a TRANSLUCENT base surface (the slime's outer shell). Under a shader pack (Iris)
     * translucent entity geometry is deferred to a later pass than our fixed glint buffer would otherwise
     * flush, and the shell's depth is re-sorted per frame, so an EQUAL-depth glint tests against the wrong
     * reference (flicker / dropout) or the shell paints over it entirely (the glint vanishes). This variant
     * is a DISTINCT RT with LEQUAL depth tagged into the OPAQUE_DECAL bucket, so it flushes right after the
     * opaque pass but BEFORE the translucent shell, testing against stable opaque depth. A no-op without a
     * shader pack; opaque entity glint keeps its own EQUAL instance so its working ordering is unchanged.
     */
    public static RenderType forEntityGlintTranslucent(Data glint, int layerIdx, float[] frameColor, int colorIdx,
                                                       boolean triangles) {
        return forHorseArmorGlint(glint, layerIdx, frameColor, colorIdx,
                triangles ? VertexFormat.Mode.TRIANGLES : VertexFormat.Mode.QUADS, true);
    }

    // A translucent piece on a wearer under a shader pack (Immersive Armors' slime set). It flushes in the LINES
    // bucket, after the GENERAL_TRANSPARENT one the piece draws in, and tests EQUAL with no lift, so it lands only
    // where the piece itself wrote depth. The shell variant above is LEQUAL against the opaque depth under the piece,
    // and an armor texture is mostly empty: the slime set's nested layers discard most of their texels, write no depth
    // there, and the glint landed on the wearer's skin behind them. 1.20.1's forWornTranslucentGlint.
    public static RenderType forWornTranslucentGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        Layer layer = glint.layers()[layerIdx];
        int ci = passColorIdx(layer, colorIdx);
        if (ci == SKIP_PASS) return null;
        boolean entityFormat = modelGlintEntityFormat(ci);
        GlintKey gk = probe(V_WORN_TRANSLUCENT | (entityFormat ? B_ENTITY_FORMAT : 0), layer, layerIdx, ci, null);
        GlintRT hit = BY_HORSE_ARMOR_GLINT.get(gk);
        if (hit != null) {
            registerLiveFixedBuffer(hit.rt);
            return hit.use(frameColor);
        }
        gk = gk.copy(); // the probe is shared; a miss keeps its own key from here
        if (getTexture(layer.design()) == null) return null;
        String key = glintName("wornTranslucent|", layer, layerIdx, ci, "");
        float[] holder = new float[4];
        RenderType cached = modelGlintRT(layer, ci, MOD_ID + ":custom_worn_translucent_glint", key,
                VertexFormat.Mode.QUADS, holder, EQUAL_DEPTH_TEST, NO_LAYERING, COLOR_WRITE, NO_CULL, 1.0f,
                MOD_ID + ":custom_worn_translucent_glint_texturing", entityFormat);
        GlintRT g = new GlintRT(cached, holder);
        BY_HORSE_ARMOR_GLINT.put(gk, g);
        registerLiveFixedBuffer(cached);
        tagAsLateRenderForShaders(cached);
        return g.use(frameColor);
    }

    /**
     * Opaque entity-body glint tagged for late shader render. Off-pack the plain {@link #forEntityGlint} EQUAL
     * path carves the cutout against the body's own written depth (COLOR_WRITE, no depth write); under a shader
     * pack our fixed glint buffer flushes before Iris resolves opaque depth, so the EQUAL test reads incomplete
     * depth and the glint leaks onto the body's transparent-texel regions. Tagging it into the OPAQUE_DECAL
     * bucket defers the flush until opaque depth is stable, restoring the cutout. Same EQUAL + NO_LAYERING +
     * COLOR_WRITE + NO_CULL state as the opaque path; only the shader tag differs, so a distinct RT instance.
     */
    public static RenderType forEntityGlintShaderCutout(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        Layer layer = glint.layers()[layerIdx];
        int ci = passColorIdx(layer, colorIdx);
        if (ci == SKIP_PASS) return null;
        boolean entityFormat = modelGlintEntityFormat(ci);
        GlintKey gk = probe(V_ENT_SHADER_CUT | (entityFormat ? B_ENTITY_FORMAT : 0), layer, layerIdx, ci, null);
        GlintRT hit = BY_HORSE_ARMOR_GLINT.get(gk);
        if (hit != null) {
            registerLiveFixedBuffer(hit.rt);
            return hit.use(frameColor);
        }
        gk = gk.copy(); // the probe is shared; a miss keeps its own key from here
        if (getTexture(layer.design()) == null) return null;
        String key = glintName("entShaderCut|", layer, layerIdx, ci, "");
        float[] holder = new float[4];
        RenderType cached = modelGlintRT(layer, ci, MOD_ID + ":custom_entity_glint_shader_cutout", key,
                VertexFormat.Mode.QUADS, holder, EQUAL_DEPTH_TEST, NO_LAYERING, COLOR_WRITE, NO_CULL, 1.0f,
                MOD_ID + ":custom_entity_glint_shader_cutout_texturing", entityFormat);
        GlintRT g = new GlintRT(cached, holder);
        BY_HORSE_ARMOR_GLINT.put(gk, g);
        registerLiveFixedBuffer(cached);
        tagAsOpaqueDecalForShaders(cached);
        return g.use(frameColor);
    }

    // Colour boost for the translucent slime-shell glint under a shader pack: the OPAQUE_DECAL glint draws
    // before the shell, which then blends over it and roughly halves it, so lift it back toward full.
    private static final float SHELL_GLINT_BRIGHTNESS = 1.9f;

    // Horse armor uses entityCutoutNoCull (no polygon offset / no VIEW_OFFSET_Z_LAYERING).
    // forArmorGlint uses EQUAL + VIEW_OFFSET_Z_LAYERING; wrong offset → invisible on horses.
    // This variant keeps EQUAL + NO_LAYERING so depth matches, and scale 1.0 matches forArmorGlint visually.
    public static RenderType forHorseArmorGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        return forHorseArmorGlint(glint, layerIdx, frameColor, colorIdx, VertexFormat.Mode.QUADS, false);
    }

    public static RenderType forHorseArmorGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx,
                                                VertexFormat.Mode mode) {
        return forHorseArmorGlint(glint, layerIdx, frameColor, colorIdx, mode, false);
    }

    public static RenderType forHorseArmorGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx,
                                                VertexFormat.Mode mode, boolean lateForShaders) {
        Layer layer = glint.layers()[layerIdx];
        int ci = passColorIdx(layer, colorIdx);
        if (ci == SKIP_PASS) return null;
        boolean entityFormat = modelGlintEntityFormat(ci);
        GlintKey gk = probe(V_HORSE | modeBit(mode) | (lateForShaders ? B_LATE : 0)
                | (entityFormat ? B_ENTITY_FORMAT : 0), layer, layerIdx, ci, null);
        GlintRT hit = BY_HORSE_ARMOR_GLINT.get(gk);
        if (hit != null) {
            registerLiveFixedBuffer(hit.rt);
            return hit.use(frameColor);
        }
        gk = gk.copy(); // the probe is shared; a miss keeps its own key from here
        if (getTexture(layer.design()) == null) return null;
        String key = glintName("horse|", layer, layerIdx, ci, mode + (lateForShaders ? "|late" : ""));
        float[] holder = new float[4];
        RenderType cached = (
                modelGlintRT(layer, ci, MOD_ID + ":custom_horse_armor_glint", key, mode, holder,
                        // Opaque entity glint tests EQUAL (matches the body's own depth). The translucent
                        // slime-shell variant tests LEQUAL against stable opaque depth (OPAQUE_DECAL flushes
                        // before the shell), so shell front faces pass and anything behind a nearer opaque
                        // body is occluded.
                        lateForShaders ? LEQUAL_DEPTH_TEST : EQUAL_DEPTH_TEST,
                        // NO_LAYERING on both. The old shell path punched depth toward the camera with
                        // VIEW_OFFSET_Z_LAYERING to make the shell fail LEQUAL at the glint texels, but that
                        // projection nudge is honoured by some shader packs and ignored by others; on the packs
                        // that ignore it the shell paints over its own glint and only the inner-body glint shows
                        // through. Drop it so the state is pack-independent.
                        NO_LAYERING,
                        // COLOR_WRITE on both: the shell glint never writes depth, so no pack can act on a
                        // depth value and the base surface stays byte-identical to the no-glint case. Back-face
                        // CULL below replaces the depth write's self-occlusion.
                        COLOR_WRITE,
                        // The slime shell is one convex cube, so dropping its back faces IS its self-occlusion:
                        // exact, view-independent, and needs no depth. Opaque glint keeps NO_CULL (its EQUAL
                        // test already self-occludes against the body's depth).
                        lateForShaders ? CULL : NO_CULL,
                        // OPAQUE_DECAL flushes the shell glint BEFORE the translucent shell, so the shell then
                        // alpha-blends over it and attenuates it (~half of the additive glint survives). Boost
                        // the shell path's colour to compensate; the opaque path draws over solid geometry and
                        // needs no lift. Tunable eyeball constant.
                        lateForShaders ? SHELL_GLINT_BRIGHTNESS : 1.0f,
                        MOD_ID + ":custom_horse_armor_glint_texturing", entityFormat));
        GlintRT g = new GlintRT(cached, holder);
        BY_HORSE_ARMOR_GLINT.put(gk, g);
        registerLiveFixedBuffer(cached);
        if (lateForShaders) tagAsOpaqueDecalForShaders(cached);
        return g.use(frameColor);
    }

    /**
     * Cutout glint for armor whose MODEL is not its SHAPE: HorseArmorLayer renders the whole horse mesh with
     * the armor texture, so only that texture's alpha says which texels are armor. {@code armorTex} rides
     * Sampler1 and the glint_cutout shader alpha-tests it at the raw model UV, discarding on the same 0.1
     * cutoff rendertype_entity_cutout_no_cull used to draw the base armor. The cutout is exact and
     * per-fragment, in the same draw as the glint.
     *
     * <p>Two independent defects live on this path. They have separate causes and separate fixes; keep both.
     *
     * <p>CUTOUT, and the temporal flicker it used to cause. The cutout used to be a stencil-mask pass
     * (since removed). It was the sole reason anything here
     * called RenderTarget.enableStencil(), and on NeoForge that reformats the MAIN target's depth from
     * GL_DEPTH_COMPONENT to a packed GL_DEPTH32F_STENCIL8 (NeoForgeConfig useCombinedDepthStencilAttachment
     * defaults false, so it binds to GL_DEPTH_ATTACHMENT and GL_STENCIL_ATTACHMENT as two attachment points
     * on one texture). The mask then did a masked full-screen glClear(GL_STENCIL_BUFFER_BIT) on that packed
     * surface once per horse, mid-pass: a read-modify-write of every depth+stencil texel in the frame. That
     * was a whole-glint blink, only on horses (nothing else enabled the stencil) and only without a pack
     * (Iris binds a stencil-less gbuffer, so the ops no-op). The per-fragment shader cutout removes it: no
     * enableStencil, no glClear, no stencil at all.
     *
     * <p>OCCLUSION, and the coplanar z-fight it must not cause. HorseArmorLayer draws the base armor through
     * entityCutoutNoCull with no polygon offset, and HorseModel bakes the armor coplanar with the horse body
     * on the torso and neck, so EQUAL there is a per-pixel coin flip: the speckle. The glint is biased proud to
     * win the tie, but the bias is in the glint_cutout VERTEX SHADER (gl_Position), NOT a layering shard.
     * glPolygonOffset and VIEW_OFFSET both fixed this in vanilla and both vanished under Sodium, which
     * reimplements entity rendering (its own ModelCuboid vertex path) and drops flush-time GL / modelview
     * layering state. A gl_Position bias is what the rasterizer depth-tests, so nothing can drop it. This RT
     * therefore uses NO_LAYERING and LEQUAL: the biased glint sits proud of the un-biased base armor and wins,
     * and its far faces still fail LEQUAL behind the body.
     *
     * <p>The bias is necessary but not sufficient under Sodium: a bias only arbitrates a tie cleanly when both
     * meshes are the SAME geometry. The base armor draws NEW_ENTITY, which Sodium claims for renderCuboid; while
     * this RT was POSITION_TEX the glint fell to Sodium's vanilla-fallback path (format mismatch), so the two
     * coplanar meshes came off DIFFERENT vertex pipelines and the tie stayed non-deterministic despite the bias
     * (it resolves cleanly without Sodium, where both sides share one pipeline).
     * So this RT now also declares NEW_ENTITY, routing the glint through renderCuboid alongside the armor: same
     * pipeline, bit-identical coplanar corners, and the +0.01 bias is the only remaining delta. See the format
     * arg + the glint_cutout shader header for the TRIED detail.
     */
    public static RenderType forMountArmorGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx,
                                                ResourceLocation armorTex) {
        if (glintCutoutShader == null) return null;
        Layer layer = glint.layers()[layerIdx];
        ResourceLocation design = layer.design();
        GlintKey gk = probe(V_MOUNT, layer, layerIdx, colorIdx, armorTex);
        GlintRT hit = BY_MOUNT_ARMOR_GLINT.get(gk);
        if (hit != null) {
            registerLiveFixedBuffer(hit.rt);
            return hit.use(frameColor);
        }
        gk = gk.copy(); // the probe is shared; a miss keeps its own key from here
        if (getTexture(design) == null) return null;
        String key = glintName("mountcut|", layer, layerIdx, colorIdx, armorTex);
        float[] holder = new float[4];
        RenderType cached = buildAndCache(BY_MOUNT_ARMOR_GLINT, gk, holder, frameColor, key, k -> {
            // TRIED (2026-07-18, Sodium coplanar z-fight, shaders OFF): NEW_ENTITY, not POSITION_TEX. Sodium's
            // EntityRenderer.renderCuboid only claims a draw when the buffer format == EntityVertex.FORMAT
            // (== NEW_ENTITY); on a mismatch VertexConsumerUtils.convertOrLog returns null and the cube falls to
            // the vanilla per-vertex path. With POSITION_TEX the base horse armor (entity_cutout_no_cull,
            // NEW_ENTITY) went through renderCuboid while this glint went through vanilla compile, so the two
            // coplanar meshes were built by DIFFERENT pipelines under Sodium and the shader's camera-ward bias
            // could not deterministically win the tie (clean without Sodium, same pipeline both sides). Matching
            // NEW_ENTITY puts the glint back on the identical renderCuboid path as the armor. The glint_cutout
            // shader reads only Position+UV0; the other NEW_ENTITY attributes are written by compile and ignored.
            RenderType rt = RenderType.create(
                    MOD_ID + ":custom_mount_armor_glint_cutout|" + k.hashCode(),
                    DefaultVertexFormat.NEW_ENTITY,
                    VertexFormat.Mode.QUADS,
                    256,
                    false,
                    false,
                    RenderType.CompositeState.builder()
                            .setShaderState(GLINT_CUTOUT_SHADER_SHARD)
                            .setTextureState(designShard(design, 0, armorTex, holder))
                            .setWriteMaskState(COLOR_WRITE)
                            .setCullState(NO_CULL)
                            // LEQUAL, and the camera-ward bias that beats the coplanar tie lives in the
                            // glint_cutout VERTEX SHADER (gl_Position), NOT in a layering shard. The base armor
                            // is coplanar with the horse body on the torso and neck, so the glint must sit proud
                            // or it hatches per pixel. glPolygonOffset AND the VIEW_OFFSET modelview scale both
                            // work in vanilla, but Sodium reimplements entity rendering (its own ModelCuboid
                            // vertex path) and drops flush-time GL / modelview layering state, so both biases
                            // vanished under Sodium and the hatch returned (the "flickers only with Sodium"
                            // report). A bias baked into gl_Position cannot be dropped: it is what the rasterizer
                            // depth-tests. So this RT carries no layering; the shader owns the offset. LEQUAL
                            // because the biased glint sits proud of the un-biased base armor and must win.
                            .setDepthTestState(LEQUAL_DEPTH_TEST)
                            .setLayeringState(NO_LAYERING)
                            .setTransparencyState(GLINT_TRANSPARENCY)
                            .setTexturingState(new TexturingStateShard(MOD_ID + ":custom_mount_armor_glint_cutout_texturing",
                                    () -> setModelScrollMatrix(layer, colorIdx), RenderSystem::resetTextureMatrix))
                            .createCompositeState(false));
            putCapturedFixedBuffer(rt);
            return rt;
        });
        registerLiveFixedBuffer(cached);
        return cached;
    }

    /**
     * Elytra glint. Unlike horse armor (whose glint is coplanar with a SEPARATE horse-body mesh and so must sit
     * proud with a bias + LEQUAL), the elytra's glint relates only to its own base mesh, which is drawn cutout.
     * So it tests EQUAL against that base's own depth: only the nearest surface's glint matches, which
     * self-occludes the two folded wings where they overlap at the center instead of additively doubling the
     * seam. A biased LEQUAL glint (forMountArmorGlint) can't self-occlude there because the wings sit well within
     * the bias distance, so both pass and stack.
     *
     * <p>NEW_ENTITY so the glint rides Sodium's renderCuboid alongside the base and quantizes identically (what
     * lets EQUAL match under Sodium, the reason forArmorGlint's POSITION_TEX flickered there), and
     * VIEW_OFFSET_Z_LAYERING to match the base armorCutoutNoCull offset (dropped under Sodium for both, so they
     * stay equal). The glint_model shader carries no camera-ward bias, precisely so EQUAL can match; no Sampler1
     * mask, since the EQUAL test already clips the glint to the base's opaque texels.
     */
    public static RenderType forElytraGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        if (glintModelShader == null) return null;
        Layer layer = glint.layers()[layerIdx];
        ResourceLocation design = layer.design();
        GlintKey gk = probe(V_ELYTRA, layer, layerIdx, colorIdx, null);
        GlintRT hit = BY_MOUNT_ARMOR_GLINT.get(gk);
        if (hit != null) {
            registerLiveFixedBuffer(hit.rt);
            return hit.use(frameColor);
        }
        gk = gk.copy(); // the probe is shared; a miss keeps its own key from here
        if (getTexture(design) == null) return null;
        String key = glintName("elytra|", layer, layerIdx, colorIdx, "");
        float[] holder = new float[4];
        RenderType cached = buildAndCache(BY_MOUNT_ARMOR_GLINT, gk, holder, frameColor, key, k -> {
            RenderType rt = RenderType.create(
                    MOD_ID + ":custom_elytra_glint|" + k.hashCode(),
                    DefaultVertexFormat.NEW_ENTITY,
                    VertexFormat.Mode.QUADS,
                    256, false, false,
                    RenderType.CompositeState.builder()
                            .setShaderState(GLINT_MODEL_SHADER_SHARD)
                            .setTextureState(designShard(design, 0, null, holder))
                            .setWriteMaskState(COLOR_WRITE)
                            .setCullState(NO_CULL)
                            // EQUAL against the base elytra's own cutout depth (same VIEW_OFFSET), so only the
                            // nearest wing's glint matches and the overlapping far wing fails, order-independently.
                            // No shader bias, unlike forMountArmorGlint, precisely so this EQUAL test can match.
                            .setDepthTestState(EQUAL_DEPTH_TEST)
                            .setLayeringState(VIEW_OFFSET_Z_LAYERING)
                            .setTransparencyState(GLINT_TRANSPARENCY)
                            .setTexturingState(new TexturingStateShard(MOD_ID + ":custom_elytra_glint_texturing",
                                    () -> setModelScrollMatrix(layer, colorIdx), RenderSystem::resetTextureMatrix))
                            .createCompositeState(false));
            putCapturedFixedBuffer(rt);
            return rt;
        });
        registerLiveFixedBuffer(cached);
        return cached;
    }

    /** Horse-armor chromatic slick: the {@link #forMountChromaticGlint chromatic} counterpart of the cutout
     *  {@link #forMountArmorGlint}. Procedural design (no PNG), so it uses the chromatic_cutout shader with the
     *  palette on Sampler1 and the armor texture on Sampler2 for the shape cutout. Same coplanar depth setup as
     *  the cutout glint (LEQUAL + NO_LAYERING + the +0.01 gl_Position bias in the shader) and NEW_ENTITY so it
     *  rides Sodium's renderCuboid alongside the base armor. */
    public static RenderType forMountChromaticGlint(Data glint, int layerIdx, ResourceLocation armorTex) {
        if (chromaticCutoutShader == null) return null;
        Layer layer = glint.layers()[layerIdx];
        GlintKey gk = probe(V_MOUNT_CHROMA, layer, layerIdx, 0, armorTex);
        GlintRT hit = BY_MOUNT_ARMOR_GLINT.get(gk);
        if (hit != null) {
            registerLiveFixedBuffer(hit.rt);
            return hit.use(null);
        }
        gk = gk.copy(); // the probe is shared; a miss keeps its own key from here
        int[] colors = chromaticColors(layer.colors());
        final int colorCount = Math.min(colors.length, 8);   // 8 = the palette texels the chromatic fsh reads
        final ResourceLocation white = getWhiteTexture();
        final ResourceLocation palette = getPaletteTexture(colors);
        String key = "mountchroma|" + colorsKey(colors) + "|" + layer.speed() + "|" + layer.patternScale()
                + "|" + layer.seed() + "|" + layerIdx + "|" + armorTex;
        RenderType cached = buildAndCache(BY_MOUNT_ARMOR_GLINT, gk, null, null, key, k -> {
            RenderType rt = RenderType.create(
                    MOD_ID + ":custom_mount_chromatic_cutout|" + k.hashCode(),
                    DefaultVertexFormat.NEW_ENTITY,
                    VertexFormat.Mode.QUADS,
                    256,
                    false,
                    false,
                    RenderType.CompositeState.builder()
                            .setShaderState(CHROMATIC_CUTOUT_SHADER_SHARD)
                            .setTextureState(paletteShard(white, palette, armorTex, 1.0f))
                            .setWriteMaskState(COLOR_WRITE)
                            .setCullState(NO_CULL)
                            // Same coplanar depth setup as forMountArmorGlint: LEQUAL, NO_LAYERING, the bias is in
                            // the chromatic_cutout VERTEX SHADER (gl_Position), so it survives Sodium.
                            .setDepthTestState(LEQUAL_DEPTH_TEST)
                            .setLayeringState(NO_LAYERING)
                            .setTransparencyState(GLINT_TRANSPARENCY)
                            .setTexturingState(new TexturingStateShard(MOD_ID + ":custom_mount_chromatic_cutout_texturing|" + k.hashCode(),
                                    () -> setChromaticMatrix(layer, CHROMATIC_MODEL_UV_SCALE, CHROMATIC_MODEL_UV_SCALE, colorCount),
                                    RenderSystem::resetTextureMatrix))
                            .createCompositeState(false));
            putCapturedFixedBuffer(rt);
            return rt;
        });
        BY_MOUNT_ARMOR_GLINT.get(gk).palette = colorsKey(colors);
        registerLiveFixedBuffer(cached);
        return cached;
    }

    /** Elytra chromatic slick: the {@link #forElytraGlint chromatic} counterpart. Like forElytraGlint it tests
     *  EQUAL against the base elytra's own cutout depth (NEW_ENTITY for Sodium, VIEW_OFFSET to match the base,
     *  the chromatic_model shader with no camera-ward bias), so the two folded wings self-occlude at the center
     *  instead of the LEQUAL bias of {@link #forMountChromaticGlint} letting both overlapping faces double. */
    public static RenderType forElytraChromaticGlint(Data glint, int layerIdx) {
        if (chromaticModelShader == null) return null;
        Layer layer = glint.layers()[layerIdx];
        GlintKey gk = probe(V_ELYTRA_CHROMA, layer, layerIdx, 0, null);
        GlintRT hit = BY_MOUNT_ARMOR_GLINT.get(gk);
        if (hit != null) {
            registerLiveFixedBuffer(hit.rt);
            return hit.use(null);
        }
        gk = gk.copy(); // the probe is shared; a miss keeps its own key from here
        int[] colors = chromaticColors(layer.colors());
        final int colorCount = Math.min(colors.length, 8);   // 8 = the palette texels the chromatic fsh reads
        final ResourceLocation white = getWhiteTexture();
        final ResourceLocation palette = getPaletteTexture(colors);
        String key = "elytrachroma|" + colorsKey(colors) + "|" + layer.speed() + "|" + layer.patternScale()
                + "|" + layer.seed() + "|" + layerIdx;
        RenderType cached = buildAndCache(BY_MOUNT_ARMOR_GLINT, gk, null, null, key, k -> {
            RenderType rt = RenderType.create(
                    MOD_ID + ":custom_elytra_chromatic|" + k.hashCode(),
                    DefaultVertexFormat.NEW_ENTITY,
                    VertexFormat.Mode.QUADS,
                    256, false, false,
                    RenderType.CompositeState.builder()
                            .setShaderState(CHROMATIC_MODEL_SHADER_SHARD)
                            .setTextureState(paletteShard(white, palette, null, 1.0f))
                            .setWriteMaskState(COLOR_WRITE)
                            .setCullState(NO_CULL)
                            // EQUAL against the base elytra's cutout depth (same VIEW_OFFSET), no shader bias, so
                            // only the nearest wing's slick matches and the overlapping far wing fails.
                            .setDepthTestState(EQUAL_DEPTH_TEST)
                            .setLayeringState(VIEW_OFFSET_Z_LAYERING)
                            .setTransparencyState(GLINT_TRANSPARENCY)
                            .setTexturingState(new TexturingStateShard(MOD_ID + ":custom_elytra_chromatic_texturing|" + k.hashCode(),
                                    () -> setChromaticMatrix(layer, CHROMATIC_MODEL_UV_SCALE, CHROMATIC_MODEL_UV_SCALE, colorCount),
                                    RenderSystem::resetTextureMatrix))
                            .createCompositeState(false));
            putCapturedFixedBuffer(rt);
            return rt;
        });
        BY_MOUNT_ARMOR_GLINT.get(gk).palette = colorsKey(colors);
        registerLiveFixedBuffer(cached);
        return cached;
    }

    // Trim glint
    // A vanilla trim is drawn on the armor's own geometry at the armor's own depth, so depth alone can't tell a
    // trim texel from an armor texel, and the armor's own glint lands on the trim too. The cover draws the trim
    // again after the armor glint has flushed, as vanilla draws it plus a polygon offset, so the trim's texels are
    // the trim's colors again whatever glint went over them, and their depth is pulled a hair nearer. The trim
    // glint's EQUAL test, drawn with the same offset, then passes on the trim alone.
    //
    // TRIED (1.20.1): a depth-only mask under the trim before the armor glint, so the armor glint's EQUAL test
    // failed there. The armor glint still showed on the trim in game. Covering after the glint doesn't depend on
    // the armor glint's depth at all.
    //
    // TRIED (1.20.1): pulling nearer by scaling the modelview past vanilla's 0.99975586. The inventory's player
    // preview is orthographic and its modelview is translated far down z first, so the scale moved half the model
    // away from the viewer. A polygon offset moves depth alone, under any projection. On top of vanilla's own
    // scale, so the geometry lands exactly where the trim drew.
    //
    // TRIED (1.20.1): polygonOffset(-1, -10). The -1 factor scales with a face's depth slope, which under the
    // inventory preview's orthographic projection is huge on faces seen edge-on, so the trim on the back of the
    // armor came through the body in front of it. Units alone are a fixed step of the depth buffer's resolution.
    //
    // The trim glint is the armor glint's POSITION_TEX through rendertype_glint, matched to the cover the way the
    // armor glint is matched to the armor, so a shader pack draws it with its own glint program.
    private static final float TRIM_OFFSET_UNITS = -10.0f;
    private static final float VANILLA_VIEW_OFFSET_SCALE = 0.99975586f;
    private static final LayeringStateShard TRIM_LIFT_LAYERING = new LayeringStateShard("customglint_trim_lift",
            () -> {
                Matrix4fStack stack = RenderSystem.getModelViewStack();
                stack.pushMatrix();
                stack.scale(VANILLA_VIEW_OFFSET_SCALE, VANILLA_VIEW_OFFSET_SCALE, VANILLA_VIEW_OFFSET_SCALE);
                RenderSystem.applyModelViewMatrix();
                RenderSystem.polygonOffset(0.0f, TRIM_OFFSET_UNITS);
                RenderSystem.enablePolygonOffset();
            },
            () -> {
                RenderSystem.polygonOffset(0.0f, 0.0f);
                RenderSystem.disablePolygonOffset();
                RenderSystem.getModelViewStack().popMatrix();
                RenderSystem.applyModelViewMatrix();
            });
    private static RenderType trimCover;

    // Sheets.armorTrimsSheet (armorCutoutNoCull on the trims atlas) with TRIM_LIFT_LAYERING in place of
    // VIEW_OFFSET_Z_LAYERING. Fed through the trim sprite's wrap with vanilla's renderTrim arguments, so it comes
    // out the same colors and light as the trim under it.
    public static RenderType forTrimCover() {
        if (trimCover == null) {
            GlintProfiler.count(Stat.RT_BUILD);
            trimCover = RenderType.create(
                    MOD_ID + ":trim_cover",
                    DefaultVertexFormat.NEW_ENTITY,
                    VertexFormat.Mode.QUADS,
                    1536, true, false,
                    RenderType.CompositeState.builder()
                            .setShaderState(RENDERTYPE_ARMOR_CUTOUT_NO_CULL_SHADER)
                            .setTextureState(new TextureStateShard(Sheets.ARMOR_TRIMS_SHEET, false, false))
                            .setTransparencyState(NO_TRANSPARENCY)
                            .setCullState(NO_CULL)
                            .setLightmapState(LIGHTMAP)
                            .setOverlayState(OVERLAY)
                            .setLayeringState(TRIM_LIFT_LAYERING)
                            .createCompositeState(true));
            putCapturedFixedBuffer(trimCover);
            keepFixedBuffer(trimCover);
            tagAfterDecalsForShaders(trimCover);
        }
        registerLiveFixedBuffer(trimCover);
        return trimCover;
    }

    // armorCutoutNoCull of tex with TRIM_LIFT_LAYERING: a piece redrawn as its own draw left it, one step in front of
    // both the body it lies on and worn armor (VIEW_OFFSET_Z_LAYERING), so neither one's EQUAL glint passes on it,
    // whichever order the batches flush in. For equipment another mod draws on its mount's own model at the body's
    // depth (Ice and Fire's saddles, bridles and chests). No fixed buffer: it draws in whatever order its source puts
    // it, which the lift makes not matter. One per texture, and only a handful of textures ever ask.
    private static final Map<ResourceLocation, RenderType> LIFTED_CUTOUTS = new HashMap<>();

    public static RenderType forLiftedCutout(ResourceLocation tex) {
        return LIFTED_CUTOUTS.computeIfAbsent(tex, t -> {
            GlintProfiler.count(Stat.RT_BUILD);
            return RenderType.create(
                    MOD_ID + ":lifted_cutout|" + t,
                    DefaultVertexFormat.NEW_ENTITY,
                    VertexFormat.Mode.QUADS,
                    1536, true, false,
                    RenderType.CompositeState.builder()
                            .setShaderState(RENDERTYPE_ARMOR_CUTOUT_NO_CULL_SHADER)
                            .setTextureState(new TextureStateShard(t, false, false))
                            .setTransparencyState(NO_TRANSPARENCY)
                            .setCullState(NO_CULL)
                            .setLightmapState(LIGHTMAP)
                            .setOverlayState(OVERLAY)
                            .setLayeringState(TRIM_LIFT_LAYERING)
                            .createCompositeState(true));
        });
    }

    // forArmorGlint with TRIM_LIFT_LAYERING in place of VIEW_OFFSET_Z_LAYERING, so EQUAL lands on the cover's depth.
    public static RenderType forTrimGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        Layer layer = glint.layers()[layerIdx];
        int ci = passColorIdx(layer, colorIdx);
        if (ci == SKIP_PASS) return null;
        boolean entityFormat = modelGlintEntityFormat(ci);
        GlintKey gk = probe(V_TRIM | (entityFormat ? B_ENTITY_FORMAT : 0), layer, layerIdx, ci, null);
        GlintRT hit = BY_TRIM_GLINT.get(gk);
        if (hit != null) {
            registerLiveFixedBuffer(hit.rt);
            return hit.use(frameColor);
        }
        gk = gk.copy(); // the probe is shared; a miss keeps its own key from here
        if (getTexture(layer.design()) == null) return null;
        String key = glintName("trim|", layer, layerIdx, ci, "");
        float[] holder = new float[4];
        RenderType cached = modelGlintRT(layer, ci, MOD_ID + ":custom_trim_glint", key, VertexFormat.Mode.QUADS, holder,
                EQUAL_DEPTH_TEST, TRIM_LIFT_LAYERING, COLOR_WRITE, NO_CULL, 1.0f, MOD_ID + ":custom_trim_glint_texturing",
                entityFormat);
        GlintRT g = new GlintRT(cached, holder);
        BY_TRIM_GLINT.put(gk, g);
        registerLiveFixedBuffer(cached);
        tagAsLateRenderForShaders(cached);
        return g.use(frameColor);
    }

    // forChromaticArmorGlint with TRIM_LIFT_LAYERING, for a chromatic trim glint. Off a shader pack only, like
    // every in-phase chromatic draw.
    public static RenderType forChromaticTrimGlint(Data glint, int layerIdx) {
        if (chromaticShader == null) return null;
        RenderType rt = chromaticRT(glint.layers()[layerIdx], "trim", layerIdx, CHROMATIC_MODEL_UV_SCALE,
                CHROMATIC_MODEL_UV_SCALE, TRIM_LIFT_LAYERING);
        tagAsLateRenderForShaders(rt);
        return rt;
    }

    // The same trick on the item: its trim is a generated layer (a trims/items/ sprite) whose faces lie on the armor
    // layer's, so the cover draws the trim's quads again from the block atlas, cut out so only its opaque texels
    // count, pulled nearer, and the trim glint's EQUAL test passes on those alone. The pull is the polygon offset
    // only. The worn trim's modelview scale moves a GUI icon sideways by a fraction of a pixel, which the cover
    // would show as a seam against the trim under it.
    private static final LayeringStateShard ITEM_TRIM_LIFT_LAYERING = new LayeringStateShard("customglint_item_trim_lift",
            () -> {
                RenderSystem.polygonOffset(0.0f, TRIM_OFFSET_UNITS);
                RenderSystem.enablePolygonOffset();
            },
            () -> {
                RenderSystem.polygonOffset(0.0f, 0.0f);
                RenderSystem.disablePolygonOffset();
            });
    private static RenderType itemTrimCover, itemTrimDepthCover;

    // entityCutout on the block atlas, where the item trim sprites live, with ITEM_TRIM_LIFT_LAYERING. Permanent, so
    // it flushes after the item's own glint (which then can't show on the trim) and before the trim glint.
    //
    // A piece with no glint or foil of its own (overGlint false) has nothing on its trim to paint over, so its cover
    // only leaves the lifted depth: position_tex with the colour mask off, which takes the block GlintQuads staged
    // for the trim glint layers. Vanilla's putBulkData into the entity cover put the unglinted piece's icon at
    // +1.53 ms and +262 KB a frame for 90 icons (suite 153143, 2026-12-13; 1.20.1 went from +1.51 and +304 KB to
    // +1.22 and +49 KB with this). The depth cover is only for where our own program draws, so a pack's level pass
    // gets the entity cover. position_tex drops a texel at alpha 0 where entityCutout drops it under 0.1.
    //
    // Both types are made, registered and adopted into src together, whichever one is asked for. One that got its
    // builder after the first trim glint type would flush behind it.
    public static RenderType forItemTrimCover(MultiBufferSource src, boolean overGlint) {
        if (itemTrimCover == null) {
            GlintProfiler.count(Stat.RT_BUILD);
            GlintProfiler.count(Stat.RT_BUILD);
            itemTrimDepthCover = RenderType.create(
                    MOD_ID + ":item_trim_depth_cover",
                    DefaultVertexFormat.POSITION_TEX,
                    VertexFormat.Mode.QUADS,
                    256, false, false,
                    RenderType.CompositeState.builder()
                            .setShaderState(POSITION_TEX_SHADER)
                            .setTextureState(new TextureStateShard(TextureAtlas.LOCATION_BLOCKS, false, false))
                            .setCullState(NO_CULL)
                            .setWriteMaskState(DEPTH_WRITE)
                            .setLayeringState(ITEM_TRIM_LIFT_LAYERING)
                            .createCompositeState(false));
            itemTrimCover = RenderType.create(
                    MOD_ID + ":item_trim_cover",
                    DefaultVertexFormat.NEW_ENTITY,
                    VertexFormat.Mode.QUADS,
                    256, true, false,
                    RenderType.CompositeState.builder()
                            .setShaderState(RENDERTYPE_ENTITY_CUTOUT_SHADER)
                            .setTextureState(new TextureStateShard(TextureAtlas.LOCATION_BLOCKS, false, false))
                            .setTransparencyState(NO_TRANSPARENCY)
                            .setCullState(NO_CULL)
                            .setLightmapState(LIGHTMAP)
                            .setOverlayState(OVERLAY)
                            .setLayeringState(ITEM_TRIM_LIFT_LAYERING)
                            .createCompositeState(true));
            putCapturedFixedBuffer(itemTrimCover);
            keepFixedBuffer(itemTrimCover);
            tagAfterDecalsForShaders(itemTrimCover);
            putCapturedFixedBuffer(itemTrimDepthCover);
            keepFixedBuffer(itemTrimDepthCover);
            tagAfterDecalsForShaders(itemTrimDepthCover);
        }
        registerLiveFixedBuffer(itemTrimCover);
        registerLiveFixedBuffer(itemTrimDepthCover);
        adopt(src, itemTrimCover);
        adopt(src, itemTrimDepthCover);
        return overGlint || irisOverridesShaders() ? itemTrimCover : itemTrimDepthCover;
    }

    // forGlint's flat item glint with ITEM_TRIM_LIFT_LAYERING, so EQUAL lands on the item trim cover's depth.
    public static RenderType forItemTrimGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        return itemGlint(BY_ITEM_TRIM_GLINT, V_ITEM_TRIM, "custom_item_trim_glint", ITEM_TRIM_LIFT_LAYERING, true,
                glint, layerIdx, frameColor, true, colorIdx, false);
    }

    // forChromaticGlint's flat item slick with ITEM_TRIM_LIFT_LAYERING. Off a shader pack only, like every in-phase
    // chromatic draw.
    public static RenderType forChromaticItemTrimGlint(Data glint, int layerIdx) {
        if (chromaticShader == null) return null;
        ensureAtlasDims();
        RenderType rt = chromaticRT(glint.layers()[layerIdx], "itemtrim", layerIdx, cachedAtlasW / 16.0f,
                cachedAtlasH / 16.0f, ITEM_TRIM_LIFT_LAYERING);
        tagAsLateRenderForShaders(rt);
        return rt;
    }

    public static RenderType forGlint(Data glint, int layerIdx, float[] frameColor, boolean isItem, int colorIdx) {
        // isItem=true → flat item model (sword, tool, etc.) → scale 8.0 matches vanilla glint().
        // isItem=false → 3D entity model (trident, etc.) → 1.0 gives visible pattern detail;
        // vanilla entityGlint() uses 0.16 but that tiles too infrequently for custom designs.
        // 1024x512 is the atlas the 8.0 was tuned against, and it is NOT square, so the two axes are
        // calibrated separately: one shared factor stretches a design into diamonds on a taller atlas.
        // layerIdx is in the key so two equal layers at different indices get two RenderTypes. One RenderType twice
        // in applyGlint's VertexMultiConsumer is the "Duplicate delegates" crash under Sodium.
        return forGlint(glint, layerIdx, frameColor, isItem, colorIdx, !isItem);
    }

    // modelParts: the draw writes vertices one at a time (model parts, a Uranus model), which a NEW_ENTITY glint
    // serves better (Sodium's cuboid writer, BufferBuilder's one-call path); false for baked quads drawn at the 3D
    // scale (a backpack), which GlintQuads pushes and a POSITION_TEX glint serves with fewer bytes.
    public static RenderType forGlint(Data glint, int layerIdx, float[] frameColor, boolean isItem, int colorIdx,
                                      boolean modelParts) {
        return itemGlint(BY_GLINT_ITEM, V_ITEM | (isItem ? B_ISITEM : 0), "custom_glint", NO_LAYERING, false,
                glint, layerIdx, frameColor, isItem, colorIdx, modelParts);
    }

    private static RenderType itemGlint(Map<GlintKey, GlintRT> cache, int variant, String name,
            LayeringStateShard layering, boolean lateForShaders, Data glint, int layerIdx, float[] frameColor,
            boolean isItem, int colorIdx, boolean modelParts) {
        Layer layer = glint.layers()[layerIdx];
        int ci = passColorIdx(layer, colorIdx);
        if (ci == SKIP_PASS) return null;
        // A model item (trident, shield, any BEWLR item) draws model parts through this glint, so it takes NEW_ENTITY
        // like the other model glints (see modelGlintEntityFormat). Baked quads (a flat icon, a backpack) stay
        // POSITION_TEX: Sodium's cuboid writer never draws them, and GlintQuads pushes fewer bytes.
        boolean entityFormat = modelParts && modelGlintEntityFormat(ci);
        GlintKey gk = probe(variant | (entityFormat ? B_ENTITY_FORMAT : 0), layer, layerIdx, ci, null);
        GlintRT hit = cache.get(gk);
        if (hit != null) {
            registerLiveFixedBuffer(hit.rt);
            return hit.use(frameColor);
        }
        gk = gk.copy(); // the probe is shared; a miss keeps its own key from here
        if (getTexture(layer.design()) == null) return null;
        ensureAtlasDims();
        float scaleU = isItem ? (8.0f * cachedAtlasW / 1024.0f) : 1.0f;
        float scaleV = isItem ? (8.0f * cachedAtlasH / 512.0f) : 1.0f;
        GlintProfiler.count(Stat.RT_BUILD);
        String key = glintName("", layer, layerIdx, ci, isItem);
        ResourceLocation tex = layer.design();
        float[] holder = new float[4];
        int phase = Math.max(ci, 0);
        ShaderStateShard shader = ci == ALL_COLORS
                ? (entityFormat ? GLINT_MULTI_ENTITY_SHADER_SHARD : GLINT_MULTI_SHADER_SHARD)
                : (entityFormat ? GLINT_MODEL_SHADER_SHARD : RENDERTYPE_GLINT_SHADER);
        RenderType rt = RenderType.create(
                MOD_ID + ":" + name + "|" + key.hashCode() + (entityFormat ? "|e" : ""),
                entityFormat ? DefaultVertexFormat.NEW_ENTITY : DefaultVertexFormat.POSITION_TEX,
                VertexFormat.Mode.QUADS,
                256,
                false,
                false,
                RenderType.CompositeState.builder()
                        .setShaderState(shader)
                        .setTextureState(glintTextureShard(tex, holder, 1.0f, layer, ci))
                        .setWriteMaskState(COLOR_WRITE)
                        .setCullState(NO_CULL)
                        .setDepthTestState(EQUAL_DEPTH_TEST)
                        .setLayeringState(layering)
                        .setTransparencyState(GLINT_TRANSPARENCY)
                        .setTexturingState(new TexturingStateShard(MOD_ID + ":" + name + "_texturing",
                                () -> setItemScrollMatrix(layer, phase, scaleU, scaleV), RenderSystem::resetTextureMatrix))
                        .createCompositeState(false));
        putCapturedFixedBuffer(rt);
        GlintRT g = new GlintRT(rt, holder);
        cache.put(gk, g);
        registerLiveFixedBuffer(rt);
        if (lateForShaders) tagAsLateRenderForShaders(rt);
        return g.use(frameColor);
    }

    public static int computeAnimatedColor(Data glint, int layerIdx) {
        return computeAnimatedColor(glint, layerIdx, 0.0f);
    }

    /** As {@link #computeAnimatedColor(Data, int)} but shifted by {@code phaseFraction} of a full colour loop.
     *  The glow OUTLINE ring passes {@link #GLOW_RING_PHASE_OFFSET} so it lands on a different point of the
     *  cycle than the item's own animated tint, so you see two colours at once instead of one. */
    public static int computeAnimatedColor(Data glint, int layerIdx, float phaseFraction) {
        if (glint == null || layerIdx < 0 || layerIdx >= glint.layers().length) return 0xFFFFFFFF;
        Layer layer = glint.layers()[layerIdx];
        int[] colors = layer.colors();
        if (colors.length == 0) return 0xFFFFFFFF;
        if (colors.length == 1) return colors[0];
        // Wall-clock ticks, NOT game time: a screen pausing the game (singleplayer) freezes game time, which
        // sticks the colour on one point of the cycle. A two-colour glint with a near-invisible colour (the
        // layer tear's yellow/black) then freezes blank in a menu; wall-clock keeps it cycling like it does
        // in the running world.
        long gameTime = Util.getMillis() / 50L;
        return sampleColorCycle(colors, gameTime, (TICKS_PER_COLOR * colors.length) / layer.speed(),
                layer.interpolate(), phaseFraction);
    }

    /** Phase offset (fraction of a full colour loop) applied to the glow OUTLINE ring so it never shows the
     *  same colour as the item's own animated tint at the same instant. Half a cycle = maximum contrast: when
     *  the inner tint is on one colour, the ring is on the opposite side of the loop, so a multi-colour glow
     *  shows two different colours at once instead of one. Mirrors the 1.20.1 GLOW_RING_PHASE_OFFSET. */
    public static final float GLOW_RING_PHASE_OFFSET = 0.5f;

    public static int computeAnimatedGlowColor(int[] colors) {
        return computeAnimatedGlowColor(colors, 1.0f, true);
    }

    /** As above at a chosen {@code speed} (a higher speed cycles faster, mirroring the glint layer speed) and
     *  either blending between colors ({@code interpolate}) or stepping hard between them. Uses GAME time: the
     *  glow OUTLINE (ring/halo) animates on this so it matches the in-world clock. */
    public static int computeAnimatedGlowColor(int[] colors, float speed, boolean interpolate) {
        return computeAnimatedGlowColor(colors, speed, interpolate, 0.0f);
    }

    /** As above but shifted by {@code phaseFraction} of a full colour loop (see {@link #GLOW_RING_PHASE_OFFSET}). */
    public static int computeAnimatedGlowColor(int[] colors, float speed, boolean interpolate, float phaseFraction) {
        Minecraft mc = Minecraft.getInstance();
        long gameTime = mc.level != null ? mc.level.getGameTime() : 0;
        return computeAnimatedGlowColorAt(colors, gameTime, speed, interpolate, phaseFraction);
    }

    /** WALL-CLOCK variant of {@link #computeAnimatedGlowColor}, ticked off {@code Util.getMillis} instead of
     *  game time. The trim texture's tinted edge ("white × rgb") uses this so it runs on a DIFFERENT clock than
     *  the game-time glow outline: the edge and the ring/halo show different colours at the same moment. */
    public static int computeAnimatedGlowColorGui(int[] colors, float speed, boolean interpolate) {
        return computeAnimatedGlowColorAt(colors, Util.getMillis() / 50L, speed, interpolate, 0.0f);
    }

    private static int computeAnimatedGlowColorAt(int[] colors, long timeTicks, float speed, boolean interpolate, float phaseFraction) {
        if (colors.length == 0) return 0xFFFFFFFF;
        if (colors.length == 1) return colors[0];
        if (!Float.isFinite(speed) || speed <= 0) speed = 1.0f;
        return sampleColorCycle(colors, timeTicks, (TICKS_PER_COLOR * colors.length) / speed,
                interpolate, phaseFraction);
    }

    /** One colour holds for a second at speed 1 (20 ticks); speed divides that, so speed 2 is half a second. */
    private static final float TICKS_PER_COLOR = 20.0f;

    /** Samples a colour cycle: {@code timeTicks} wrapped into {@code totalTicks}, shifted by
     *  {@code phaseFraction} of a full loop, then either the hard step or a blend into the next colour.
     *  Callers pass {@code totalTicks} already computed so each keeps its own tick source and its own speed
     *  handling (the glint path has no speed guard, the glow path clamps a bad speed to 1). */
    private static int sampleColorCycle(int[] colors, long timeTicks, float totalTicks,
                                        boolean interpolate, float phaseFraction) {
        float t = (timeTicks % Math.max(1L, (long) totalTicks)) / totalTicks * colors.length;
        t = ((t + phaseFraction * colors.length) % colors.length + colors.length) % colors.length;
        int idx = (int) t % colors.length;
        if (!interpolate) return colors[idx];
        float frac = t - (int) t;
        int c1 = colors[idx], c2 = colors[(idx + 1) % colors.length];
        int a = (int)(((c1 >> 24) & 0xFF) * (1 - frac) + ((c2 >> 24) & 0xFF) * frac);
        int r = (int)(((c1 >> 16) & 0xFF) * (1 - frac) + ((c2 >> 16) & 0xFF) * frac);
        int g = (int)(((c1 >>  8) & 0xFF) * (1 - frac) + ((c2 >>  8) & 0xFF) * frac);
        int b = (int)((c1         & 0xFF) * (1 - frac) + (c2         & 0xFF) * frac);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    /** Shared body of the three glow-colour resolvers: explicit glow colours if the stack has any, else the
     *  glint's layer-0 colour, else white. {@code wallClock} picks the trim-texture clock over the game clock;
     *  {@code phaseFraction} shifts the point of the colour loop. The glint layer-0 fallback is wall-clock on
     *  every path, so the ring/edge half-step holds regardless of which clock the explicit branch used. */
    private static int resolveGlow(ItemStack stack, boolean wallClock, float phaseFraction) {
        int[] glowColors = CustomGlint.getGlowColors(stack);
        if (glowColors.length > 0) {
            float speed = CustomGlint.getGlowSpeed(stack);
            boolean interpolate = CustomGlint.getGlowInterpolate(stack);
            return wallClock ? computeAnimatedGlowColorGui(glowColors, speed, interpolate)
                             : computeAnimatedGlowColor(glowColors, speed, interpolate, phaseFraction);
        }
        Data glint = CustomGlint.readForRender(stack);
        return glint != null ? computeAnimatedColor(glint, 0, phaseFraction) : 0xFFFFFFFF;
    }

    /** Resolves a glowing item's outline colour: its glow colours (animated) if set, else its glint
     *  layer-0 colour, else white. Shared by the flat-item and special-item glow-outline capture paths. */
    public static int resolveGlowColor(ItemStack stack) {
        return resolveGlow(stack, false, GLOW_RING_PHASE_OFFSET);
    }

    /** Edge/inner-tint colour for a glowing item's trim texture ("white × rgb"). Same resolution as
     *  {@link #resolveGlowColor} but at phase 0, so the tinted edge sits exactly {@link #GLOW_RING_PHASE_OFFSET}
     *  behind the outline ring, a stable half-step (edge red while the ring is blue, and back). Critically it
     *  uses the SAME clock as the ring per branch (game-time for explicit glow colours, wall-clock for the glint
     *  layer-0 fallback), so the half-step never drifts the way a wall-vs-game-clock split would. */
    public static int resolveGlowColorTint(ItemStack stack) {
        return resolveGlow(stack, false, 0.0f);
    }

    /** Wall-clock (GUI) counterpart of {@link #resolveGlowColor}, for the trim TEXTURE tint. Animates the glow
     *  colours on wall-clock so the tinted edge ("white × rgb") desyncs from the game-time glow outline: the
     *  edge and the ring show different colours at once. Auto glow follows glint layer 0 (already wall-clock). */
    public static int resolveGlowColorGui(ItemStack stack) {
        return resolveGlow(stack, true, 0.0f);
    }

    // Glint render-state support (glow outline moved to GlowOutlineRenderer)

    /** Guards re-entrance during glint passes that re-enter the item/model render. Kept as a
     *  recursion guard for the glint paths (e.g. item foil). */
    public static final ThreadLocal<Boolean> IN_OUTLINE = ThreadLocal.withInitial(() -> false);

    /** Reload hooks appended by compat modules; invoked by {@link #clearTextures()} so each
     *  compat can release its own {@code DynamicTexture}s without {@code CustomGlintRenderer}
     *  needing to know about them. */
    public static final List<Runnable> additionalReloadCleanup = new CopyOnWriteArrayList<>();

    // The old stencil/shader glow-outline draw API (doModelOutline / doItemOutline /
    // doGuiItemOutline / doMultiModelOutline / doModelPartsOutline), the silhouette color helpers,
    // the RenderType texture reader, and FullColorOverrideConsumer were removed when the outline
    // was rebuilt as a post-process pass; see GlowOutlineRenderer. Glint rendering (forGlint /
    // forArmorGlint / forHorseArmorGlint / forMountArmorGlint / forEntityGlint) is unaffected.

    private CustomGlintRenderer() { super("", () -> {}, () -> {}); }

    // Reflective so we don't need a compileOnly dep on the shader mod. Resolved once and
    // cached. Consumed by compat outline RTs to decide their shader-pack-safe routing.
    private static volatile boolean SHADER_LOOKUP_DONE = false;
    private static volatile Method SHADER_GET_INSTANCE = null;
    private static volatile Method SHADER_IS_IN_USE = null;

    // The answer for the frame shaderPackFrame, or -1 when it has to be asked again. Asked several times per
    // glinted surface per frame, and each ask is two reflective calls; a pack only switches between frames.
    private static int shaderPackFrame = -1;
    private static boolean shaderPackCached;

    public static boolean isShaderPackActive() {
        if (shaderPackFrame == glintFrame && RenderSystem.isOnRenderThread()) return shaderPackCached;
        boolean active = queryShaderPackActive();
        if (RenderSystem.isOnRenderThread()) {
            shaderPackCached = active;
            shaderPackFrame = glintFrame;
        }
        return active;
    }

    private static boolean queryShaderPackActive() {
        if (!SHADER_LOOKUP_DONE) {
            synchronized (CustomGlintRenderer.class) {
                if (!SHADER_LOOKUP_DONE) {
                    try {
                        // Iris exposes this same API package under NeoForge; do not change it.
                        Class<?> api = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
                        SHADER_GET_INSTANCE = api.getMethod("getInstance");
                        SHADER_IS_IN_USE = api.getMethod("isShaderPackInUse");
                    } catch (Throwable ignored) {
                        SHADER_GET_INSTANCE = null;
                        SHADER_IS_IN_USE = null;
                    }
                    SHADER_LOOKUP_DONE = true;
                }
            }
        }
        if (SHADER_IS_IN_USE == null) return false;
        GlintProfiler.count(Stat.IRIS_CALL);
        try {
            Object inst = SHADER_GET_INSTANCE.invoke(null, NO_ARGS);
            return (Boolean) SHADER_IS_IN_USE.invoke(inst, NO_ARGS);
        } catch (Throwable t) {
            return false;
        }
    }

    /** True while Iris replaces the programs of what is being drawn now: its pipeline's shouldOverrideShaders, the
     *  question Iris's own MixinGameRenderer asks, true for the world pass and false in the GUI and HUD. Every choice
     *  between our program and a pack's (one-pass colours, the tinted design, in-phase chromatic or the post-Iris
     *  capture, the model glint's format) asks this, not isShaderPackActive: with a pack loaded the GUI still draws
     *  our programs, and asking the latter there drew an 8x8 icon screen in 5760 draws a frame against 1.20.1's 724
     *  and sent every chromatic icon to a post-pass overlay drain. 1.20.1's irisShouldOverrideShaders. */
    public static boolean irisOverridesShaders() {
        if (!isShaderPackActive()) return false;
        GlintProfiler.count(Stat.IRIS_CALL);
        return IrisOverride.get();
    }

    // Method handles, not reflection: asked per glint layer per draw.
    private static final class IrisOverride {
        @Nullable private static final MethodHandle MANAGER, PIPELINE, OVERRIDES;
        @Nullable private static final Class<?> SHADER_PIPELINE;

        static {
            MethodHandle manager = null, pipeline = null, overrides = null;
            Class<?> shaderPipeline = null;
            try {
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
                Class<?> pm = Class.forName("net.irisshaders.iris.pipeline.PipelineManager");
                Class<?> wrp = Class.forName("net.irisshaders.iris.pipeline.WorldRenderingPipeline");
                shaderPipeline = Class.forName("net.irisshaders.iris.pipeline.ShaderRenderingPipeline");
                manager = lookup.findStatic(iris, "getPipelineManager", MethodType.methodType(pm))
                        .asType(MethodType.methodType(Object.class));
                pipeline = lookup.findVirtual(pm, "getPipelineNullable", MethodType.methodType(wrp))
                        .asType(MethodType.methodType(Object.class, Object.class));
                overrides = lookup.findVirtual(shaderPipeline, "shouldOverrideShaders", MethodType.methodType(boolean.class))
                        .asType(MethodType.methodType(boolean.class, Object.class));
            } catch (Throwable t) {
                manager = null;
            }
            MANAGER = manager;
            PIPELINE = pipeline;
            OVERRIDES = overrides;
            SHADER_PIPELINE = shaderPipeline;
        }

        // A pipeline that isn't a shader pipeline reads false, as in Iris's own check.
        static boolean get() {
            if (MANAGER == null || PIPELINE == null || OVERRIDES == null || SHADER_PIPELINE == null) return false;
            try {
                Object pm = (Object) MANAGER.invokeExact();
                if (pm == null) return false;
                Object pipe = (Object) PIPELINE.invokeExact(pm);
                return SHADER_PIPELINE.isInstance(pipe) && (boolean) OVERRIDES.invokeExact(pipe);
            } catch (Throwable t) {
                return false;
            }
        }
    }

    // Under a shader pack the first-person hand is not drawn via GameRenderer.renderItemInHand /
    // ItemInHandRenderer.renderHandsWithItems. Iris relocates it into its own HAND_SOLID / HAND_TRANSLUCENT
    // phase inside the gbuffer pass, with a THIRD_PERSON display context. So our renderItemInHand /
    // renderHandsWithItems flags never arm and the held item misroutes to the world outline queue. Iris exposes
    // the current phase; when it is a HAND phase the item being drawn IS the FP held item. Reflective, no dep.
    private static volatile boolean IRIS_PHASE_LOOKUP_DONE = false;
    private static volatile Method IRIS_GET_PIPELINE_MANAGER = null;
    private static volatile Method IRIS_GET_PIPELINE_NULLABLE = null;
    private static volatile Method IRIS_GET_PHASE = null;
    private static volatile Object IRIS_PHASE_HAND_SOLID = null;
    private static volatile Object IRIS_PHASE_HAND_TRANSLUCENT = null;

    /** True while Iris is in its HAND_SOLID / HAND_TRANSLUCENT phase, i.e. drawing the first-person hand item
     *  under a shader pack. False when no shader mod is present / not resolvable / not the hand phase. */
    public static boolean isShaderHandPass() {
        if (!IRIS_PHASE_LOOKUP_DONE) {
            synchronized (CustomGlintRenderer.class) {
                if (!IRIS_PHASE_LOOKUP_DONE) {
                    try {
                        Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
                        IRIS_GET_PIPELINE_MANAGER = iris.getMethod("getPipelineManager");
                        Class<?> pm = Class.forName("net.irisshaders.iris.pipeline.PipelineManager");
                        IRIS_GET_PIPELINE_NULLABLE = pm.getMethod("getPipelineNullable");
                        Class<?> wrp = Class.forName("net.irisshaders.iris.pipeline.WorldRenderingPipeline");
                        IRIS_GET_PHASE = wrp.getMethod("getPhase");
                        Class<?> phase = Class.forName("net.irisshaders.iris.pipeline.WorldRenderingPhase");
                        for (Object c : phase.getEnumConstants()) {
                            String n = ((Enum<?>) c).name();
                            if (n.equals("HAND_SOLID")) IRIS_PHASE_HAND_SOLID = c;
                            else if (n.equals("HAND_TRANSLUCENT")) IRIS_PHASE_HAND_TRANSLUCENT = c;
                        }
                    } catch (Throwable ignored) {
                        IRIS_GET_PIPELINE_MANAGER = null;
                        IRIS_GET_PHASE = null;
                    }
                    IRIS_PHASE_LOOKUP_DONE = true;
                }
            }
        }
        if (IRIS_GET_PIPELINE_MANAGER == null || IRIS_GET_PIPELINE_NULLABLE == null || IRIS_GET_PHASE == null)
            return false;
        GlintProfiler.count(Stat.IRIS_CALL);
        try {
            Object pm = IRIS_GET_PIPELINE_MANAGER.invoke(null, NO_ARGS);
            if (pm == null) return false;
            Object pipe = IRIS_GET_PIPELINE_NULLABLE.invoke(pm, NO_ARGS);
            if (pipe == null) return false;
            Object ph = IRIS_GET_PHASE.invoke(pipe, NO_ARGS);
            return ph == IRIS_PHASE_HAND_SOLID || ph == IRIS_PHASE_HAND_TRANSLUCENT;
        } catch (Throwable t) {
            return false;
        }
    }

    // Under shader mods, every RenderType is mixed in to implement BlendingStateHolder with a
    // TransparencyType field (default GENERAL_TRANSPARENT). The batched FullyBufferedMultiBuffer-
    // Source flushes by TransparencyType in enum order (OPAQUE → OPAQUE_DECAL → GENERAL_TRANSPARENT
    // → DECAL → WATER_MASK → LINES). Items use GENERAL_TRANSPARENT; if our outline RT also sits
    // there, the order between item and outline within the same bucket is undefined → outline can
    // flush before item → depth buffer empty when outline draws → polygon-offset/front-face-cull
    // can't reject the interior → outline reads as a filled silhouette. Tagging the outline RT as
    // LINES (last bucket) forces the shader mod to flush ALL item geometry first, then our outline; depth
    // ordering works in every camera context (1P / 3P / GROUND). Reflective to avoid compileOnly.
    public static void tagAsLateRenderForShaders(RenderType rt) {
        tagForShaders(rt, "LINES");
    }

    // OPAQUE_DECAL counterpart of tagAsLateRenderForShaders. The FullyBufferedMultiBufferSource flushes by
    // TransparencyType in enum order (OPAQUE → OPAQUE_DECAL → GENERAL_TRANSPARENT → DECAL → WATER_MASK → LINES).
    // Tagging a glint OPAQUE_DECAL makes it flush right AFTER opaque geometry but BEFORE the GENERAL_TRANSPARENT
    // pass that draws translucent bases (the slime outer shell). So the glint depth-tests against a buffer
    // holding only stable opaque geometry, never the shell's own Iris-re-sorted translucent depth, which is what
    // made a LINES-tagged shell glint flicker with camera angle and drop out at distance. Reflective, no compileOnly.
    public static void tagAsOpaqueDecalForShaders(RenderType rt) {
        tagForShaders(rt, "OPAQUE_DECAL");
    }

    // WATER_MASK: after every glint (DECAL), before the late LINES bucket. For a type shared by every piece of a
    // kind, like the trim cover. Iris orders each bucket by a graph of what was submitted before what, rebuilt each
    // frame; a shared type in the same bucket as per-piece glint types joins every piece's types into one cycle,
    // and solving that cost 43 ms and 59 MB a frame with a crowd in trimmed armor on 1.20.1.
    public static void tagAfterDecalsForShaders(RenderType rt) {
        tagForShaders(rt, "WATER_MASK");
    }

    private static volatile boolean SHADER_TT_LOOKUP_DONE = false;
    private static volatile Method SHADER_TT_SET = null;
    @SuppressWarnings("rawtypes")
    private static volatile Class<? extends Enum> SHADER_TT_TYPE = null;
    // Weak, so an evicted glint RenderType leaves the set with it rather than staying pinned until reload.
    private static final Set<RenderType> SHADER_TT_TAGGED =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void tagForShaders(RenderType rt, String bucket) {
        if (rt == null) return;
        if (SHADER_TT_TAGGED.contains(rt)) return;
        if (!SHADER_TT_LOOKUP_DONE) {
            synchronized (CustomGlintRenderer.class) {
                if (!SHADER_TT_LOOKUP_DONE) {
                    try {
                        Class<?> ttCls = Class.forName("net.irisshaders.batchedentityrendering.impl.TransparencyType");
                        Class<?> bshCls = Class.forName("net.irisshaders.batchedentityrendering.impl.BlendingStateHolder");
                        SHADER_TT_SET = bshCls.getMethod("setTransparencyType", ttCls);
                        SHADER_TT_TYPE = (Class<? extends Enum>) ttCls;
                    } catch (Throwable ignored) {
                        SHADER_TT_SET = null;
                        SHADER_TT_TYPE = null;
                    }
                    SHADER_TT_LOOKUP_DONE = true;
                }
            }
        }
        if (SHADER_TT_SET != null && SHADER_TT_TYPE != null) {
            GlintProfiler.count(Stat.IRIS_CALL);
            try { SHADER_TT_SET.invoke(rt, Enum.valueOf(SHADER_TT_TYPE, bucket)); } catch (Throwable ignored) {}
        }
        SHADER_TT_TAGGED.add(rt);
    }

    // A BufferSource asks the shader mod whether to widen a builder it makes: 1.8.14's MixinBufferSource sets
    // ImmediateState.skipExtension from isRenderingLevel around the constructor, and with a pack rendering the level
    // every NEW_ENTITY builder gets the pack's entity format (a tangent, a mid-texture coordinate and an entity id a
    // vertex), filled by a hook on each vertex. A builder of ours that no pack program draws has no use for them and
    // can't take a block of plain vertices while it has them. Turning the field off for the builders made until
    // endPlainBuilders keeps them plain; the same mixin then draws them without the extended format. Returns what to
    // hand endPlainBuilders. Does nothing with no pack active.
    @Nullable private static Field irisRenderingLevel;
    private static boolean irisRenderingLevelLooked;

    public static boolean beginPlainBuilders() {
        if (!isShaderPackActive()) return false;
        if (!irisRenderingLevelLooked) {
            irisRenderingLevelLooked = true;
            try {
                irisRenderingLevel = Class.forName("net.irisshaders.iris.vertices.ImmediateState").getField("isRenderingLevel");
            } catch (Throwable t) {
                LOGGER.warn("[{}/CustomGlint] ImmediateState.isRenderingLevel not found, glow masks keep the pack's vertex format", MOD_ID, t);
            }
        }
        if (irisRenderingLevel == null) return false;
        try {
            boolean was = irisRenderingLevel.getBoolean(null);
            if (was) irisRenderingLevel.setBoolean(null, false);
            return was;
        } catch (IllegalAccessException e) {
            return false;
        }
    }

    public static void endPlainBuilders(boolean wasRenderingLevel) {
        if (!wasRenderingLevel || irisRenderingLevel == null) return;
        try {
            irisRenderingLevel.setBoolean(null, true);
        } catch (IllegalAccessException ignored) {
            // read the same field a moment ago
        }
    }

    // The shader mod's shadow pass re-invokes the full entity/item render pipeline to populate the
    // shadowmap. If we run our outline path during shadows, two things go wrong:
    //   1) The shadow pass writes into a separate framebuffer with its own format constraints,
    //      and getBuffer() returns a buffer with a different vertex format than we expect →
    //      "Not filled all elements of the vertex" crash on endVertex.
    //   2) Even if it didn't crash, outline geometry has no business depth-writing into the
    //      shadowmap; it would just produce wrong shadows for the outline shell.
    // Skip the whole outline path when shadows are being rendered. Reflective lookup so we
    // don't need a compileOnly dep.
    // Method.invoke takes varargs: a call with no arguments builds an empty array each time, and these run per
    // object per frame (iris.reflectiveCall, 79 a frame in a world scene; JFR, isInShadowPass).
    private static final Object[] NO_ARGS = new Object[0];

    private static volatile boolean SHADOW_LOOKUP_DONE = false;
    private static volatile Method SHADOW_IS_RENDERING = null;

    public static boolean isInShadowPass() {
        if (!SHADOW_LOOKUP_DONE) {
            synchronized (CustomGlintRenderer.class) {
                if (!SHADOW_LOOKUP_DONE) {
                    try {
                        Class<?> cls = Class.forName("net.irisshaders.iris.shadows.ShadowRenderingState");
                        SHADOW_IS_RENDERING = cls.getMethod("areShadowsCurrentlyBeingRendered");
                    } catch (Throwable ignored) {
                        SHADOW_IS_RENDERING = null;
                    }
                    SHADOW_LOOKUP_DONE = true;
                }
            }
        }
        if (SHADOW_IS_RENDERING == null) return false;
        GlintProfiler.count(Stat.IRIS_CALL);
        try {
            return (Boolean) SHADOW_IS_RENDERING.invoke(null, NO_ARGS);
        } catch (Throwable t) {
            return false;
        }
    }

    // Worn pieces a compat module glints and rings itself, by teeing the mod's own draw (GeckoLib armor,
    // Mekanism's special armor). The vanilla armor layer still runs for them, and its re-render of the piece
    // would glint it again: through GeckoLib it ran the whole Geo render a second time, which the tee caught
    // too, so the layers were written three times; on Mekanism it glinted the plain armor model, which no
    // Mekanism piece is drawn with.
    private static final List<Predicate<ItemStack>> GLINTED_ELSEWHERE = new CopyOnWriteArrayList<>();

    // While test holds, the vanilla armor layer leaves the piece's glint, trim cover and glow ring to whoever
    // draws it. Asked once per piece per frame, on the render thread.
    public static void addArmorGlintedElsewhere(Predicate<ItemStack> test) {
        GLINTED_ELSEWHERE.add(test);
    }

    public static boolean armorGlintedElsewhere(ItemStack stack) {
        for (int i = 0; i < GLINTED_ELSEWHERE.size(); i++) if (GLINTED_ELSEWHERE.get(i).test(stack)) return true;
        return false;
    }

    // What /glintprofile reports at the end of each scenario: every cache and buffer pool this class keeps.
    static {
        GlintProfiler.gauge("rt.item", BY_GLINT_ITEM::size);
        GlintProfiler.gauge("rt.armor", BY_ARMOR_GLINT::size);
        GlintProfiler.gauge("rt.entity", BY_HORSE_ARMOR_GLINT::size);
        GlintProfiler.gauge("rt.mount", BY_MOUNT_ARMOR_GLINT::size);
        GlintProfiler.gauge("rt.trim", () -> BY_TRIM_GLINT.size() + BY_ITEM_TRIM_GLINT.size());
        GlintProfiler.gauge("rt.chromatic", BY_CHROMATIC::size);
        GlintProfiler.gauge("rt.overlay", () -> BY_CHROMATIC_OVERLAY.size() + BY_GLINT_OVERLAY.size());
        GlintProfiler.gauge("buffer.ownTypes", OWN::size);
        GlintProfiler.gauge("buffer.mainFixed", () -> fixedBufferRegistry == null ? -1 : fixedBufferRegistry.size());
        GlintProfiler.gauge("buffer.guiFixed", GUI_GLINT_FIXED::size);
        GlintProfiler.gauge("buffer.adoptedSources", ADOPTED::size);
        GlintProfiler.gauge("texture.designs", TEXTURE_CACHE::size);
        GlintProfiler.gauge("texture.palettes", PALETTE_CACHE::size);
        GlintProfiler.gauge("texture.guiAtlasCells", GUI_DESIGN_CELLS::size);
    }
}
