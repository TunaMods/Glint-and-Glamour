package net.tunamods.customglint.common.client;

import com.google.common.collect.MapMaker;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.shaders.BlendMode;
import com.mojang.blaze3d.shaders.Uniform;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.Sheets;
import net.minecraftforge.client.event.RegisterShadersEvent;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.CustomGlint.Data;
import net.tunamods.customglint.common.CustomGlint.Layer;
import net.tunamods.customglint.common.GlintProfiler;
import org.joml.Matrix4f;
import com.mojang.blaze3d.platform.GlStateManager;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.lang.ref.Cleaner;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static net.tunamods.customglint.CustomGlintMod.MOD_ID;

/**
 * Client-only, split from {@link CustomGlint} so the data API loads on a dedicated server. Reflective handles and
 * their one-shot flags are UPPER_SNAKE: written once, read-only after.
 */
public final class CustomGlintRenderer extends RenderStateShard {

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Map<ResourceLocation, ResourceLocation> textureCache = new HashMap<>();

    private static final ResourceLocation NO_TEXTURE = CustomGlint.res("glint/missing");

    @Nullable
    public static ResourceLocation getTexture(ResourceLocation design) {
        ResourceLocation cached = textureCache.get(design);
        if (cached == null) {
            cached = generateTexture(design);
            if (cached == null) cached = NO_TEXTURE;
            textureCache.put(design, cached);
        }
        return cached == NO_TEXTURE ? null : cached;
    }

    public static void clearTextures() {
        Minecraft mc = Minecraft.getInstance();
        for (ResourceLocation loc : textureCache.values())
            if (loc != NO_TEXTURE) mc.getTextureManager().release(loc);
        textureCache.clear();
        dropsColorProbed = false;
        for (Runnable r : additionalReloadCleanup) {
            try { r.run(); } catch (Throwable t) {
                LOGGER.warn("[{}/CustomGlint] additional reload cleanup threw", MOD_ID, t);
            }
        }
        for (GlintRT g : BY_GLINT.values())             unregisterFixedBuffer(g.rt());
        for (GlintRT g : BY_ARMOR_GLINT.values())       unregisterFixedBuffer(g.rt());
        for (GlintRT g : BY_TRIM_GLINT.values())        unregisterFixedBuffer(g.rt());
        for (GlintRT g : BY_ITEM_TRIM_GLINT.values())   unregisterFixedBuffer(g.rt());
        for (GlintRT g : BY_HORSE_ARMOR_GLINT.values()) unregisterFixedBuffer(g.rt());
        for (GlintRT g : BY_MOUNT_ARMOR_GLINT.values()) unregisterFixedBuffer(g.rt());
        for (RenderType rt : BY_MOUNT_ARMOR_MASK.values())  unregisterFixedBuffer(rt);
        for (ChromaRT c : BY_CHROMATIC.values()) {
            unregisterFixedBuffer(c.rt);
            c.releasePalette();
        }
        BY_GLINT.clear();
        BY_ARMOR_GLINT.clear();
        BY_TRIM_GLINT.clear();
        BY_ITEM_TRIM_GLINT.clear();
        BY_HORSE_ARMOR_GLINT.clear();
        BY_MOUNT_ARMOR_GLINT.clear();
        BY_MOUNT_ARMOR_MASK.clear();
        BY_CHROMATIC.clear();
        // Drop tagged-RT references too, else each reload orphans the previous generation of compat
        // (EK decoration) RenderTypes here even after their own caches are evicted. They'd never GC.
        SHADER_TT_TAGGED.clear();
        for (Tinted t : TINTED.values()) releaseTinted(t);
        TINTED.clear();
        grayPixels.clear();
        ChromaticTextureBaker.release();
        if (whiteTex != null) { mc.getTextureManager().release(whiteTex); whiteTex = null; }
    }

    private static ResourceLocation generateTexture(ResourceLocation design) {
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

        int w = source.getWidth(), h = source.getHeight();
        NativeImage gray = new NativeImage(w, h, false);
        // The texels are kept as well as uploaded: the pre-tinted shader-pack path (see TINTED) rebuilds its
        // coloured copies from these, and re-reading the PNG per colour per frame would be IO per draw.
        int[] texels = new int[w * h];
        long lumSum = 0;
        try {
            for (int y = 0, i = 0; y < h; y++) {
                for (int x = 0; x < w; x++, i++) {
                    // NativeImage pixel format is ABGR stored as int: (A<<24)|(B<<16)|(G<<8)|R
                    int pixel = source.getPixelRGBA(x, y);
                    int r =  pixel        & 0xFF;
                    int g = (pixel >>  8) & 0xFF;
                    int b = (pixel >> 16) & 0xFF;
                    int a = (pixel >> 24) & 0xFF;
                    int lum = (r + g + b) / 3;
                    texels[i] = (a << 24) | (lum << 16) | (lum << 8) | lum;
                    gray.setPixelRGBA(x, y, texels[i]);
                    lumSum += (long) lum * a;
                }
            }
        } catch (RuntimeException e) {
            gray.close(); // native memory nothing else would free
            throw e;
        } finally {
            source.close();
        }
        // long divisor: a 256x256 data-pack design overflows this product in int arithmetic.
        float mean = lumSum / (float) ((long) w * h * 255 * 255);
        grayPixels.put(design, new Gray(texels, w, h, envelopeDim(mean)));

        String safePath = design.getNamespace() + "/" + design.getPath().replace('/', '_').replace('.', '_');
        ResourceLocation loc = CustomGlint.res("glint/" + safePath);
        DynamicTexture dt = new DynamicTexture(gray);
        mc.getTextureManager().register(loc, dt);
        configureGlintSampler(dt);
        return loc;
    }

    // REPEAT so patternScale > 1 tiles, NEAREST because the designs are calibrated against it. The tinted copies
    // must match, or they'd filter differently under a shader pack only.
    private static void configureGlintSampler(DynamicTexture tex) {
        tex.bind();
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
    }

    // A texture glint is the greyscale design in Sampler0 times the layer's colour in ColorModulator. Under a
    // pack, Iris hands the draw to the pack's own gbuffers_armor_glint. Complementary and BSL multiply by
    // gl_Color, which Iris feeds from ColorModulator. Photon's armor_glint samples gtexture and nothing else, so
    // the colour is dropped and every glint renders greyscale. Vanilla's glint carries no colour, so expect other
    // packs to leave gl_Color out too.
    //
    // Every pack reads the texture. So under a pack that drops the colour, bind a design that is already tinted and
    // leave ColorModulator white: tinted * white == greyscale * colour. A pack that reads gl_Color keeps the greyscale
    // design and gets the colour, envelopeDim's brightness scale included, through ColorModulator, the same product
    // without a re-tint and upload every frame a sequential layer's colour moves. Tinting for every pack put
    // Complementary on that path: on 1.21.1, 23-37 uploads a frame in the world glint scenes and 33 of 41
    // render-thread samples inside its glint draws.
    //
    // Gated on irisShouldOverrideShaders(), the same question resolveGlintShader() asks: in the GUI/HUD our own
    // program reads ColorModulator fine, and the cache stays down to what is on screen in the world rather than
    // every stack in an open chest.

    private record Gray(int[] px, int w, int h, float dim) {}

    // Mean luminance of vanilla's enchanted_glint_item.png (1.20.1 asset, peak 0.66). Packs that treat glint as
    // emissive and amplify it are calibrated against this texture.
    //
    // Our designs run above it (solid.png mean 1.00, grid 0.63, crosshatch 0.54, a dozen more with peaks at 1.0),
    // so a pack tuned for vanilla gets up to 3x the energy it expects and blows the item out to a solid slab.
    // Under a pack each design is scaled until its mean lands inside vanilla's envelope, which also covers packs
    // nobody here has tested.
    //
    // Deliberately measured against a vanilla asset rather than keyed on Iris.getCurrentPackName(): a table of
    // per-pack scalars was tried first and is not maintainable. Every new pack is a new entry, and the two
    // eyeballed numbers it held (0.6) turned out to be this envelope anyway. Don't reintroduce one.
    private static final float VANILLA_GLINT_MEAN = 0.36f;

    // Under-pack brightness for a design of this mean energy: enough to bring it into vanilla's envelope,
    // never more than 1.0. The clamp matters as much as the scale: sparse designs (sparkle at 0.05, ember at
    // 0.01) already sit far below vanilla, and scaling those up would blow a few scattered specks into
    // something the design never meant to be.
    private static float envelopeDim(float mean) {
        if (mean <= 0.0f) return 1.0f;
        return Math.min(1.0f, VANILLA_GLINT_MEAN / mean);
    }

    // Photon reads the glint texture through a raw power law (program/gbuffers_armor_glint.fsh):
    //     frag_color.rgb = (srgb_eotf_inv(armor_glint) * rec709_to_working_color) * ENCHANTMENT_GLINT_BRIGHTNESS;
    // srgb_eotf_inv is near enough pow(x, 2.2), so a design dimmed to D by envelopeDim reaches the screen at
    // D^2.2. solid (D = 0.36) lands at 0.099 against vanilla's brightest texel at 0.40 and reads as no glint,
    // while sparse designs clamped to D = 1.0 stay vivid. pow(D, 1/2.2) here lands the design at D, the scale
    // every other pack applies.
    //
    // VANILLA_GLINT_MEAN's note bans a table of eyeballed per-pack scalars. This is one gate with an exponent
    // read out of the pack's own source. Don't grow it into a table: first check that another pack really
    // linearises without undoing it. BSL looks like it qualifies and doesn't, because ALPHA_BLEND == 0 follows
    // its pow(2.2) with a sqrt for a net pow(1.1).
    private static final double PHOTON_GLINT_GAMMA = 2.2;

    private static float packCorrectedDim(float dim) {
        if (dim >= 1.0f) return dim; // an unscaled design survives any transfer function unchanged
        if (!packAppliesGlintGamma()) return dim;
        return (float) Math.pow(dim, 1.0 / PHOTON_GLINT_GAMMA);
    }

    private static volatile String gammaPackName;
    private static volatile boolean gammaPackVerdict;

    private static boolean packAppliesGlintGamma() {
        String name = currentPackName();
        if (name == null) return false;
        if (!name.equals(gammaPackName)) {
            gammaPackName = name;
            gammaPackVerdict = name.toLowerCase(Locale.ROOT).contains("photon");
        }
        return gammaPackVerdict;
    }

    private static final Map<ResourceLocation, Gray> grayPixels = new HashMap<>();

    private static final class Tinted {
        final ResourceLocation loc;
        final DynamicTexture tex;
        int lastColor = -1; // packed premultiplied colour last uploaded; -1 = nothing uploaded yet
        int frame;          // glintFrame it was last bound in
        Tinted(ResourceLocation loc, DynamicTexture tex) { this.loc = loc; this.tex = tex; }
    }

    // One tinted design per glint RenderType key, LRU-capped like the RT caches; eviction frees the texture.
    // Never evicts one in the frame's working set (usedRecently): a scene drawing more configs than the cap
    // evicted textures it was still drawing with and rebuilt them the same frame, a new texture, re-tint and
    // upload per config per frame. trimTinted brings it back once the working set shrinks.
    private static final int TINT_CACHE_CAP = 256;
    private static int tintSerial;
    private static final Map<String, Tinted> TINTED = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Tinted> eldest) {
            if (size() <= TINT_CACHE_CAP || usedRecently(eldest.getValue().frame)) return false;
            releaseTinted(eldest.getValue());
            return true;
        }
    };

    private static void trimTinted() {
        for (var it = TINTED.values().iterator(); TINTED.size() > TINT_CACHE_CAP && it.hasNext(); ) {
            Tinted t = it.next();
            if (usedRecently(t.frame)) continue;
            releaseTinted(t);
            it.remove();
        }
    }

    private static void releaseTinted(Tinted t) {
        Minecraft.getInstance().getTextureManager().release(t.loc);
        t.tex.close();
    }

    // For an evicted glint RenderType, so its tinted design goes with it rather than waiting out TINTED's own LRU.
    private static void releaseTint(String key) {
        Tinted t = TINTED.remove(key);
        if (t != null) releaseTinted(t);
    }

    private static int to255(float v) {
        int i = (int) (v * 255.0f + 0.5f);
        return i < 0 ? 0 : Math.min(i, 255);
    }

    public static void bindGlintTexture(String key, ResourceLocation design, float[] holder, float boost) {
        float r = Math.min(1.0f, holder[0] * boost);
        float g = Math.min(1.0f, holder[1] * boost);
        float b = Math.min(1.0f, holder[2] * boost);
        if (irisShouldOverrideShaders()) {
            if (packDropsGlintColor()) {
                ResourceLocation tinted = getTintedTexture(key, design, r, g, b, holder[3]);
                if (tinted != null) {
                    RenderSystem.setShaderTexture(0, tinted);
                    RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
                    return;
                }
            } else {
                // what getTintedTexture folds into the texels
                Gray src = grayPixels.get(design);
                float dim = src != null ? packCorrectedDim(src.dim()) : 1.0f;
                r *= dim;
                g *= dim;
                b *= dim;
            }
        }
        RenderSystem.setShaderTexture(0, getTexture(design));
        RenderSystem.setShaderColor(r, g, b, holder[3]);
    }

    // Pack name the verdict belongs to; a different name probes again. probed separates "not asked" from a null name.
    private static String dropsColorPack;
    private static boolean dropsColorProbed, dropsColorVerdict;

    // Whether the active pack's glint program drops ColorModulator. Read from the program source; when that can't be
    // reached, Photon by name, the one pack known to drop it.
    private static boolean packDropsGlintColor() {
        String pack = currentPackName();
        if (!dropsColorProbed || !Objects.equals(pack, dropsColorPack)) {
            dropsColorPack = pack;
            dropsColorProbed = true;
            Boolean sniffed = IrisBridge.glintProgramIgnoresColor();
            dropsColorVerdict = sniffed != null ? sniffed
                    : pack != null && pack.toLowerCase(Locale.ROOT).contains("photon");
        }
        return dropsColorVerdict;
    }

    public static void bindGlintTexture(String key, ResourceLocation design, float[] holder) {
        bindGlintTexture(key, design, holder, 1.0f);
    }

    /**
     * The design tinted by this colour, re-uploading only when the colour actually moves: a static or
     * simultaneous layer pays one upload and then nothing, a sequential one pays a 64x64 multiply per frame.
     * Null if the design never generated, which sends the caller back to the greyscale path.
     *
     * <p>The colour is scaled by the design's {@link #envelopeDim} on the way in, so a full-coverage design
     * reaches the pack's glint program carrying no more energy than vanilla's would. It rides the multiply the
     * tint already does, and scaling here rather than at the call site keeps it off the off-pack path.
     *
     * <p>Unlike the chromatic bake this is safe to call mid-pass, which is where every {@code setupRenderState}
     * runs: it uploads to a texture and never touches an FBO, so there is no framebuffer binding to lose (see
     * the note on {@link ChromaticTextureBaker#textureId}).
     */
    private static ResourceLocation getTintedTexture(String key, ResourceLocation design,
                                                     float r, float g, float b, float a) {
        Gray src = grayPixels.get(design);
        if (src == null) return null;
        float dim = packCorrectedDim(src.dim());
        int packed = (to255(a) << 24) | (to255(r * dim) << 16) | (to255(g * dim) << 8) | to255(b * dim);
        Tinted t = TINTED.get(key);
        if (t != null) t.frame = glintFrame;
        if (t != null && t.lastColor == packed) return t.loc;
        if (t == null) {
            DynamicTexture dt = new DynamicTexture(new NativeImage(src.w(), src.h(), false));
            ResourceLocation loc = CustomGlint.res("glint_tinted/" + Integer.toHexString(tintSerial++));
            Minecraft.getInstance().getTextureManager().register(loc, dt);
            configureGlintSampler(dt);
            t = new Tinted(loc, dt);
            t.frame = glintFrame;
            TINTED.put(key, t); // access-ordered: the new entry is newest, so an eviction here never hits it
        }
        long started = GlintProfiler.begin();
        int tr = (packed >> 16) & 0xFF, tg = (packed >> 8) & 0xFF, tb = packed & 0xFF, ta = (packed >>> 24) & 0xFF;
        int[] px = src.px();
        int n = src.w() * src.h();
        IntBuffer out = tintScratch(n);
        for (int i = 0; i < n; i++) {
            int p = px[i];
            int lum = p & 0xFF;         // greyscale, so R == G == B here; read whichever
            int pa = (p >>> 24) & 0xFF;
            // ABGR, matching generateTexture's packing. (v*c + 127)/255 is the rounded 8-bit product.
            out.put(i, (((pa  * ta + 127) / 255) << 24)
                     | (((lum * tb + 127) / 255) << 16)
                     | (((lum * tg + 127) / 255) <<  8)
                     |  ((lum * tr + 127) / 255));
        }
        // Straight from our own buffer rather than through the texture's NativeImage, whose setPixelRGBA checks
        // format, bounds and allocation per texel: a data pack's 256x256 design tinted per frame is 65k of those.
        t.tex.bind();
        GlStateManager._pixelStore(GL11.GL_UNPACK_ROW_LENGTH, 0);
        GlStateManager._pixelStore(GL11.GL_UNPACK_SKIP_ROWS, 0);
        GlStateManager._pixelStore(GL11.GL_UNPACK_SKIP_PIXELS, 0);
        GlStateManager._pixelStore(GL11.GL_UNPACK_ALIGNMENT, 4);
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, src.w(), src.h(), GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, out);
        t.lastColor = packed;
        GlintProfiler.end(GlintProfiler.Stat.TINT_UPLOAD, started);
        return t.loc;
    }

    // Render thread only.
    private static IntBuffer tintScratch;

    private static IntBuffer tintScratch(int texels) {
        if (tintScratch == null || tintScratch.capacity() < texels) {
            tintScratch = ByteBuffer.allocateDirect(texels * 4).order(ByteOrder.nativeOrder()).asIntBuffer();
        }
        tintScratch.clear().limit(texels);
        return tintScratch;
    }

    // Set by RenderBuffersMixin; null until then.
    public static SortedMap<RenderType, BufferBuilder> fixedBufferRegistry;
    // The stack ItemRenderer.render is drawing, kept for mods that read it. This mod reads
    // currentItem(): everything here runs on the render thread, and a plain field costs nothing per
    // item where a ThreadLocal costs a lookup on every foil-buffer call.
    public static final ThreadLocal<ItemStack> CURRENT_ITEM_STACK = new ThreadLocal<>();
    public static final ThreadLocal<float[]> COLOR_BUF = ThreadLocal.withInitial(() -> new float[4]);

    // The item being rendered and whether its model is a flat baked one, with whatever an outer render was
    // drawing kept underneath. A special renderer that draws another item inside its own render (a backpack
    // showing what it holds, a display item) gets its own stack back when the inner render returns, where
    // clearing on RETURN left the outer item with no glint for the rest of its draw.
    private static final int ITEM_NEST_MAX = 16;
    private static final ItemStack[] OUTER_ITEMS = new ItemStack[ITEM_NEST_MAX];
    private static final boolean[] OUTER_FLAT = new boolean[ITEM_NEST_MAX];
    private static int itemDepth;
    private static ItemStack currentItem;
    private static boolean currentItemFlat;

    // flat is false for a special or 3D BEWLR model.
    public static void pushItem(ItemStack stack, boolean flat) {
        if (itemDepth < ITEM_NEST_MAX) {
            OUTER_ITEMS[itemDepth] = currentItem;
            OUTER_FLAT[itemDepth] = currentItemFlat;
        }
        itemDepth++;
        currentItem = stack;
        currentItemFlat = flat;
        CURRENT_ITEM_STACK.set(stack);
    }

    public static void popItem() {
        if (itemDepth == 0) return; // the frame-start reset already cleared a render that threw past its RETURN
        itemDepth--;
        if (itemDepth < ITEM_NEST_MAX) {
            currentItem = OUTER_ITEMS[itemDepth];
            currentItemFlat = OUTER_FLAT[itemDepth];
            OUTER_ITEMS[itemDepth] = null;
        } else {
            currentItem = null;
            currentItemFlat = false;
        }
        CURRENT_ITEM_STACK.set(currentItem);
    }

    @Nullable
    public static ItemStack currentItem() { return currentItem; }

    // Only flat baked-quad items go through Embeddium's bulk quad encoder, which decides their glint path under
    // a pack.
    public static boolean currentItemFlat() { return currentItemFlat; }

    // A worn piece another mod draws with its own renderer (Mekanism's special armor, Artifacts), from that
    // renderer's HEAD to its RETURN. Those draw through entity_* RenderTypes, so without this the body glint
    // wrapper took each piece for more of the body and spread the wearer's glint over it too: once per piece
    // per layer, which no vanilla armor piece gets, and 20 MB a frame for twelve MekaSuits.
    private static int wornPieceDepth;

    public static void beginWornPiece() { wornPieceDepth++; }

    public static void endWornPiece() { if (wornPieceDepth > 0) wornPieceDepth--; }

    public static boolean drawingWornPiece() { return wornPieceDepth > 0; }

    // A render that threw (JEI and EMI catch those and carry on) never reached its RETURN. Without this the
    // stack it left behind would hide entity glints and lend its glint to bare foil-buffer calls from then on.
    private static void resetItemContext() {
        wornPieceDepth = 0;
        if (itemDepth == 0 && currentItem == null) return;
        Arrays.fill(OUTER_ITEMS, null);
        itemDepth = 0;
        currentItem = null;
        currentItemFlat = false;
        CURRENT_ITEM_STACK.set(null);
    }

    public static void fillPremul(float[] buf, int argb) {
        float a = ((argb >> 24) & 0xFF) / 255.0f;
        buf[0] = ((argb >> 16) & 0xFF) / 255.0f * a;
        buf[1] = ((argb >>  8) & 0xFF) / 255.0f * a;
        buf[2] = ( argb        & 0xFF) / 255.0f * a;
        buf[3] = 1.0f;
    }

    /** One texture-glint RenderType with what goes with it: {@code holder} is the float[4] color its texture
     *  shard reads when the RenderType draws, {@code tintKey} the TINTED entry that shard binds under a shader
     *  pack. Public so a compat module can build and cache its own through {@link #buildModelGlint} and
     *  {@link #boundedGlintCache} and get the same eviction, tint release and idle sweep as the built-in ones. */
    public static final class GlintRT {
        private final RenderType rt;
        private final float[] holder;
        private final String tintKey;
        private int frame;
        GlintRT(RenderType rt, float[] holder, String tintKey) {
            this.rt = rt; this.holder = holder; this.tintKey = tintKey; this.frame = glintFrame;
        }
        public RenderType rt() { return rt; }
        float[] holder() { return holder; }
        // Call it every time the type is handed out: it sets this frame's colour and keeps the builder.
        public RenderType use(float[] frameColor) {
            frame = glintFrame;
            useFixedBuffer(rt);
            System.arraycopy(frameColor, 0, holder, 0, 4);
            return rt;
        }
    }

    private static int glintFrame;

    // Called at the start of every rendered frame, before anything draws, so no builder is mid-batch.
    public static void beginGlintFrame() {
        glintFrame++;
        StartedFixedBuffers.beginFrame();
        CustomGlint.beginRenderFrame();
        resetItemContext();
        trimTinted();
        for (Runnable r : additionalFrameStart) r.run();
        if ((glintFrame & (IDLE_SWEEP_INTERVAL - 1)) == 0) sweepIdleFixedBuffers();
    }

    public static int glintFrame() { return glintFrame; }

    // True for a cache entry stamped this frame or the one before: the frame's working set. The capped caches
    // here evict none of those. Guarding this frame alone was not enough once a cache ran past its cap: entries
    // are used in the same order every frame, so at any insert the eldest is one last frame drew and this frame
    // hasn't reached yet. Evicting it brought it back as a fresh insert further on, which evicted the next, and
    // so on through the whole cache every frame (288 tinted designs rebuilt and re-uploaded a frame with 24
    // glinted mobs under a pack). With the previous frame guarded too, a cache grows to its working set and
    // only drops what has gone unused for two frames.
    public static boolean usedRecently(int frame) {
        return frame >= glintFrame - 1;
    }

    // A value key rather than a String, since the factories look one up per layer per color every frame: hashing
    // this is one Layer.hashCode, and comparing it is an identity check on the layer readCached hands back.
    // variant holds each surface's own switches (item or 3D, late, primitive mode).
    //
    // Mutable so a lookup can use LOOKUP_KEY instead of a new key: the factories are asked thousands of times a frame
    // with many trimmed, glinted mobs, about 100 KB a frame of keys (JFR). Only a copy ever goes into a map, and a
    // key in a map is never changed.
    private static final class GlintKey {
        int variant, layerIdx, colorIdx;
        Layer layer;

        GlintKey set(int variant, Layer layer, int layerIdx, int colorIdx) {
            this.variant = variant;
            this.layer = layer;
            this.layerIdx = layerIdx;
            this.colorIdx = colorIdx;
            return this;
        }

        GlintKey copy() {
            return new GlintKey().set(variant, layer, layerIdx, colorIdx);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof GlintKey k && variant == k.variant && layerIdx == k.layerIdx && colorIdx == k.colorIdx
                    && Objects.equals(layer, k.layer);
        }

        @Override
        public int hashCode() {
            return ((variant * 31 + Objects.hashCode(layer)) * 31 + layerIdx) * 31 + colorIdx;
        }
    }

    // Render thread only, like every glint walk
    private static final GlintKey LOOKUP_KEY = new GlintKey();

    // Capped because every distinct palette (varied mobs, /glint entity spam) would otherwise keep a RenderType and
    // a native BufferBuilder for the whole session. Access-ordered LRU; eviction recycles the builder.
    //
    // Never evicts an entry handed out this frame: its vertices are still in that builder waiting for the batch
    // flush, and recycling drops them. Nor one the last frame drew, or a cache past its cap rebuilds its whole
    // working set every frame (see usedRecently). The cache grows to that working set instead.
    private static final int GLINT_CACHE_CAP = 256;

    private static final Map<GlintKey, GlintRT> BY_GLINT              = boundedGlintCache();
    private static final Map<GlintKey, GlintRT> BY_ARMOR_GLINT        = boundedGlintCache();
    private static final Map<GlintKey, GlintRT> BY_HORSE_ARMOR_GLINT  = boundedGlintCache();
    private static final Map<GlintKey, GlintRT> BY_MOUNT_ARMOR_GLINT  = boundedGlintCache();
    private static final Map<ResourceLocation, RenderType> BY_MOUNT_ARMOR_MASK = boundedTypeCache(GLINT_CACHE_CAP);

    public static <K> Map<K, GlintRT> boundedGlintCache() {
        return new LinkedHashMap<>(16, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<K, GlintRT> eldest) {
                if (size() <= GLINT_CACHE_CAP || usedRecently(eldest.getValue().frame)) return false;
                unregisterFixedBuffer(eldest.getValue().rt());
                releaseTint(eldest.getValue().tintKey);
                return true;
            }
        };
    }

    private interface GlintBuilder {
        GlintRT build(Layer layer, int layerIdx, int colorIdx, int variant);
    }

    @Nullable
    private static RenderType textureGlint(Map<GlintKey, GlintRT> cache, int variant, GlintBuilder builder,
                                           Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        Layer layer = glint.layers()[layerIdx];
        int ci = passColorIdx(layer, colorIdx);
        if (ci == SKIP_PASS) return null;
        // layerIdx is in the key so two equal layers at different indices get two RenderTypes. One RenderType twice
        // in applyGlint's VertexMultiConsumer is the "Duplicate delegates" crash under Embeddium.
        GlintRT g = cache.get(LOOKUP_KEY.set(variant, layer, layerIdx, ci));
        if (g == null) {
            if (getTexture(layer.design()) == null) return null;
            GlintKey key = LOOKUP_KEY.copy(); // before building, which could look up a glint of its own
            g = builder.build(layer, layerIdx, ci, variant);
            cache.put(key, g);
        }
        return g.use(frameColor);
    }

    /** The pair of factories for one kind of surface: its texture glint and its chromatic glint. Either may
     *  return null for a layer it can't draw, and that layer is skipped. */
    public interface GlintSurface {
        @Nullable RenderType texture(Data glint, int layerIdx, float[] color, int colorIdx);
        @Nullable RenderType chromatic(Data glint, int layerIdx);
    }

    private static GlintSurface surface(TextureFactory texture, ChromaticFactory chromatic) {
        return new GlintSurface() {
            @Override public RenderType texture(Data glint, int layerIdx, float[] color, int colorIdx) {
                return texture.make(glint, layerIdx, color, colorIdx);
            }
            @Override public RenderType chromatic(Data glint, int layerIdx) {
                return chromatic.make(glint, layerIdx);
            }
        };
    }

    private interface TextureFactory { RenderType make(Data glint, int layerIdx, float[] color, int colorIdx); }
    private interface ChromaticFactory { RenderType make(Data glint, int layerIdx); }

    // 8x atlas-calibrated scale
    public static final GlintSurface ITEM_FLAT = surface(
            (g, l, c, i) -> forGlint(g, l, c, true, i), (g, l) -> forChromaticGlint(g, l, true));
    // trident, shield, modded BEWLRs
    public static final GlintSurface ITEM_MODEL = surface(
            (g, l, c, i) -> forGlint(g, l, c, false, i), (g, l) -> forChromaticGlint(g, l, false));
    // armorCutoutNoCull
    public static final GlintSurface ARMOR = surface(
            CustomGlintRenderer::forArmorGlint, CustomGlintRenderer::forChromaticArmorGlint);
    // the texels of a vanilla armor trim (see forTrimCover)
    public static final GlintSurface TRIM = surface(
            CustomGlintRenderer::forTrimGlint, CustomGlintRenderer::forChromaticTrimGlint);
    // the trim layer of a trimmed armor item's icon (see forItemTrimCover)
    public static final GlintSurface ITEM_TRIM = surface(
            CustomGlintRenderer::forItemTrimGlint, CustomGlintRenderer::forChromaticItemTrimGlint);
    // Raw depth, no layering: entity bodies, and modded armor drawn through its own RenderType (Mekanism, Artifacts).
    public static final GlintSurface ENTITY = surface(
            CustomGlintRenderer::forHorseArmorGlint, CustomGlintRenderer::forChromaticEntityGlint);
    // a triangle-list stream (Epic Fight)
    public static final GlintSurface ENTITY_TRIANGLES = surface(
            CustomGlintRenderer::forEntityGlintTriangles, CustomGlintRenderer::forChromaticEntityGlintTriangles);
    // a translucent entity surface under a shader pack (the slime's outer shell)
    public static final GlintSurface ENTITY_TRANSLUCENT = surface(
            (g, l, c, i) -> forEntityGlintTranslucent(g, l, c, i, false),
            (g, l) -> forChromaticEntityGlintTranslucent(g, l, false));
    public static final GlintSurface ENTITY_TRANSLUCENT_TRIANGLES = surface(
            (g, l, c, i) -> forEntityGlintTranslucent(g, l, c, i, true),
            (g, l) -> forChromaticEntityGlintTranslucent(g, l, true));
    // a translucent piece worn by something else under a shader pack (Immersive Armors' slime set), see
    // forWornTranslucentGlint
    public static final GlintSurface ENTITY_TRANSLUCENT_WORN = surface(
            CustomGlintRenderer::forWornTranslucentGlint, CustomGlintRenderer::forChromaticWornTranslucentGlint);
    // mount armor behind the 0x80 stencil mask (see forMountArmorStencilMask)
    public static final GlintSurface MOUNT_ARMOR = surface(
            CustomGlintRenderer::forMountArmorGlint, (g, l) -> forChromaticMountArmorGlint(g, l, null));

    // Handed out by glintTypes and overwritten by its next call. Render thread only, and no caller holds it
    // across another glint walk.
    private static final List<RenderType> GLINT_TYPES = new ArrayList<>();

    public static List<RenderType> glintTypes(Data glint, GlintSurface surface) {
        List<RenderType> out = GLINT_TYPES;
        out.clear();
        // Nothing in the shader mod's shadow-map pass. It re-renders every entity layer, so every surface was
        // fanned out a second time per frame (RenderTypes looked up, builders taken, re-tinted under a pack) for
        // a pass where a glint has nothing to show.
        if (isInShadowPass()) return out;
        Layer[] layers = glint.layers();
        float[] color = COLOR_BUF.get();
        for (int layerIdx = 0; layerIdx < layers.length; layerIdx++) {
            Layer layer = layers[layerIdx];
            if (CustomGlint.isChromatic(layer)) {
                RenderType rt = surface.chromatic(glint, layerIdx);
                if (rt != null) out.add(rt);
            } else if (layer.simultaneous()) {
                int[] colors = layer.colors();
                for (int i = 0; i < colors.length; i++) {
                    fillPremul(color, colors[i]);
                    RenderType rt = surface.texture(glint, layerIdx, color, i);
                    if (rt != null) out.add(rt);
                }
            } else {
                fillPremul(color, computeAnimatedColor(glint, layerIdx));
                RenderType rt = surface.texture(glint, layerIdx, color, 0);
                if (rt != null) out.add(rt);
            }
        }
        GlintProfiler.add(GlintProfiler.Stat.FANOUT_LAYERS, out.size());
        return out;
    }

    private static final List<VertexConsumer> GLINT_BUFFERS = new ArrayList<>();

    // The base is asked for last, so asking for it can't end it: a source with no builder of its own for a
    // glint type ends the shared one when the next type is requested (see combine).
    public static VertexConsumer withGlint(MultiBufferSource src, Data glint, GlintSurface surface, RenderType base) {
        List<RenderType> types = glintTypes(glint, surface);
        if (types.isEmpty()) return src.getBuffer(base);
        List<VertexConsumer> buffers = GLINT_BUFFERS;
        buffers.clear();
        addGlintBuffers(src, types, buffers);
        VertexConsumer baseBuffer = src.getBuffer(base);
        buffers.add(baseBuffer);
        VertexConsumer combined = combine(buffers);
        buffers.clear();
        return combined != null ? combined : baseBuffer;
    }

    // For a glint that has to be down before whatever is drawn straight after it (a trim cover, the next
    // mount's stencil mask). Call it right after the draw, since the next walk replaces the list. A null source
    // is a no-op: there the layers draw when their source ends them.
    public static void endGlintBatches(@Nullable MultiBufferSource.BufferSource source) {
        if (source == null) return;
        for (int i = 0; i < GLINT_TYPES.size(); i++) source.endBatch(GLINT_TYPES.get(i));
    }

    // withGlint with no base, for re-rendering a model that's already drawn.
    @Nullable
    public static VertexConsumer glintOnly(MultiBufferSource src, Data glint, GlintSurface surface) {
        List<RenderType> types = glintTypes(glint, surface);
        if (types.isEmpty()) return null;
        List<VertexConsumer> buffers = GLINT_BUFFERS;
        buffers.clear();
        addGlintBuffers(src, types, buffers);
        VertexConsumer combined = combine(buffers);
        buffers.clear();
        return combined;
    }

    // The glint layer buffers taken for the combine about to run (see addGlintBuffers). combine reads and clears
    // it. Identity, since a builder's equals is identity anyway and this never allocates per entry.
    private static final Set<VertexConsumer> GLINT_LAYER_BUFFERS = Collections.newSetFromMap(new IdentityHashMap<>());

    // Marks each buffer as a glint layer for the next combine, which writes quads to them directly (see
    // GlintLink). Call combine next.
    public static void addGlintBuffers(MultiBufferSource src, List<RenderType> types, List<VertexConsumer> into) {
        for (int i = 0; i < types.size(); i++) {
            VertexConsumer vc = glintBuffer(src, types.get(i));
            into.add(vc);
            GLINT_LAYER_BUFFERS.add(vc);
        }
    }

    // glint_multi.fsh draws every color of a simultaneous layer in one pass, writing what one pass per color
    // would have added.
    //
    // Only where our own programs draw: off a pack, and under one wherever Iris isn't overriding shaders (GUI,
    // HUD, recipe-viewer icons). Where it is, the pack's glint program draws the layer (see resolveGlintShader)
    // and knows nothing of ours. Gating on the pack alone sent every GUI icon down the per-color path too. The
    // factories decide it: color 0 of a combined layer returns the one-pass RenderType and every other color
    // null, which every caller already skips, so fan-out loops in core, compat and other mods need no change.
    public static final int ALL_COLORS = -1;
    public static final int SKIP_PASS = -2;

    private static ShaderInstance glintMultiShader;
    private static Uniform uMultiColorsA, uMultiColorsB, uMultiColorCount, uMultiPhaseStep;

    public static boolean combinesColors(Layer layer) {
        int n = layer.colors().length;
        return glintMultiShader != null && layer.simultaneous() && n > 1 && n <= CustomGlint.MAX_COLORS_PER_LAYER
                && !irisShouldOverrideShaders();
    }

    // The colour index a factory builds and caches: colorIdx itself, ALL_COLORS for colour 0 of a layer drawn in
    // one pass, or SKIP_PASS for a colour that pass already covers (the factory returns null for it).
    public static int passColorIdx(Layer layer, int colorIdx) {
        if (colorIdx < 0 || !combinesColors(layer)) return colorIdx;
        return colorIdx == 0 ? ALL_COLORS : SKIP_PASS;
    }

    private static final RenderStateShard.ShaderStateShard GLINT_MULTI_SHADER_SHARD =
            new GlintProgramShard(() -> glintMultiShader);

    // One of our own glint programs. It hands BlendMode.lastApplied back as it found it (why: GLINT_SHADER_SHARD).
    private static final class GlintProgramShard extends RenderStateShard.ShaderStateShard {
        private BlendMode before; // render thread only, and glint draws never nest

        GlintProgramShard(Supplier<ShaderInstance> program) {
            super(program);
        }

        @Override public void setupRenderState() {
            glintDrawStarted = GlintProfiler.begin();
            before = BlendMode.lastApplied;
            super.setupRenderState();
        }

        @Override public void clearRenderState() {
            super.clearRenderState();
            BlendMode.lastApplied = before;
            GlintProfiler.end(GlintProfiler.Stat.GLINT_DRAW, glintDrawStarted);
        }
    }

    // A glint batch's draw, from its shader shard's setup to its clear, which RenderType.end runs around the
    // upload and draw call. Render thread only, and glint draws never nest.
    private static long glintDrawStarted;

    private static RenderStateShard.EmptyTextureStateShard glintTextureShard(String key, ResourceLocation tex,
                                                                            float[] holder, Layer layer, int colorIdx) {
        if (colorIdx == ALL_COLORS) return multiTextureShard(tex, layer);
        return new TextureStateShard(tex, false, false) {
            @Override public void setupRenderState() {
                bindGlintTexture(key, tex, holder);
            }
            @Override public void clearRenderState() {
                super.clearRenderState();
                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            }
        };
    }

    private static RenderStateShard.EmptyTextureStateShard multiTextureShard(ResourceLocation tex, Layer layer) {
        int[] colors = layer.colors();
        int n = Math.min(colors.length, CustomGlint.MAX_COLORS_PER_LAYER);
        // Colors 0..3 then 4..7, one per mat4 column (four floats each, column-major), premultiplied as fillPremul
        // packs ColorModulator.
        float[] colorsA = new float[16], colorsB = new float[16], premul = new float[4];
        for (int i = 0; i < n; i++) {
            fillPremul(premul, colors[i]);
            System.arraycopy(premul, 0, i < 4 ? colorsA : colorsB, (i % 4) * 4, 4);
        }
        // scrollAmount shifts each color by 1/colors.length of a phase, along the scroll direction, or along U for
        // a static layer. This is that shift between neighboring colors.
        float[] dir = layer.scrollDir() == CustomGlint.SCROLL_STATIC ? SU_STATIC_PHASE : scrollUnit(layer.scrollDir());
        float stepU = dir[0] / colors.length, stepV = dir[1] / colors.length;
        return new TextureStateShard(tex, false, false) {
            @Override public void setupRenderState() {
                RenderSystem.setShaderTexture(0, getTexture(tex));
                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
                if (uMultiColorsA != null) uMultiColorsA.set(colorsA);
                if (uMultiColorsB != null) uMultiColorsB.set(colorsB);
                if (uMultiColorCount != null) uMultiColorCount.set(n);
                if (uMultiPhaseStep != null) uMultiPhaseStep.set(stepU, stepV);
            }
            @Override public void clearRenderState() {
                super.clearRenderState();
                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
            }
        };
    }

    private static GlintRT buildGlintRT(String name, String key, Layer layer, int colorIdx, VertexFormat.Mode mode,
                                        RenderStateShard.CullStateShard cull, RenderStateShard.DepthTestStateShard depth,
                                        RenderStateShard.LayeringStateShard layering, String texturingName,
                                        Runnable texturing) {
        GlintProfiler.count(GlintProfiler.Stat.RT_BUILD);
        float[] holder = new float[4];
        ResourceLocation tex = layer.design();
        RenderType rt = RenderType.create(
                name,
                DefaultVertexFormat.POSITION_TEX,
                mode,
                256,
                false,
                false,
                RenderType.CompositeState.builder()
                        .setShaderState(colorIdx == ALL_COLORS ? GLINT_MULTI_SHADER_SHARD : GLINT_SHADER_SHARD)
                        .setTextureState(glintTextureShard(key, tex, holder, layer, colorIdx))
                        .setWriteMaskState(COLOR_WRITE)
                        .setCullState(cull)
                        .setDepthTestState(depth)
                        .setLayeringState(layering)
                        .setTransparencyState(GLINT_TRANSPARENCY)
                        .setTexturingState(new TexturingStateShard(texturingName, texturing, RenderSystem::resetTextureMatrix))
                        .createCompositeState(false));
        return new GlintRT(rt, holder, key); // its builder comes with the first use()
    }

    // For a model surface a compat module owns. The caller's depth test and layering are what line it up with
    // that mod's own draw. colorIdx is what passColorIdx returned; key names the pre-tinted texture and must be
    // unique per layer, colour and surface.
    public static GlintRT buildModelGlint(String name, String key, Layer layer, int colorIdx,
                                          RenderStateShard.DepthTestStateShard depth,
                                          RenderStateShard.LayeringStateShard layering, float uvScale) {
        int phase = Math.max(colorIdx, 0);
        return buildGlintRT(name, key, layer, colorIdx, VertexFormat.Mode.QUADS, NO_CULL, depth, layering,
                name + "_texturing", () -> setModelScrollMatrix(layer, phase, uvScale));
    }

    private static String glintKeyString(String prefix, Layer layer, int colorIdx, int layerIdx, String suffix) {
        return prefix + layer.design() + "|" + Arrays.toString(layer.colors()) + "|" + layer.speed() + "|" + layer.patternScale()
                + "|" + layer.interpolate() + "|" + layer.simultaneous() + "|" + colorIdx + "|" + layerIdx + "|"
                + layer.scrollDir() + "|" + layer.scrollOffset() + suffix;
    }

    // A 1.20.1 BufferBuilder's backing buffer is a raw MemoryUtil.memAlloc (no Cleaner, no close()), so dropping
    // one when its RT goes orphans native memory. Removed builders come back through this pool. Render thread only.
    private static final ArrayDeque<BufferBuilder> RECYCLED_BUILDERS = new ArrayDeque<>();
    // Builders this mod put into another source's fixed buffers, handed back by ADOPTED_CLEANER once that map was
    // collected. The cleaner runs on its own thread, so they wait here for the render thread to take them.
    private static final ConcurrentLinkedQueue<BufferBuilder> ORPHANED_BUILDERS = new ConcurrentLinkedQueue<>();

    // A 1.20.1 BufferBuilder grows in 2 MiB steps (BufferBuilder.roundUp), never shrinks, and a RenderType's 256
    // bufferSize gives it 1.5 KB to start, which one flat item's glint already overflows. So every builder a glint
    // type ever drew into held 2 MiB of native memory for the session, pooled or not. Starting at 24 KB covers a
    // GUI item or an armor piece without growing; a builder that grew past POOL_KEEP_BYTES anyway (a whole world
    // batch) is freed when its type lets it go rather than pooled, and the pool keeps no more than POOL_CAP.
    private static final int MIN_BUILDER_SIZE = 4096; // BufferBuilder allocates 6 bytes per unit: 24 KB
    private static final int POOL_KEEP_BYTES = 256 * 1024;
    private static final int POOL_CAP = 64;

    private static BufferBuilder obtainBuilder(int size) {
        BufferBuilder bb = RECYCLED_BUILDERS.poll();
        if (bb == null) {
            bb = ORPHANED_BUILDERS.poll();
            // its source may have been dropped mid-batch
            if (bb != null && bb.building()) bb.end();
        }
        if (bb != null && bb.buffer == null) bb = null; // freed; never handed out again
        if (bb == null) {
            GlintProfiler.count(GlintProfiler.Stat.BUILDER_ALLOC);
            return new BufferBuilder(Math.max(size, MIN_BUILDER_SIZE));
        }
        bb.discard();
        return bb;
    }

    private static void recycle(BufferBuilder bb) {
        if (bb.buffer == null) return;
        if (bb.building()) bb.end(); // an orphan whose source was dropped mid-batch
        if (RECYCLED_BUILDERS.size() < POOL_CAP && bb.buffer.capacity() <= POOL_KEEP_BYTES) {
            RECYCLED_BUILDERS.offer(bb);
            return;
        }
        GlintProfiler.count(GlintProfiler.Stat.BUILDER_FREE);
        ByteBuffer buf = bb.buffer;
        bb.buffer = null; // a stray write now fails as a NullPointerException rather than into freed memory
        // the allocator MemoryTracker.create took it from
        MemoryUtil.getAllocator(false).free(MemoryUtil.memAddress0(buf));
    }

    // Idempotent. The type keeps its builder until unregisterFixedBuffer; useFixedBuffer is for one that may let
    // it go while idle.
    public static void registerFixedBuffer(RenderType rt) {
        Live l = OWN.get(rt);
        if (l == null) OWN.put(rt, l = new Live());
        l.permanent = true;
        l.frame = glintFrame;
        putIntoMainSources(rt);
    }

    // Give rt a builder of its own in the main source for a draw this frame. Call it every time the type is
    // handed out, not once at creation: a type no draw has asked for in IDLE_FRAMES frames has its builder
    // taken back, and the next call gives it one again.
    //
    // Every fixed buffer costs a lookup on every BufferSource.endBatch(), used or not, and a GUI flushes
    // after each item it draws (GuiGraphics.renderItem). With every glint type ever drawn left registered,
    // an inventory or recipe list walked hundreds of idle types per item: the FPS drop in recipe viewers.
    public static void useFixedBuffer(RenderType rt) {
        Live l = OWN.get(rt);
        if (l != null) {
            l.frame = glintFrame;
            return;
        }
        l = new Live();
        l.frame = glintFrame;
        OWN.put(rt, l);
        putIntoMainSources(rt);
    }

    private static void putIntoMainSources(RenderType rt) {
        SortedMap<RenderType, BufferBuilder> live = null;
        try { live = Minecraft.getInstance().renderBuffers().fixedBuffers; } catch (Throwable ignored) {}
        if (fixedBufferRegistry != null && !fixedBufferRegistry.containsKey(rt)) putBuilder(fixedBufferRegistry, rt);
        if (live != null && live != fixedBufferRegistry && !live.containsKey(rt)) putBuilder(live, rt);
    }

    private static final class Live {
        int frame; // last frame a draw asked for the type
        boolean permanent;
    }

    // A power of two, for the mask in beginGlintFrame.
    private static final int IDLE_SWEEP_INTERVAL = 32;
    private static final int IDLE_FRAMES = 120;

    // The sweep's idle types, collected before any is unregistered (that removes it from OWN). Render thread only.
    private static final List<RenderType> IDLE = new ArrayList<>();

    private static void sweepIdleFixedBuffers() {
        // forEach: IdentityHashMap's entry iterator makes an Entry per element (1.21.1 JFR).
        OWN.forEach((rt, l) -> {
            if (!l.permanent && glintFrame - l.frame > IDLE_FRAMES) IDLE.add(rt);
        });
        for (int i = 0; i < IDLE.size(); i++) unregisterFixedBuffer(IDLE.get(i));
        IDLE.clear();
        for (BufferBuilder bb; (bb = ORPHANED_BUILDERS.poll()) != null; ) recycle(bb);
    }

    // Fixed-buffer maps that refused a put: a mod that swaps in a read-only view, or MultiBufferSource.immediate's
    // ImmutableMap. Asked once, not every frame. Weak, so a source another mod drops isn't pinned here.
    private static final Set<Map<RenderType, BufferBuilder>> REFUSED =
            Collections.newSetFromMap(new MapMaker().weakKeys().makeMap());

    // A builder for rt in fixed, or null when the map refuses it. One the map refuses goes back to the pool:
    // obtainBuilder may have just allocated it, and it would otherwise be native memory nothing frees, once per lookup.
    @Nullable
    private static BufferBuilder putBuilder(Map<RenderType, BufferBuilder> fixed, RenderType rt) {
        if (REFUSED.contains(fixed)) return null;
        BufferBuilder bb = obtainBuilder(rt.bufferSize());
        try {
            fixed.put(rt, bb);
            StartedFixedBuffers.fixedChanged();
            GlintProfiler.count(GlintProfiler.Stat.FIXED_PUT);
            return bb;
        } catch (UnsupportedOperationException e) {
            recycle(bb);
            REFUSED.add(fixed);
            return null;
        }
    }

    public static void unregisterFixedBuffer(RenderType rt) {
        SHADER_TT_TAGGED.remove(rt); // else every evicted late type stays reachable until the next reload
        if (OWN.remove(rt) == null) return;
        StartedFixedBuffers.fixedChanged();
        GlintProfiler.count(GlintProfiler.Stat.FIXED_REMOVE);
        if (fixedBufferRegistry != null) {
            BufferBuilder bb = fixedBufferRegistry.remove(rt);
            if (bb != null) recycle(bb);
        }
        try {
            SortedMap<RenderType, BufferBuilder> live = Minecraft.getInstance().renderBuffers().fixedBuffers;
            if (live != null && live != fixedBufferRegistry) {
                BufferBuilder bb = live.remove(rt);
                if (bb != null) recycle(bb);
            }
        } catch (Throwable ignored) {}
        for (Map.Entry<Map<RenderType, BufferBuilder>, List<BufferBuilder>> e : ADOPTED.entrySet()) {
            BufferBuilder bb = e.getKey().remove(rt);
            if (bb != null) {
                e.getValue().remove(bb);
                recycle(bb);
            }
        }
    }

    // A glint layer is drawn through one VertexMultiConsumer with its item (or body), so every glint type needs a
    // builder of its own in the source it's drawn into. registerFixedBuffer only gives it one in the main source.
    // In any other source with vanilla's getBuffer the type lands on the shared builder, which the next request
    // for a type that source doesn't hold (the next layer, or the item itself) ends and begins again for that
    // type while the multi-consumer still writes to it: "Not building!". ImmediatelyFast's batching sources keep a
    // builder per type, but draw every type their fixed buffers don't hold first, with the sort-on-upload ones (the
    // item's own translucent sheet) last, so a glint type outside them drew before its item and its EQUAL depth
    // test matched nothing: no glint on the hotbar. Putting the type into the source's fixed buffers fixes both.
    //
    // The maps this mod put a builder into, with the builders it put there. Weak keys, so a source another mod
    // drops isn't pinned; a builder is native memory nothing else frees, so each map gets a cleaner that hands the
    // ones still in it back to the pool once the map is gone.
    private static final Map<Map<RenderType, BufferBuilder>, List<BufferBuilder>> ADOPTED =
            new MapMaker().weakKeys().makeMap();
    private static final Cleaner ADOPTED_CLEANER = Cleaner.create();
    // every type registerFixedBuffer / useFixedBuffer was given and has not had taken back
    private static final Map<RenderType, Live> OWN = new IdentityHashMap<>();

    // For RenderTypes keyed by something minted without limit (a texture per entity skin). One drawn this frame
    // stays, since its vertices still wait in its builder, and so does one the last frame drew (usedRecently).
    public static <K> Map<K, RenderType> boundedTypeCache(int cap) {
        return new LinkedHashMap<>(16, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<K, RenderType> eldest) {
                if (size() <= cap) return false;
                Live live = OWN.get(eldest.getValue());
                if (live != null && usedRecently(live.frame)) return false;
                unregisterFixedBuffer(eldest.getValue());
                return true;
            }
        };
    }

    static void registerGauges() {
        GlintProfiler.gauge("rt.item", BY_GLINT::size);
        GlintProfiler.gauge("rt.armor", BY_ARMOR_GLINT::size);
        GlintProfiler.gauge("rt.trim", () -> BY_TRIM_GLINT.size() + BY_ITEM_TRIM_GLINT.size());
        GlintProfiler.gauge("rt.entity", BY_HORSE_ARMOR_GLINT::size);
        GlintProfiler.gauge("rt.mount", () -> BY_MOUNT_ARMOR_GLINT.size() + BY_MOUNT_ARMOR_MASK.size());
        GlintProfiler.gauge("rt.chromatic", BY_CHROMATIC::size);
        GlintProfiler.gauge("buffer.ownTypes", OWN::size);
        GlintProfiler.gauge("buffer.mainFixed", () -> fixedBufferRegistry == null ? -1 : fixedBufferRegistry.size());
        GlintProfiler.gauge("buffer.pooled", RECYCLED_BUILDERS::size);
        GlintProfiler.gauge("buffer.ownNativeKB", CustomGlintRenderer::ownNativeKilobytes);
        GlintProfiler.gauge("texture.designs", textureCache::size);
        GlintProfiler.gauge("texture.tinted", TINTED::size);
        GlintProfiler.gauge("nbt.parseCache", CustomGlint::parseCacheSize);
    }

    private static long ownNativeKilobytes() {
        long bytes = 0;
        if (fixedBufferRegistry != null) {
            for (RenderType rt : OWN.keySet()) {
                BufferBuilder bb = fixedBufferRegistry.get(rt);
                if (bb != null && bb.buffer != null) bytes += bb.buffer.capacity();
            }
        }
        for (BufferBuilder bb : RECYCLED_BUILDERS) if (bb.buffer != null) bytes += bb.buffer.capacity();
        return bytes >> 10;
    }

    // True for one of this mod's glint types that fixed holds a builder for and nothing has drawn into since
    // its last flush: ending its batch would do nothing. ImmediatelyFast's batching source wraps every fixed builder
    // in a new set (and an iterator) on every end, and a GUI ends every fixed type after every item, so hundreds of
    // idle glint types made megabytes of garbage a frame; its compat skips those.
    public static boolean isIdleGlintBuilder(Map<RenderType, BufferBuilder> fixed, RenderType rt) {
        if (!OWN.containsKey(rt)) return false;
        BufferBuilder bb = fixed.get(rt);
        return bb != null && !bb.building();
    }

    public static void adopt(MultiBufferSource src, RenderType rt) {
        if (!(src instanceof MultiBufferSource.BufferSource source)) return;
        Map<RenderType, BufferBuilder> fixed = source.fixedBuffers;
        // Only this mod's own types. Vanilla's fixed buffers hold the item sheets too, and an item's own sheet moved
        // into that source's fixed buffers is drawn without the GUI lighting it keeps for the others: dim icons.
        // The main source gets its builders from registerFixedBuffer.
        if (fixed == null || !OWN.containsKey(rt) || fixed == fixedBufferRegistry || fixed.containsKey(rt)) return;
        BufferBuilder bb = putBuilder(fixed, rt);
        if (bb == null) return;
        List<BufferBuilder> held = ADOPTED.get(fixed);
        if (held == null) {
            List<BufferBuilder> list = new ArrayList<>();
            ADOPTED.put(fixed, list);
            // must not capture fixed, or the map never becomes unreachable
            ADOPTED_CLEANER.register(fixed, () -> ORPHANED_BUILDERS.addAll(list));
            held = list;
        }
        held.add(bb);
    }

    // Use this, not src.getBuffer, for a glint layer: it gives the type a builder of its own in src (see adopt).
    public static VertexConsumer glintBuffer(MultiBufferSource src, RenderType rt) {
        adopt(src, rt);
        return src.getBuffer(rt);
    }

    // A source that can't hold a glint type in a builder of its own (its fixed buffers refuse it, or it isn't a
    // BufferSource) ends the shared one when the next type is asked for, and a write to it then throws.
    public static boolean isEnded(VertexConsumer vc) {
        return vc instanceof BufferBuilder b && !b.building();
    }

    /** One consumer for every buffer in {@code list} (a draw's glint layers, and its own buffer when it is in
     *  there), or null when none is left. Drops a buffer that appears twice, which Sodium/Embeddium's
     *  VertexMultiConsumer refuses as "Duplicate delegates", and one {@link #isEnded} says a later request already
     *  ended. Edits {@code list}; allocates nothing when there is nothing to drop. */
    @Nullable
    public static VertexConsumer combine(List<VertexConsumer> list) {
        Set<VertexConsumer> glint = GLINT_LAYER_BUFFERS;
        try {
            for (int i = list.size() - 1; i > 0; i--) {
                if (list.indexOf(list.get(i)) == i) continue;
                // A buffer listed twice is the shared builder of a source with no builder of its own for a glint
                // type, now begun for whatever was asked for last (the draw's own type, for withGlint). It takes the
                // plain putBulkData, so its vertices stay whole for that type.
                glint.remove(list.get(i));
                list.remove(i);
            }
            list.removeIf(CustomGlintRenderer::isEnded);
            if (list.isEmpty()) return null;
            // A chain of two-way consumers, never vanilla's n-way one. That one forwards every call through a
            // capturing lambda, six per vertex per draw, and only the JIT's inlining decides whether those are
            // allocated: the same troll weapon glint measured 209 KB a frame in one run and 1971 KB in the next.
            // The two-way one calls both sides directly, and Embeddium still writes a chain of them on its fast
            // path when every end is a builder. Each link is a GlintLink, which also takes putBulkData without
            // vanilla's per-quad garbage. Built from the right, so the buffers are written in list order, as the
            // n-way one wrote them.
            VertexConsumer chain = list.get(list.size() - 1);
            boolean chainGlint = glint.contains(chain);
            // One glint layer and no base: no link to write it the short way, so a plain builder gets a GlintEnd.
            if (list.size() == 1 && chainGlint && GlintQuads.plainBuilder(chain, DefaultVertexFormat.POSITION_TEX)) {
                return new GlintEnd((BufferBuilder) chain);
            }
            for (int i = list.size() - 2; i >= 0; i--) {
                VertexConsumer vc = list.get(i);
                chain = new GlintLink(vc, glint.contains(vc), chain, chainGlint);
                chainGlint = false; // from here the second end is a link, which takes putBulkData itself
            }
            return chain;
        } finally {
            glint.clear();
        }
    }

    // layers (from glintOnly) for a model that writes one vertex at a time whatever is installed, as Citadel's boxes
    // do. A single glint layer is a bare builder, which Embeddium fills fast from a vanilla model part but which takes
    // a per-vertex model through the seven element calls; that one gets a GlintEnd. A chain already writes its glint
    // ends directly.
    public static VertexConsumer forVertexWrites(VertexConsumer layers) {
        return GlintQuads.positionTexBuilder(layers) ? new GlintEnd((BufferBuilder) layers) : layers;
    }

    // The buffer for type in src again, for a draw whose own buffer a mod took from src
    // before we asked for glint layers. In a vanilla source that buffer is the shared builder, and the first glint
    // request ends it; what is written to an ended builder is drawn with whichever type the source begins next
    // (another texture, or lost). Asking again begins it again, and hands back the same builder when nothing was
    // ended. Asked every time rather than when isEnded says so: through an OutlineBufferSource (an entity
    // with the vanilla glowing effect) the buffer is a VertexMultiConsumer with the ended builder inside it.
    public static VertexConsumer rebegin(MultiBufferSource src, RenderType type) {
        return src.getBuffer(type);
    }

    // The glint motif drifts along one of eight compass directions (or freezes when STATIC). The pattern
    // *appears* to move opposite to the UV drift, so these are negated from screen direction; texture-V runs
    // DOWN so North (pattern up) drifts +V. This replaces vanilla's 3-rotation scroll on every surface.
    private static final float SQ = 0.70710677f; // 1/sqrt(2)
    private static final float[] SU_E  = {-1f, 0f},  SU_NE = {-SQ, SQ}, SU_N  = {0f, 1f},  SU_NW = {SQ, SQ},
                                 SU_W  = { 1f, 0f},  SU_SW = { SQ,-SQ}, SU_S  = {0f,-1f},  SU_SE = {-SQ,-SQ},
                                 SU_STATIC = {0f, 0f},
                                 // a static layer fans its colors out along U alone (see scrollAmount)
                                 SU_STATIC_PHASE = {1f, 0f};
    private static final ThreadLocal<float[]> SCROLL_BUF = ThreadLocal.withInitial(() -> new float[2]);
    // Reused, since this runs per glint flush per frame. translation() overwrites the whole matrix, so no
    // identity() is needed.
    private static final ThreadLocal<Matrix4f> SCROLL_MAT = ThreadLocal.withInitial(Matrix4f::new);

    // RenderSystem.setTextureMatrix copies m into a new Matrix4f on every glint draw (on 1.21.1, 34 KB a frame for a
    // screen of 8x8 icons, JFR; 1.20.1's copies the same way). On the render thread the texture matrix is written in
    // place instead, as resetTextureMatrix already does to it.
    private static void setTextureMatrix(Matrix4f m) {
        if (RenderSystem.isOnRenderThread()) RenderSystem.getTextureMatrix().set(m);
        else RenderSystem.setTextureMatrix(m);
    }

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
            default -> SU_STATIC; // SCROLL_STATIC
        };
    }

    // STATIC freezes at scrollOffset and fans simultaneous colours out by phase, or every colour would sample the
    // same frozen UV and stack exactly on the others.
    private static float[] scrollAmount(Layer layer, int colorIdx) {
        float[] out = SCROLL_BUF.get();
        float phase = (float) colorIdx / Math.max(1, layer.colors().length);
        if (layer.scrollDir() == CustomGlint.SCROLL_STATIC) {
            out[0] = layer.scrollOffset() + phase;
            out[1] = 0.0f;
        } else {
            // 110000/30000 ms periods and the 8x rate mirror vanilla's enchant-glint scroll (GlintTexturing).
            long t = (long) (GlintClock.millis() * 8.0 * layer.speed());
            float f  = (float) (t % 110000L) / 110000.0F + phase;
            float f1 = (float) (t % 30000L)  /  30000.0F;
            float[] dir = scrollUnit(layer.scrollDir());
            out[0] = (f + f1) * dir[0];
            out[1] = (f + f1) * dir[1];
        }
        return out;
    }

    // Drift first, then scale about the texture centre, so a larger patternScale doesn't slide the motif off.
    private static void setItemScrollMatrix(Layer layer, int colorIdx, float scaleU, float scaleV) {
        float[] sc = scrollAmount(layer, colorIdx);
        Matrix4f m = SCROLL_MAT.get().translation(sc[0], sc[1], 0.0F);
        m.translate(0.5f, 0.5f, 0.0f);
        m.scale(scaleU * layer.patternScale(), scaleV * layer.patternScale(), 1.0f);
        m.translate(-0.5f, -0.5f, 0.0f);
        setTextureMatrix(m);
    }

    public static void setModelScrollMatrix(Layer layer, int colorIdx, float scale) {
        float[] sc = scrollAmount(layer, colorIdx);
        Matrix4f m = SCROLL_MAT.get().translation(sc[0], sc[1], 0.0F);
        m.translate(0.5f, 0.5f, 0.0f);
        m.scale(scale * layer.patternScale());
        m.translate(-0.5f, -0.5f, 0.0f);
        setTextureMatrix(m);
    }

    // The texture glints draw through our own copy of vanilla's rendertype_glint program instead of binding
    // vanilla's. The GLSL is identical (assets/customglint/shaders/core/glint.{vsh,fsh} are verbatim copies);
    // only the JSON's declared blend differs, and that difference is the entire reason this exists. See the
    // blend note above CHROMATIC_MODEL_UV_SCALE.
    private static ShaderInstance glintShader;

    // Hands BlendMode.lastApplied back as it found it. Our program's blend is one nobody else
    // declares, and our fixed buffers flush near the end of the world pass, so without this it is still the
    // "last applied" mode when later code applies a shader. Citadel's post-effect blit (Alex's Caves Raycat
    // glow, among others) sets an additive blend and then applies vanilla's blit_screen; apply() only skips
    // re-setting blit_screen's srcalpha/1-srcalpha blend when lastApplied already equals it, which is the
    // normal state of a vanilla frame. With ours in there, the additive blend was replaced by an alpha blend
    // and the effect target's opaque black covered the screen. Third person only, because a first-person
    // held item draws after the world pass.
    public static final RenderStateShard.ShaderStateShard GLINT_SHADER_SHARD =
            new GlintProgramShard(CustomGlintRenderer::resolveGlintShader);

    // Decided per draw against Iris's own gate. Iris/Oculus hangs both of these on
    // ShaderRenderingPipeline.shouldOverrideShaders() (verified in oculus-mc1.20.1-1.8.0):
    //   - MixinGameRenderer.iris$overrideGlintShader: while true, vanilla's getRendertypeGlintShader() returns
    //     the pack's GLINT program (an ExtendedShader).
    //   - MixinShaderInstance.iris$lockDepthColorState: while true, ShaderInstance.apply() on any shader that is
    //     not an ExtendedShader/FallbackShader calls DepthColorStorage.disableDepthColor(), i.e.
    //     colorMask(false,false,false,false).
    //
    // So the two are exactly complementary. While it is true, our own program would be colour-masked to
    // nothing, and vanilla's accessor is the only way to get a program Iris will actually draw, so use that.
    // While it is false (GUI/HUD and off-pack) nothing is overridden or masked, so use ours, and its declared
    // blend is what keeps the glint from filling the item.
    //
    // Ask Iris the same question it asks itself rather than substituting our own isRenderingWorld()
    // flag: the two do not agree at every phase, and a mismatch silently binds the wrong program's blend.
    private static ShaderInstance resolveGlintShader() {
        if (glintShader == null || irisShouldOverrideShaders()) return GameRenderer.getRendertypeGlintShader();
        return glintShader;
    }

    // The chromatic design has no PNG; this core shader synthesises an oil-slick from value-noise.
    // ChromaticTextureBaker runs it once per frame into an offscreen texture (why: its header), and the glint RTs
    // below sample that through the ordinary GLINT_SHADER_SHARD. Up to 8 colours ride a 1px palette strip the
    // bake reads on Sampler1. One RenderType per (colours, speed, scale, seed, surface).
    private static ShaderInstance chromaticShader;
    // Every chromatic trim rolls its own seed and the key includes it, so unbounded this would keep a RenderType
    // and builder per seed for the session. Never evicts the frame's working set (see usedRecently).
    private static final int CHROMATIC_CACHE_CAP = 256;
    private static final class ChromaRT {
        final RenderType rt;
        // the palette strip of a type that draws the slick directly (see chromaticDirect), its own to release
        @Nullable final ResourceLocation palette;
        int frame;
        ChromaRT(RenderType rt, @Nullable ResourceLocation palette) {
            this.rt = rt;
            this.palette = palette;
            this.frame = glintFrame;
        }
        void releasePalette() {
            if (palette != null) Minecraft.getInstance().getTextureManager().release(palette);
        }
    }
    private static final Map<ChromaKey, ChromaRT> BY_CHROMATIC =
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<ChromaKey, ChromaRT> eldest) {
                    if (size() <= CHROMATIC_CACHE_CAP || usedRecently(eldest.getValue().frame)) return false;
                    unregisterFixedBuffer(eldest.getValue().rt);
                    eldest.getValue().releasePalette();
                    return true;
                }
            };

    // The slick drawn straight onto the surface by chromatic_direct, in place of a bake sampled through the glint
    // program: wherever our own program draws, off a pack and in the GUI under one, the gate combinesColors uses. The
    // bake exists for a shader pack's level pass (see ChromaticTextureBaker), and outside it cost a 256 px target
    // filled and mip-mapped per config per frame: 90 icons with a seed each, 4.5 ms a frame against 0.36 on 1.21.1,
    // which draws this way (2026-12-10). Asked when a type is looked up, and part of its key.
    private static ShaderInstance chromaticDirectShader;
    private static Uniform uChromaSeed, uChromaFlow, uChromaParams;

    private static boolean chromaticDirect() {
        return chromaticDirectShader != null && !irisShouldOverrideShaders();
    }

    private static final RenderStateShard.ShaderStateShard CHROMATIC_DIRECT_SHADER_SHARD =
            new GlintProgramShard(() -> chromaticDirectShader);

    // motion's five values for the draw being set up. Render thread only.
    private static final float[] CHROMA_MOTION = new float[5];

    private static ResourceLocation whiteTex;

    // All four are POSITION_TEX so they fit the same fixed-buffer paths.
    public static void registerShaders(RegisterShadersEvent event) {
        // All four cleared first, so a program that fails to load on a reload doesn't leave the closed one in
        // use. With none, the texture glints fall back to vanilla's program, chromatic layers are skipped and
        // simultaneous layers draw one pass per color.
        glintShader = null;
        chromaticShader = null;
        chromaticDirectShader = null;
        glintMultiShader = null;
        registerShader(event, "glint", DefaultVertexFormat.POSITION_TEX, shader -> glintShader = shader);
        registerShader(event, "chromatic", DefaultVertexFormat.POSITION_TEX, shader -> chromaticShader = shader);
        registerShader(event, "chromatic_direct", DefaultVertexFormat.POSITION_TEX, shader -> {
            uChromaSeed = shader.getUniform("ChromaSeed");
            uChromaFlow = shader.getUniform("ChromaFlow");
            uChromaParams = shader.getUniform("ChromaParams");
            chromaticDirectShader = shader;
        });
        registerShader(event, "glint_multi", DefaultVertexFormat.POSITION_TEX, shader -> {
            uMultiColorsA = shader.getUniform("GlintColorsA");
            uMultiColorsB = shader.getUniform("GlintColorsB");
            uMultiColorCount = shader.getUniform("GlintColorCount");
            uMultiPhaseStep = shader.getUniform("GlintPhaseStep");
            glintMultiShader = shader;
        });
    }

    // A program that fails to load is logged and left out; every user of the field onLoaded fills copes with null.
    static void registerShader(RegisterShadersEvent event, String name, VertexFormat format,
                               Consumer<ShaderInstance> onLoaded) {
        try {
            event.registerShader(new ShaderInstance(event.getResourceProvider(), MOD_ID + ":" + name, format), onLoaded);
        } catch (Exception e) {
            LOGGER.error("[{}] failed to register the {} shader", MOD_ID, name, e);
        }
    }

    // For Sampler0, which the pipeline declares and the fsh never reads.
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

    // Only ChromaticTextureBaker draws with it; chromatic glints sample the baked texture.
    static ShaderInstance chromaticShader() { return chromaticShader; }

    static String colorsKey(int[] colors) {
        StringBuilder sb = new StringBuilder(colors.length * 7);
        for (int c : colors) sb.append(Integer.toHexString(c)).append('_');
        return sb.length() == 0 ? "rainbow" : sb.toString();
    }

    // Palette strip for Sampler1: width = max(1, colours), one opaque RGBA texel per colour (RGB only;
    // the shader applies its own brightness). With no colours a 1px white keeps Sampler1 bound; the shader
    // reads colour-count 0 and falls back to a full-spectrum rainbow, so the strip's contents go unused.
    //
    // A new texture on every call, owned by the caller: ChromaticTextureBaker makes one per baked
    // config and releases it with that config. A cache keyed by colour set kept one for every palette ever
    // previewed at the Glint Table until the next resource reload.
    static ResourceLocation createPaletteTexture(int[] colors) {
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
        ResourceLocation loc = CustomGlint.res("chromatic_palette/" + Integer.toHexString(paletteSerial++));
        Minecraft.getInstance().getTextureManager().register(loc, dt);
        return loc;
    }
    private static int paletteSerial;

    // A colourless chromatic trim (the creative-tab template) draws this white to dark grey slick instead of
    // the shader's rainbow.
    private static final int[] CHROMATIC_EMPTY_PALETTE = { 0xFFFFFFFF, 0xFF8A8A8A, 0xFF3A3A3A };

    public static int[] chromaticColors(int[] colors) {
        return colors.length == 0 ? CHROMATIC_EMPTY_PALETTE : colors;
    }

    // The texture glints' scroll matrix with no drift: chromatic's motion is baked into the texture.
    private static void setChromaticMatrix(Layer layer, float scaleU, float scaleV) {
        Matrix4f m = SCROLL_MAT.get().translation(0.0f, 0.0f, 0.0f);
        m.translate(0.5f, 0.5f, 0.0f);
        m.scale(scaleU * layer.patternScale(), scaleV * layer.patternScale(), 1.0f);
        m.translate(-0.5f, -0.5f, 0.0f);
        setTextureMatrix(m);
    }

    // layering matches the surface the glint draws on (NO_LAYERING for items / horse / entity,
    // VIEW_OFFSET_Z_LAYERING for worn armor), as the texture glints do, so the EQUAL depth test lines up.
    // tag names the surface and is a String constant, since the cache compares it on every lookup.
    private static RenderType chromaticRT(Layer layer, String tag, int layerIdx, float scaleU, float scaleV,
                                          RenderStateShard.LayeringStateShard layering) {
        return chromaticRT(layer, tag, layerIdx, scaleU, scaleV, layering, VertexFormat.Mode.QUADS, false, false);
    }

    // A value key for the same reason as GlintKey.
    private record ChromaKey(String tag, int layerIdx, Layer layer, float scaleU, float scaleV, VertexFormat.Mode mode,
                             boolean late, boolean lateBucket, boolean direct) {}

    // lateBucketTag puts the type in the shader mod's LINES bucket, for a glint whose EQUAL test needs a depth that
    // lands first (an Epic Knights decoration's depth pre-pass, a trim cover). lateForShaders is the slime shell's
    // variant, which also changes the depth test, layering and culling.
    private static RenderType chromaticRT(Layer layer, String tag, int layerIdx, float scaleU, float scaleV,
                                          RenderStateShard.LayeringStateShard layering, VertexFormat.Mode mode,
                                          boolean lateForShaders, boolean lateBucketTag) {
        boolean direct = chromaticDirect();
        ChromaKey ck = new ChromaKey(tag, layerIdx, layer, scaleU, scaleV, mode, lateForShaders, lateBucketTag, direct);
        ChromaRT hit = BY_CHROMATIC.get(ck);
        if (hit != null) {
            hit.frame = glintFrame;
            useFixedBuffer(hit.rt);
            return hit.rt;
        }
        GlintProfiler.count(GlintProfiler.Stat.RT_BUILD);
        int[] colors = chromaticColors(layer.colors());
        String k = tag + "|L" + layerIdx + "|" + colorsKey(colors) + "|" + layer.speed() + "|" + layer.patternScale()
                + "|" + layer.seed() + "|" + scaleU + "|" + scaleV + "|" + mode + "|" + (lateForShaders ? "late" : "")
                + "|" + (lateBucketTag ? "lb" : "") + "|" + (direct ? "direct" : "");
        ResourceLocation palette = direct ? createPaletteTexture(colors) : null;
        // Slime shell chromatic glint: the same no depth write, CULL, LEQUAL and lift as its texture twin (see
        // buildHorseArmorGlint for why all four are needed together).
        RenderType cached = chromaticType("custom_chromatic", k, layer, colors, mode,
                lateForShaders ? CULL : NO_CULL,
                lateForShaders ? LEQUAL_DEPTH_TEST : EQUAL_DEPTH_TEST,
                lateForShaders ? SHELL_GLINT_LIFT_LAYERING : layering, scaleU, scaleV, palette);
        useFixedBuffer(cached);
        BY_CHROMATIC.put(ck, new ChromaRT(cached, palette));
        // Both flags want the LINES bucket: lateForShaders to land on top of the shell, lateBucketTag to flush after
        // the depth its EQUAL test needs.
        if (lateForShaders || lateBucketTag) tagAsLateRenderForShaders(cached);
        return cached;
    }

    private static RenderType chromaticType(String name, String key, Layer layer, int[] colors, VertexFormat.Mode mode,
                                            RenderStateShard.CullStateShard cull,
                                            RenderStateShard.DepthTestStateShard depthTest,
                                            RenderStateShard.LayeringStateShard layering, float scaleU, float scaleV,
                                            @Nullable ResourceLocation directPalette) {
        if (directPalette != null) {
            return chromaticDirectType(name, key, layer, colors, mode, cull, depthTest, layering, scaleU, scaleV,
                    directPalette);
        }
        final String bakeKey = ChromaticTextureBaker.key(colors, layer.speed(), layer.seed());
        return RenderType.create(
                MOD_ID + ":" + name + "|" + key.hashCode(),
                DefaultVertexFormat.POSITION_TEX,
                mode,
                256,
                false,
                false,
                RenderType.CompositeState.builder()
                        // The same shard the 54 PNG designs use, which is the whole point: under a pack this
                        // resolves to the pack's own GLINT program, so chromatic draws in-gbuffer and the pack
                        // TAA-resolves it like everything else. Binding our private program here is what
                        // Iris colour-masked to nothing, and what the post-composite replay existed to undo.
                        .setShaderState(GLINT_SHADER_SHARD)
                        .setTextureState(new TextureStateShard(getWhiteTexture(), false, false) {
                            @Override public void setupRenderState() {
                                // Resolved per draw: this marks the config wanted for the next bake and keeps it
                                // in the baker's LRU. super is skipped; the baked texture sets its own filtering.
                                RenderSystem.setShaderTexture(0, ChromaticTextureBaker.textureId(bakeKey, layer, colors));
                                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
                            }
                            @Override public void clearRenderState() {
                                super.clearRenderState();
                                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
                            }
                        })
                        .setWriteMaskState(COLOR_WRITE)
                        .setCullState(cull)
                        .setDepthTestState(depthTest)
                        .setLayeringState(layering)
                        .setTransparencyState(GLINT_TRANSPARENCY)
                        .setTexturingState(new TexturingStateShard(MOD_ID + ":" + name + "_texturing|" + key.hashCode(),
                                () -> setChromaticMatrix(layer, scaleU, scaleV), RenderSystem::resetTextureMatrix))
                        .createCompositeState(false));
    }

    // chromaticType's state with chromatic_direct in place of the glint program and the baked texture: the palette
    // strip on Sampler1, and the slick's seed, flow and hue set per draw, as the bake sets them per config.
    private static RenderType chromaticDirectType(String name, String key, Layer layer, int[] colors,
                                                  VertexFormat.Mode mode, RenderStateShard.CullStateShard cull,
                                                  RenderStateShard.DepthTestStateShard depthTest,
                                                  RenderStateShard.LayeringStateShard layering, float scaleU,
                                                  float scaleV, ResourceLocation palette) {
        final float seedX = ChromaticTextureBaker.seedX(layer), seedY = ChromaticTextureBaker.seedY(layer);
        final float count = Math.min(colors.length, CustomGlint.MAX_COLORS_PER_LAYER);
        return RenderType.create(
                MOD_ID + ":" + name + "|" + key.hashCode(),
                DefaultVertexFormat.POSITION_TEX,
                mode,
                256,
                false,
                false,
                RenderType.CompositeState.builder()
                        .setShaderState(CHROMATIC_DIRECT_SHADER_SHARD)
                        .setTextureState(new TextureStateShard(palette, false, false) {
                            @Override public void setupRenderState() {
                                float[] flow = CHROMA_MOTION;
                                ChromaticTextureBaker.motion(layer, flow);
                                if (uChromaSeed != null) uChromaSeed.set(seedX, seedY);
                                if (uChromaFlow != null) uChromaFlow.set(flow[0], flow[1], flow[2], flow[3]);
                                if (uChromaParams != null) uChromaParams.set(count, flow[4]);
                                RenderSystem.setShaderTexture(1, palette);
                                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
                            }
                            @Override public void clearRenderState() {
                                super.clearRenderState();
                                RenderSystem.setShaderTexture(1, 0);
                                RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
                            }
                        })
                        .setWriteMaskState(COLOR_WRITE)
                        .setCullState(cull)
                        .setDepthTestState(depthTest)
                        .setLayeringState(layering)
                        .setTransparencyState(GLINT_TRANSPARENCY)
                        .setTexturingState(new TexturingStateShard(MOD_ID + ":" + name + "_texturing|" + key.hashCode(),
                                () -> setChromaticMatrix(layer, scaleU, scaleV), RenderSystem::resetTextureMatrix))
                        .createCompositeState(false));
    }

    // Blend note: every glint RenderType here pairs GLINT_TRANSPARENCY with a shader whose JSON declares
    // that same blend: customglint:glint for the texture glints, customglint:chromatic for these. Neither may
    // bind vanilla's rendertype_glint, and neither may drop its "blend" section. Why:
    //
    // ShaderInstance.apply() calls blend.apply() from inside the draw (BufferUploader.drawWithShader), i.e.
    // after setupRenderState ran the transparency shard, so the shader's declared blend overrides the
    // RenderType's. BlendMode.apply() then compares against a static lastApplied and no-ops when it equals()
    // it, so the effective blend depends on which shader drew last, globally. Two ways that bites:
    //   - No "blend" section parses to BlendMode() with opaque=true, whose apply() calls disableBlend(). A
    //     glint drawn with blend off replaces the item surface instead of adding to it: the item reads as a
    //     solid glint-coloured silhouette with its texture gone. That was the "chromatic fills, but only if a
    //     texture glint drew first this frame" bug: the glint pinned lastApplied non-opaque, so chromatic's
    //     opaque mode flipped it back and disabled blend.
    //   - Vanilla's rendertype_glint declares srcalpha/1-srcalpha, so binding it overrides our additive with
    //     an alpha blend on some draws but not others, purely by draw order.
    // Declaring the shard's exact blend (blendFuncSeparate(SRC_COLOR, ONE, ZERO, ONE) -> srccolor/one +
    // srcalpha zero/one) on both shaders makes apply() either a no-op, leaving the shard's state, or a
    // re-apply of that identical state: same GL either way, in any draw order.
    //
    // Note lastApplied is static and not GL state, so a GL probe in a RenderType shard reads perfectly correct
    // blend right up to the broken draw. Do not go looking for this class of bug there.

    // noise UV scale for armor, elytra, horse armor and entity bodies
    private static final float CHROMATIC_MODEL_UV_SCALE = 8.0f;

    // The slime outer shell is the one surface a glint cannot simply draw onto. Its rules are in
    // buildHorseArmorGlint; the short version is LINES bucket (on top of the shell), LEQUAL + a lift to clear the
    // shell's coplanar depth, CULL so the lift doesn't flicker, and never a depth write.
    //
    // No colour boost for the shell glint: it draws on top of the shell, so nothing attenuates it, and a boost
    // clamped at 1 saturates bright colours without brightening them. A dim shell glint means something is
    // eating it; find that.
    //
    // TRIED (do not retry): replacing this whole scheme with a stencil two-pass: mask the shell's visible
    // pixels in OPAQUE_DECAL, then draw the glint in the LINES bucket with NO_DEPTH_TEST + stencil EQUAL, so it
    // lands on top of the shell undimmed. Dropping the depth write cost the view-independent self-occlusion this
    // RT's COLOR_DEPTH_WRITE provides, and produced exactly what the note above predicts: every face visible
    // from every side, plus angle-dependent dropout. The stencil mark is not a substitute for the depth write.
    //
    // (That note predates CULL. Its "every face visible from every side" was NO_CULL competing with itself, which
    // culling settles, so the two-pass is no longer structurally doomed. It is still not worth retrying: a stencil
    // route needs a reserved value, and nextStencilSlot() already hands outlines 1..255 across the whole byte with
    // mount armor holding 0x80, so a third consumer means bit-per-item isolation. The lift needs no stencil.)

    // How far the shell glint rides toward the camera, as a view-space scale, and the one knob for this surface.
    // It has to clear the shell's own depth, and the number is set by a shader pack rather than by us.
    //
    // Complementary Reimagined pulls slimes toward the camera in its entity program (gbuffers_entities.glsl):
    //     } else if (entityId == 50084) { // Slime, Chicken
    //         gl_Position.z -= 0.00015;
    //     }
    // gated on FLICKERING_FIX, which its common.glsl defines unconditionally, with entity.50084=slime chicken in
    // entity.properties. The shell picks that shift up. Our glint goes through gbuffers_armor_glint, a bare
    // ftransform() with no such mutation, so the shell lands in front of the glint and LEQUAL loses every fragment.
    // BSL, Bliss and Photon have no gl_Position.z mutation at all, which is the whole reason this was ever a
    // Complementary-only bug. Nothing about Iris ignoring VIEW_OFFSET_Z_LAYERING was true: the shard works fine
    // there, it was just outgunned 6 to 1. Any note claiming that shard is "a no-op under Iris" is measuring this.
    //
    // Both pushes are the same shape, which is what makes one constant enough. The pack's is dz_ndc = -1.5e-4/|z|,
    // and a view-space scale S gives dz_ndc = 2n*(S-1)/|z| with 2n = 0.1 (the far plane cancels out of 2fn/(f-n),
    // so render distance is irrelevant). Beating it needs (1-S) > 1.5e-3. Vanilla VIEW_OFFSET_Z_LAYERING's
    // 0.99975586 manages only 2.4e-5 of ndc against the pack's 1.5e-4, hence the 6x shortfall. 0.997 gives 3.0e-4,
    // i.e. 2x margin, and matched shape holds that margin at every range.
    //
    // Cost: the glint rides (1-S)*|z| = 0.003*|z| blocks toward the camera, so ~0.03 blocks at 10 and 0.3 at 100,
    // and draws 0.3% smaller on screen. Both are sub-pixel on a slime. Lower S if some pack shifts slimes harder,
    // raise it toward 1 if a glint bleeds through a wall.
    private static final float SHELL_GLINT_LIFT_SCALE = 0.997f;

    // Vanilla's VIEW_OFFSET_Z_LAYERING with a bigger scale, for the reason above. A view-space scale, not a
    // glDepthRange squeeze: the pack's push scales with distance, so a flat window-depth bias would be too small
    // up close and bleed through walls far away. This one tracks it.
    private static final RenderStateShard.LayeringStateShard SHELL_GLINT_LIFT_LAYERING =
            new RenderStateShard.LayeringStateShard("customglint_shell_glint_lift",
                    () -> {
                        PoseStack stack = RenderSystem.getModelViewStack();
                        stack.pushPose();
                        stack.scale(SHELL_GLINT_LIFT_SCALE, SHELL_GLINT_LIFT_SCALE, SHELL_GLINT_LIFT_SCALE);
                        RenderSystem.applyModelViewMatrix();
                    },
                    () -> {
                        RenderSystem.getModelViewStack().popPose();
                        RenderSystem.applyModelViewMatrix();
                    });

    // The buffer a chromatic layer's geometry goes into, the same as any glint type's. Public API, unused here.
    public static VertexConsumer chromaticWorldBuffer(MultiBufferSource src, RenderType crt) {
        return glintBuffer(src, crt);
    }

    // isItem mirrors forGlint's atlas-calibrated scale, so the slick's density matches the texture glints.
    public static RenderType forChromaticGlint(Data glint, int layerIdx, boolean isItem) {
        if (chromaticShader == null) return null;
        // Flat item: uvScale = atlasW/16 (per-axis atlasH/16) cancels the block-atlas sprite compression so a
        // 16px sprite spans patternScale UV units, so GUI and world match. 3D items (trident) keep uvScale 1.0.
        float scaleU = 1.0f, scaleV = 1.0f;
        if (isItem) {
            TextureAtlas atlas = Minecraft.getInstance().getModelManager().getAtlas(TextureAtlas.LOCATION_BLOCKS);
            scaleU = atlas.width / 16.0f;
            scaleV = atlas.height / 16.0f;
        }
        return chromaticRT(glint.layers()[layerIdx], isItem ? "item|true" : "item|false", layerIdx, scaleU, scaleV, NO_LAYERING);
    }

    // EQUAL plus VIEW_OFFSET_Z_LAYERING, matching armorCutoutNoCull.
    public static RenderType forChromaticArmorGlint(Data glint, int layerIdx) {
        if (chromaticShader == null) return null;
        return chromaticRT(glint.layers()[layerIdx], "armor", layerIdx, CHROMATIC_MODEL_UV_SCALE, CHROMATIC_MODEL_UV_SCALE,
                VIEW_OFFSET_Z_LAYERING);
    }

    // EQUAL plus NO_LAYERING, matching entityCutoutNoCull.
    public static RenderType forChromaticEntityGlint(Data glint, int layerIdx) {
        if (chromaticShader == null) return null;
        return chromaticRT(glint.layers()[layerIdx], "entity", layerIdx, CHROMATIC_MODEL_UV_SCALE, CHROMATIC_MODEL_UV_SCALE,
                NO_LAYERING);
    }

    // forMountArmorGlint's stencil test (see forMountArmorStencilMask). armorTex isn't read; it keeps the call sites
    // symmetric with forMountArmorStencilMask.
    public static RenderType forChromaticMountArmorGlint(Data glint, int layerIdx, ResourceLocation armorTex) {
        if (chromaticShader == null) return null;
        return chromaticRT(glint.layers()[layerIdx], "mount", layerIdx, CHROMATIC_MODEL_UV_SCALE, CHROMATIC_MODEL_UV_SCALE,
                MOUNT_ARMOR_GLINT_TEST_LAYERING);
    }

    // Chromatic armor-decoration glint for the shader-pack path (Epic Knights). Mirrors
    // EpicKnightsGlintRT.forDecorationGlintShader exactly: EQUAL depth against the decoration depth
    // pre-pass, no layering (the pre-pass writes raw projected depth, so both compare raw depths and match), and
    // the LINES-bucket late tag so it flushes after the decoration's own depth lands under FullyBuffered.
    public static RenderType forChromaticDecorationGlint(Data glint, int layerIdx) {
        if (chromaticShader == null) return null;
        return chromaticRT(glint.layers()[layerIdx], "ek-deco-sh", layerIdx, CHROMATIC_MODEL_UV_SCALE,
                CHROMATIC_MODEL_UV_SCALE, NO_LAYERING, VertexFormat.Mode.QUADS, false, true);
    }

    // Chromatic armor-decoration glint for the stencil paths (Epic Knights, shaders off / no shader mod).
    // layering carries the decoration's stencil-slot EQUAL test; the caller caches the result and registers
    // the fixed buffer, matching the texture-glint factories beside it in EK.
    //
    // Uncached, unlike every other chromatic RT. EK bakes a fresh nextStencilSlot() into
    // layering every frame, so the key moves with slot allocation order: through BY_CHROMATIC, an
    // LRU capped at CHROMATIC_CACHE_CAP whose eviction recycles the RT's builder, that rebuilds
    // RenderTypes every frame on the hot path.
    //
    // LEQUAL rather than the EQUAL the built-in chromatic RTs use: EK's decoration depth misses EQUAL by an FP
    // epsilon, which is why the stencil exists at all (see EpicKnightsGlintRT's header). The stencil does the
    // trimming here, not the depth func.
    public static RenderType buildChromaticStencilGlint(Layer layer, String key,
                                                        RenderStateShard.LayeringStateShard layering) {
        if (chromaticShader == null) return null;
        return chromaticType("custom_chromatic_stencil", key, layer, chromaticColors(layer.colors()),
                VertexFormat.Mode.QUADS, NO_CULL, LEQUAL_DEPTH_TEST, layering,
                CHROMATIC_MODEL_UV_SCALE, CHROMATIC_MODEL_UV_SCALE, null);
    }

    public static RenderType forChromaticEntityGlintTriangles(Data glint, int layerIdx) {
        if (chromaticShader == null) return null;
        return chromaticRT(glint.layers()[layerIdx], "entity", layerIdx, CHROMATIC_MODEL_UV_SCALE, CHROMATIC_MODEL_UV_SCALE,
                NO_LAYERING, VertexFormat.Mode.TRIANGLES, false, false);
    }

    // The slime shell's variant, the same state as forEntityGlintTranslucent.
    public static RenderType forChromaticEntityGlintTranslucent(Data glint, int layerIdx, boolean triangles) {
        if (chromaticShader == null) return null;
        return chromaticRT(glint.layers()[layerIdx], "entity", layerIdx, CHROMATIC_MODEL_UV_SCALE, CHROMATIC_MODEL_UV_SCALE,
                NO_LAYERING, triangles ? VertexFormat.Mode.TRIANGLES : VertexFormat.Mode.QUADS, true, false);
    }

    public static RenderType forChromaticWornTranslucentGlint(Data glint, int layerIdx) {
        if (chromaticShader == null) return null;
        return chromaticRT(glint.layers()[layerIdx], "entity", layerIdx, CHROMATIC_MODEL_UV_SCALE, CHROMATIC_MODEL_UV_SCALE,
                NO_LAYERING, VertexFormat.Mode.QUADS, false, true);
    }

    public static RenderType forArmorGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        return textureGlint(BY_ARMOR_GLINT, 0, CustomGlintRenderer::buildArmorGlint, glint, layerIdx, frameColor, colorIdx);
    }

    private static GlintRT buildArmorGlint(Layer layer, int layerIdx, int ci, int variant) {
        String key = glintKeyString("armor|", layer, ci, layerIdx, "");
        // armorCutoutNoCull draws with VIEW_OFFSET_Z_LAYERING (polygonOffset -1,-10), writing depth as D-ε.
        // Match it: EQUAL depth + the same layering so the glint tests at D-ε too. LEQUAL is visible but bleeds
        // through transparent cutout holes; EQUAL without the layering tests at raw D and the glint disappears.
        return buildModelGlint(MOD_ID + ":custom_armor_glint|" + key.hashCode(), key, layer, ci, EQUAL_DEPTH_TEST,
                VIEW_OFFSET_Z_LAYERING, 1.0f);
    }

    // A vanilla trim is drawn on the armor's own geometry at the armor's own depth, so depth alone can't tell a
    // trim texel from an armor texel, and the armor's own glint lands on the trim too. The cover draws the trim
    // again after the armor glint has flushed, as vanilla draws it plus a polygon offset, so the trim's texels are
    // the trim's colors again whatever glint went over them, and their depth is pulled a hair nearer. The trim
    // glint's EQUAL test, drawn with the same offset, then passes on the trim alone.
    //
    // TRIED: a depth-only mask under the trim before the armor glint, so the armor glint's EQUAL test failed
    // there. The armor glint still showed on the trim in game, and the mask only went down for a piece whose
    // trim had a glint of its own. Covering after the glint doesn't depend on the armor glint's depth at all.
    //
    // TRIED: pulling nearer by scaling the modelview by 0.9995, past vanilla's 0.99975586. In the world that is
    // a scale toward the camera, but the inventory's player preview is orthographic and its modelview is
    // translated to z -11000 first, so the scale moved half the model away from the viewer and the trim glint
    // only showed with the character turned one way. A polygon offset moves depth alone, under any projection.
    // On top of vanilla's own scale, so the geometry lands exactly where the trim drew.
    //
    // TRIED: polygonOffset(-1, -10). The -1 factor scales with a face's depth slope, which under the
    // inventory preview's orthographic projection is huge on faces seen edge-on, so the trim on the back of
    // the armor came through the body in front of it. Units alone are a fixed step of the depth buffer's
    // resolution: the cover and the trim glint are the trim's own triangles, so they still clear it, and
    // nothing else moves.
    private static final float TRIM_OFFSET_UNITS = -10.0f;
    private static final float VANILLA_VIEW_OFFSET_SCALE = 0.99975586f;
    private static final RenderStateShard.LayeringStateShard TRIM_LIFT_LAYERING =
            new RenderStateShard.LayeringStateShard("customglint_trim_lift",
                    () -> {
                        PoseStack stack = RenderSystem.getModelViewStack();
                        stack.pushPose();
                        stack.scale(VANILLA_VIEW_OFFSET_SCALE, VANILLA_VIEW_OFFSET_SCALE, VANILLA_VIEW_OFFSET_SCALE);
                        RenderSystem.applyModelViewMatrix();
                        RenderSystem.polygonOffset(0.0f, TRIM_OFFSET_UNITS);
                        RenderSystem.enablePolygonOffset();
                    },
                    () -> {
                        RenderSystem.polygonOffset(0.0f, 0.0f);
                        RenderSystem.disablePolygonOffset();
                        RenderSystem.getModelViewStack().popPose();
                        RenderSystem.applyModelViewMatrix();
                    });
    private static RenderType trimCover;
    private static final Map<GlintKey, GlintRT> BY_TRIM_GLINT = boundedGlintCache();

    // Sheets.armorTrimsSheet (armorCutoutNoCull on the trims atlas) with TRIM_LIFT_LAYERING in place of
    // VIEW_OFFSET_Z_LAYERING. Fed through the trim sprite's wrap with vanilla's renderTrim arguments, so it
    // comes out the same colors and light as the trim under it.
    public static RenderType forTrimCover() {
        if (trimCover == null) {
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
            // After the armor glint, before the trim glint, in the shader mod's batched flush. Not LINES with the
            // trim glints: see IrisBridge.tagAfterDecals for the 40 ms that cost.
            IrisBridge.tagAfterDecals(trimCover);
        }
        registerFixedBuffer(trimCover);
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
            GlintProfiler.count(GlintProfiler.Stat.RT_BUILD);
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

    // forArmorGlint with TRIM_LIFT_LAYERING instead of VIEW_OFFSET_Z_LAYERING, so EQUAL lands on the cover's depth.
    public static RenderType forTrimGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        return textureGlint(BY_TRIM_GLINT, 0, CustomGlintRenderer::buildTrimGlint, glint, layerIdx, frameColor, colorIdx);
    }

    private static GlintRT buildTrimGlint(Layer layer, int layerIdx, int ci, int variant) {
        String key = glintKeyString("trim|", layer, ci, layerIdx, "");
        GlintRT g = buildModelGlint(MOD_ID + ":custom_trim_glint|" + key.hashCode(), key, layer, ci, EQUAL_DEPTH_TEST,
                TRIM_LIFT_LAYERING, 1.0f);
        tagAsLateRenderForShaders(g.rt());
        return g;
    }

    public static RenderType forChromaticTrimGlint(Data glint, int layerIdx) {
        if (chromaticShader == null) return null;
        return chromaticRT(glint.layers()[layerIdx], "trim", layerIdx, CHROMATIC_MODEL_UV_SCALE, CHROMATIC_MODEL_UV_SCALE,
                TRIM_LIFT_LAYERING, VertexFormat.Mode.QUADS, false, true);
    }

    // The same trick on the item: its trim is a generated layer (a trims/items/ sprite) whose faces lie on the armor
    // layer's, so the cover draws the trim's quads again from the block atlas, cut out so only its opaque texels
    // count, pulled nearer, and the trim glint's EQUAL test passes on those alone. The pull is the polygon offset
    // only. The worn trim's modelview scale moves a GUI icon sideways by a fraction of a pixel, which the cover
    // would show as a seam against the trim under it.
    private static final RenderStateShard.LayeringStateShard ITEM_TRIM_LIFT_LAYERING =
            new RenderStateShard.LayeringStateShard("customglint_item_trim_lift",
                    () -> {
                        RenderSystem.polygonOffset(0.0f, TRIM_OFFSET_UNITS);
                        RenderSystem.enablePolygonOffset();
                    },
                    () -> {
                        RenderSystem.polygonOffset(0.0f, 0.0f);
                        RenderSystem.disablePolygonOffset();
                    });
    private static RenderType itemTrimCover, itemTrimDepthCover;
    private static final Map<GlintKey, GlintRT> BY_ITEM_TRIM_GLINT = boundedGlintCache();

    // entityCutout on the block atlas, where the item trim sprites live, with ITEM_TRIM_LIFT_LAYERING. Permanent, so
    // it flushes after the item's own glint (which then can't show on the trim) and before the trim glint.
    //
    // A piece with no glint or foil of its own (overGlint false) has nothing on its trim to paint over, so its cover
    // only leaves the lifted depth: position_tex with the colour mask off, which takes the block GlintQuads staged
    // for the trim glint layers. Vanilla's putBulkData into the entity cover was 26 of 150 render-thread samples and
    // 304 KB a frame for 90 such icons (JFR, 2026-12-13). The depth cover is only for where our own program draws, so
    // a pack's level pass gets the entity cover. position_tex drops a texel at alpha 0 where entityCutout drops it
    // under 0.1.
    //
    // Both types are made, registered and adopted into src together, whichever one is asked for. One that got its
    // builder after the first trim glint type would flush behind it.
    public static RenderType forItemTrimCover(MultiBufferSource src, boolean overGlint) {
        if (itemTrimCover == null) {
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
            IrisBridge.tagAfterDecals(itemTrimDepthCover);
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
            IrisBridge.tagAfterDecals(itemTrimCover);
        }
        registerFixedBuffer(itemTrimCover);
        registerFixedBuffer(itemTrimDepthCover);
        adopt(src, itemTrimCover);
        adopt(src, itemTrimDepthCover);
        return overGlint || irisShouldOverrideShaders() ? itemTrimCover : itemTrimDepthCover;
    }

    // forGlint's flat item glint with ITEM_TRIM_LIFT_LAYERING, so EQUAL lands on the item trim cover's depth.
    public static RenderType forItemTrimGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        return textureGlint(BY_ITEM_TRIM_GLINT, 0, CustomGlintRenderer::buildItemTrimGlint, glint, layerIdx, frameColor, colorIdx);
    }

    private static GlintRT buildItemTrimGlint(Layer layer, int layerIdx, int ci, int variant) {
        String key = glintKeyString("itemtrim|", layer, ci, layerIdx, "");
        TextureAtlas atlas = Minecraft.getInstance().getModelManager().getAtlas(TextureAtlas.LOCATION_BLOCKS);
        float scaleU = 8.0f * atlas.width / 1024.0f, scaleV = 8.0f * atlas.height / 512.0f;
        int phase = Math.max(ci, 0);
        GlintRT g = buildGlintRT(MOD_ID + ":custom_item_trim_glint|" + key.hashCode(), key, layer, ci, VertexFormat.Mode.QUADS,
                NO_CULL, EQUAL_DEPTH_TEST, ITEM_TRIM_LIFT_LAYERING, MOD_ID + ":custom_item_trim_glint_texturing",
                () -> setItemScrollMatrix(layer, phase, scaleU, scaleV));
        tagAsLateRenderForShaders(g.rt());
        return g;
    }

    public static RenderType forChromaticItemTrimGlint(Data glint, int layerIdx) {
        if (chromaticShader == null) return null;
        TextureAtlas atlas = Minecraft.getInstance().getModelManager().getAtlas(TextureAtlas.LOCATION_BLOCKS);
        return chromaticRT(glint.layers()[layerIdx], "itemtrim", layerIdx, atlas.width / 16.0f, atlas.height / 16.0f,
                ITEM_TRIM_LIFT_LAYERING, VertexFormat.Mode.QUADS, false, true);
    }

    public static RenderType forEntityGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        return forHorseArmorGlint(glint, layerIdx, frameColor, colorIdx);
    }

    // Epic Fight's triangle-list meshes. Only the primitive mode differs from forEntityGlint.
    public static RenderType forEntityGlintTriangles(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        return forHorseArmorGlint(glint, layerIdx, frameColor, colorIdx, VertexFormat.Mode.TRIANGLES, false);
    }

    // The slime's outer shell under a shader pack (see buildHorseArmorGlint).
    //
    // Both halves of this were shipped separately and both failed. Drawing before the shell (OPAQUE_DECAL)
    // gave a stable depth reference and a glint too dim to see. Nudging depth in front of the shell made it
    // bright and erased the shell on BSL, Bliss and Proton. They are the same mechanism pulling opposite ways,
    // and drawing late is what stops having to choose.
    public static RenderType forEntityGlintTranslucent(Data glint, int layerIdx, float[] frameColor, int colorIdx,
                                                       boolean triangles) {
        return forHorseArmorGlint(glint, layerIdx, frameColor, colorIdx,
                triangles ? VertexFormat.Mode.TRIANGLES : VertexFormat.Mode.QUADS, true);
    }

    // A translucent piece on a wearer under a shader pack. It flushes in the LINES bucket like the slime shell's
    // glint, so the piece can't paint over it, but keeps EQUAL with no lift. The shell's LEQUAL and lift pass wherever
    // nothing nearer was drawn, and an armor texture is mostly empty: the slime set's three nested layers discard most
    // of their texels, write no depth there, and the glint landed on the skin behind them. The lift only exists to
    // beat Complementary's depth push on the slime entity itself, which a piece on another wearer never gets.
    public static RenderType forWornTranslucentGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        return textureGlint(BY_HORSE_ARMOR_GLINT, 4, CustomGlintRenderer::buildHorseArmorGlint, glint, layerIdx, frameColor, colorIdx);
    }

    // Entity bodies draw with entityCutoutNoCull, which has no polygon offset, so forArmorGlint's
    // VIEW_OFFSET_Z_LAYERING would leave the glint invisible. EQUAL + NO_LAYERING matches.
    public static RenderType forHorseArmorGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        return forHorseArmorGlint(glint, layerIdx, frameColor, colorIdx, VertexFormat.Mode.QUADS, false);
    }

    private static RenderType forHorseArmorGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx,
                                                 VertexFormat.Mode mode, boolean lateForShaders) {
        return textureGlint(BY_HORSE_ARMOR_GLINT, (mode == VertexFormat.Mode.TRIANGLES ? 2 : 0) | (lateForShaders ? 1 : 0), CustomGlintRenderer::buildHorseArmorGlint, glint, layerIdx, frameColor, colorIdx);
    }

    private static GlintRT buildHorseArmorGlint(Layer layer, int layerIdx, int ci, int variant) {
        VertexFormat.Mode mode = (variant & 2) != 0 ? VertexFormat.Mode.TRIANGLES : VertexFormat.Mode.QUADS;
        boolean lateForShaders = (variant & 1) != 0;
        boolean lateBucket = (variant & 4) != 0;
        String key = glintKeyString("horse|", layer, ci, layerIdx, "|" + mode + "|" + (lateForShaders ? "late" : lateBucket ? "lb" : ""));
        int phase = Math.max(ci, 0);
        // lateForShaders is the slime's outer shell (entity_translucent), under a pack only. It flushes in the
        // LINES bucket, after the shell, so the shell can't paint over the glint and dim it. The cost is the depth
        // reference: LEQUAL against the shell's own coplanar depth lands behind it and vanishes, which the lift
        // (SHELL_GLINT_LIFT_SCALE; vanilla's VIEW_OFFSET_Z_LAYERING is 6x too small) buys back. World occlusion
        // still comes free, since terrain and bodies in front of the slime sit in the same buffer.
        //
        // A lift is only safe because this RT writes no depth (COLOR_WRITE, like every glint). The shard version
        // erased the shell precisely because it ran in OPAQUE_DECAL with a depth write, in front of the shell, so
        // the shell failed its own LEQUAL against our lifted depth. Never pair a lift with a depth write again.
        //
        // CULL is what makes the lift work, and the pair only works together. A lift was tried alone and
        // flickered: with NO_CULL the shell's near and far faces rasterise the same pixel and compete for the
        // LEQUAL, so the winner flips as the camera orbits. Dropping the far faces leaves one fragment per pixel
        // and the compare is settled by geometry instead of submission order. Convex cube, so culling is its
        // self-occlusion. CULL was also tried alone and "killed far-away glint", which is the lift's job to fix.
        //
        // Opaque glint keeps NO_CULL, EQUAL and NO_LAYERING.
        GlintRT g = buildGlintRT(MOD_ID + ":custom_horse_armor_glint|" + key.hashCode(), key, layer, ci, mode,
                lateForShaders ? CULL : NO_CULL,
                lateForShaders ? LEQUAL_DEPTH_TEST : EQUAL_DEPTH_TEST,
                lateForShaders ? SHELL_GLINT_LIFT_LAYERING : NO_LAYERING,
                MOD_ID + ":custom_horse_armor_glint_texturing",
                () -> setModelScrollMatrix(layer, phase, 1.0f));
        // LINES is the last bucket the shader mod flushes, after the GENERAL_TRANSPARENT one the shell draws in,
        // so the glint lands on top of the shell rather than underneath it. That ordering is where the brightness
        // comes from, and it replaces an OPAQUE_DECAL tag that bought a stable depth reference and paid in
        // overdraw.
        if (lateForShaders || lateBucket) tagAsLateRenderForShaders(g.rt());
        return g;
    }

    // Stencil-mask write RT for mount armor (vanilla horse barding, IaF dragon / hippogryph / hippocampus). The
    // armor is drawn with the whole mount model and an alpha-cutout armor texture, so an EQUAL-depth glint passes
    // on every face of the mount. This draws that model with the armor texture through entity-cutout's alpha
    // discard and writes stencil bit 0x80 at opaque texels, which forMountArmorGlint tests. The
    // GL state lives in the layering shard so it holds across BufferSource flushes.
    //
    // Outline slots (nextStencilSlot, 1..255) can set 0x80 too, so the mask clears that bit across
    // the framebuffer at setup and reads and writes only it.
    public static RenderType forMountArmorStencilMask(ResourceLocation tex) {
        RenderType cached = BY_MOUNT_ARMOR_MASK.computeIfAbsent(tex, t -> RenderType.create(
                MOD_ID + ":mount_armor_mask|" + t.toString().hashCode(),
                DefaultVertexFormat.NEW_ENTITY,
                VertexFormat.Mode.QUADS,
                256, false, false,
                RenderType.CompositeState.builder()
                        .setShaderState(RENDERTYPE_ENTITY_CUTOUT_NO_CULL_SHADER)
                        .setTextureState(new TextureStateShard(t, false, false))
                        .setCullState(NO_CULL)
                        .setDepthTestState(LEQUAL_DEPTH_TEST)
                        .setWriteMaskState(NO_WRITE)
                        .setLayeringState(MOUNT_ARMOR_MASK_LAYERING)
                        .createCompositeState(false)));
        registerFixedBuffer(cached);
        return cached;
    }

    private static final RenderStateShard.LayeringStateShard MOUNT_ARMOR_MASK_LAYERING =
        new RenderStateShard.LayeringStateShard(
                "custom_glint_mount_armor_mask",
                () -> {
                    Minecraft.getInstance().getMainRenderTarget().enableStencil();
                    GL11.glEnable(GL11.GL_STENCIL_TEST);
                    GL11.glClearStencil(0);
                    if (CustomGlintRenderer.pendingFrameStencilClear) {
                        GL11.glStencilMask(0xFF);
                        GL11.glClear(GL11.GL_STENCIL_BUFFER_BIT);
                        CustomGlintRenderer.pendingFrameStencilClear = false;
                    } else {
                        GL11.glStencilMask(0x80);
                        GL11.glClear(GL11.GL_STENCIL_BUFFER_BIT);
                    }
                    GL11.glStencilMask(0x80);
                    GL11.glStencilFunc(GL11.GL_ALWAYS, 0x80, 0x80);
                    GL11.glStencilOp(GL11.GL_KEEP, GL11.GL_KEEP, GL11.GL_REPLACE);
                },
                () -> {
                    GL11.glStencilMask(0xFF);
                    GL11.glStencilFunc(GL11.GL_ALWAYS, 0, 0xFF);
                    GL11.glStencilOp(GL11.GL_KEEP, GL11.GL_KEEP, GL11.GL_KEEP);
                    GL11.glDisable(GL11.GL_STENCIL_TEST);
                });

    // forHorseArmorGlint's state, with a layering that tests stencil bit 0x80 instead of NO_LAYERING, so only the
    // texels forMountArmorStencilMask marked draw.
    public static RenderType forMountArmorGlint(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        return textureGlint(BY_MOUNT_ARMOR_GLINT, 0, CustomGlintRenderer::buildMountArmorGlint, glint, layerIdx, frameColor, colorIdx);
    }

    private static GlintRT buildMountArmorGlint(Layer layer, int layerIdx, int ci, int variant) {
        String key = glintKeyString("mount|", layer, ci, layerIdx, "");
        return buildModelGlint(MOD_ID + ":custom_mount_armor_glint|" + key.hashCode(), key, layer, ci, EQUAL_DEPTH_TEST,
                MOUNT_ARMOR_GLINT_TEST_LAYERING, 1.0f);
    }

    private static final RenderStateShard.LayeringStateShard MOUNT_ARMOR_GLINT_TEST_LAYERING =
        new RenderStateShard.LayeringStateShard(
                "custom_glint_mount_armor_glint_test",
                () -> {
                    Minecraft.getInstance().getMainRenderTarget().enableStencil();
                    GL11.glEnable(GL11.GL_STENCIL_TEST);
                    GL11.glStencilMask(0x00);
                    GL11.glStencilFunc(GL11.GL_EQUAL, 0x80, 0x80);
                    GL11.glStencilOp(GL11.GL_KEEP, GL11.GL_KEEP, GL11.GL_KEEP);
                },
                () -> {
                    GL11.glStencilMask(0xFF);
                    GL11.glStencilFunc(GL11.GL_ALWAYS, 0, 0xFF);
                    GL11.glDisable(GL11.GL_STENCIL_TEST);
                });

    public static RenderType forGlint(Data glint, int layerIdx, float[] frameColor, boolean isItem, int colorIdx) {
        return textureGlint(BY_GLINT, isItem ? 1 : 0, CustomGlintRenderer::buildItemGlint, glint, layerIdx, frameColor, colorIdx);
    }

    private static GlintRT buildItemGlint(Layer layer, int layerIdx, int ci, int variant) {
        boolean isItem = variant == 1;
        String key = glintKeyString("", layer, ci, layerIdx, "|" + isItem);
        // A flat item scales 8.0 to match vanilla glint(). A 3D model (trident) uses 1.0 for visible detail;
        // vanilla entityGlint()'s 0.16 tiles too rarely for custom designs. 1024x512 is the vanilla block atlas the
        // 8.0 is calibrated against, so designs keep their aspect when another mod inflates the atlas. The dims are
        // read on a cache miss only, and the cache clears on resource reload.
        TextureAtlas atlas = Minecraft.getInstance().getModelManager().getAtlas(TextureAtlas.LOCATION_BLOCKS);
        float scaleU = isItem ? (8.0f * atlas.width / 1024.0f) : 1.0f;
        float scaleV = isItem ? (8.0f * atlas.height / 512.0f) : 1.0f;
        int phase = Math.max(ci, 0);
        return buildGlintRT(MOD_ID + ":custom_glint|" + key.hashCode(), key, layer, ci, VertexFormat.Mode.QUADS,
                NO_CULL, EQUAL_DEPTH_TEST, NO_LAYERING, MOD_ID + ":custom_glint_texturing",
                () -> setItemScrollMatrix(layer, phase, scaleU, scaleV));
    }

    public static int computeAnimatedColor(Data glint, int layerIdx) {
        return computeAnimatedColor(glint, layerIdx, 0.0f);
    }

    // phaseFraction shifts the loop by that part of a cycle (0.5 is half).
    public static int computeAnimatedColor(Data glint, int layerIdx, float phaseFraction) {
        Layer layer = glint.layers()[layerIdx];
        return animateColors(layer.colors(), layer.speed(), layer.interpolate(), phaseFraction);
    }

    public static int computeAnimatedGlowColor(int[] colors) {
        return computeAnimatedGlowColor(colors, 1.0f, true);
    }

    public static int computeAnimatedGlowColor(int[] colors, float speed, boolean interpolate) {
        return computeAnimatedGlowColor(colors, speed, interpolate, 0.0f);
    }

    public static int computeAnimatedGlowColor(int[] colors, float speed, boolean interpolate, float phaseFraction) {
        return animateColors(colors, speed, interpolate, phaseFraction);
    }

    // At speed 1, one second per colour.
    private static final float TICKS_PER_COLOR = 20.0f;

    private static int animateColors(int[] colors, float speed, boolean interpolate, float phaseFraction) {
        if (colors.length == 0) return 0xFFFFFFFF;
        if (colors.length == 1) return colors[0];
        if (!Float.isFinite(speed) || speed <= 0) speed = 1.0f;
        float totalTicks = (TICKS_PER_COLOR * colors.length) / speed;
        float t = (float) (GlintClock.ticks() % Math.max(1L, (long) totalTicks)) / totalTicks * colors.length;
        t += phaseFraction * colors.length;
        t = ((t % colors.length) + colors.length) % colors.length;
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

    // Set while a special or 3D item is re-rendered into the glow capture (ItemRendererMixin), so the nested
    // render's RETURN doesn't capture again and applyGlint hands back the bare recording buffer.
    public static final ThreadLocal<Boolean> IN_OUTLINE = ThreadLocal.withInitial(() -> false);

    // Half a cycle, so the glow ring is never the glint's colour at the same moment.
    public static final float GLOW_RING_PHASE_OFFSET = 0.5f;

    public static int resolveGlowColor(ItemStack stack) {
        int[] glow = CustomGlint.getGlowColors(stack);
        if (glow.length > 0)
            return computeAnimatedGlowColor(glow, CustomGlint.getGlowSpeed(stack),
                    CustomGlint.getGlowInterpolate(stack), GLOW_RING_PHASE_OFFSET);
        Data glint = CustomGlint.readCached(stack);
        return glint != null ? computeAnimatedColor(glint, 0, GLOW_RING_PHASE_OFFSET) : 0xFFFFFFFF;
    }

    // Armed at RenderTickEvent.START. The frame's first stencil-mask setup (mount armor, Epic Knights
    // decorations) clears the stencil buffer and unsets it.
    public static volatile boolean pendingFrameStencilClear = true;

    // Compat modules add their own texture releases here; clearTextures runs them.
    public static final List<Runnable> additionalReloadCleanup = new CopyOnWriteArrayList<>();

    // Run by beginGlintFrame before anything draws: for per-frame state a compat keeps between another mod's HEAD
    // and RETURN, which a render that threw would otherwise leave set.
    public static final List<Runnable> additionalFrameStart = new CopyOnWriteArrayList<>();

    private static final RenderStateShard.WriteMaskStateShard NO_WRITE =
            new RenderStateShard.WriteMaskStateShard(false, false);

    // Allocates a unique stencil value (1..255) per glint-mask call so overlapping decoration
    // glints (multiple Epic Knights decorations on one figure) don't share a stencil silhouette.
    private static int stencilSlotCounter = 0;

    public static int nextStencilSlot() {
        stencilSlotCounter++;
        if (stencilSlotCounter > 255) stencilSlotCounter = 1;
        return stencilSlotCounter;
    }

    public static void resetStencilSlots() { stencilSlotCounter = 0; }

    // For compat glint RTs that need the Oculus-no-pack-safe FBO binding (Epic Knights' decoration depth
    // pre-write under a shader pack).
    private static final int[] SAVED_FBO = new int[1];
    public static final RenderStateShard.OutputStateShard FORCE_MAIN_TARGET =
            new RenderStateShard.OutputStateShard("custom_glint_force_main_target",
                () -> {
                    SAVED_FBO[0] = GlStateManager._getInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
                    Minecraft.getInstance().getMainRenderTarget().bindWrite(false);
                },
                () -> {
                    GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, SAVED_FBO[0]);
                });

    private CustomGlintRenderer() { super("", () -> {}, () -> {}); }

    public static boolean isShaderPackActive() {
        if (!IrisBridge.installed()) return false;
        if (shaderPackFrame == glintFrame) return shaderPackInUse;
        shaderPackInUse = IrisBridge.packInUse();
        shaderPackFrame = glintFrame;
        return shaderPackInUse;
    }

    // The answer for the frame shaderPackFrame. Asked several times per glinted surface every frame; a pack
    // switched mid-frame shows from the next frame.
    private static volatile boolean shaderPackInUse;
    private static volatile int shaderPackFrame = -1;

    // The shader mod replaces the buffer-source pipeline whenever it's loaded, pack or no pack.
    public static boolean isShaderModInstalled() {
        return IrisBridge.installed();
    }

    @Nullable
    public static String currentPackName() {
        return IrisBridge.packName();
    }

    // Iris's live instance: copy it, don't keep it.
    @Nullable
    public static Matrix4f getShaderGbufferProjection() {
        return IrisBridge.gbufferProjection();
    }

    public static boolean isShaderHandPass() {
        if (!IrisBridge.installed()) return false;
        GlintProfiler.count(GlintProfiler.Stat.IRIS_CALL);
        return IrisBridge.handPass();
    }

    // RenderTypes already moved to the shader mod's last bucket (see IrisBridge.tagLines for why).
    private static final Set<RenderType> SHADER_TT_TAGGED =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    public static void tagAsLateRenderForShaders(RenderType rt) {
        if (rt == null || !SHADER_TT_TAGGED.add(rt)) return;
        IrisBridge.tagLines(rt);
    }

    public static boolean isInShadowPass() {
        if (!IrisBridge.installed()) return false;
        GlintProfiler.count(GlintProfiler.Stat.IRIS_CALL);
        return IrisBridge.shadowPass();
    }

    // True only between LevelRenderer.renderLevel HEAD and RETURN, i.e. while the 3D world (and the
    // entities in it) are being drawn. Set by LevelRendererMixin; reset each frame at RenderTick START.
    private static volatile boolean renderingWorld = false;

    public static boolean isRenderingWorld() { return renderingWorld; }

    public static void setRenderingWorld(boolean value) { renderingWorld = value; }

    // Worn pieces a compat module glints and rings itself, by teeing the mod's own draw (GeckoLib armor,
    // Mekanism's special armor). The vanilla armor layer still runs for them, and its re-render of the piece
    // would glint it again: through GeckoLib it ran the whole Geo render a second time, which the tee caught
    // too, so the layers were written three times; on Mekanism it glinted the plain armor model, which no
    // Mekanism piece is drawn with.
    private static final List<Predicate<ItemStack>> GLINTED_ELSEWHERE = new CopyOnWriteArrayList<>();

    // While test holds, the vanilla armor layer leaves the piece's glint, trim cover and glow ring to whoever draws it
    // (HumanoidArmorLayerMixin). Asked once per piece per frame, on the render thread.
    public static void addArmorGlintedElsewhere(Predicate<ItemStack> test) {
        GLINTED_ELSEWHERE.add(test);
    }

    public static boolean armorGlintedElsewhere(ItemStack stack) {
        for (int i = 0; i < GLINTED_ELSEWHERE.size(); i++) if (GLINTED_ELSEWHERE.get(i).test(stack)) return true;
        return false;
    }

    // Iris's own override-and-mask gate. See resolveGlintShader for why the glint asks this and not
    // isRenderingWorld.
    public static boolean irisShouldOverrideShaders() {
        if (!IrisBridge.installed()) return false;
        GlintProfiler.count(GlintProfiler.Stat.IRIS_CALL);
        return IrisBridge.shouldOverrideShaders();
    }
}
