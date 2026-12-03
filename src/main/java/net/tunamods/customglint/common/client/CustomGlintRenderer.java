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
import net.minecraft.Util;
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

import static net.tunamods.customglint.CustomGlintMod.MOD_ID;

import net.tunamods.customglint.common.CustomGlint.Data;
import net.tunamods.customglint.common.CustomGlint.Layer;

/**
 * Client-only rendering backend. Split out of {@link CustomGlint} so that the data-API class
 * remains loadable on dedicated servers (where {@link RenderStateShard} and other client classes
 * are absent). Mods bundling the api jar should call render-pipeline methods through this class;
 * NBT/data API stays on {@link CustomGlint}.
 *
 * <p>Naming: reflective handles and their one-shot lookup flags are UPPER_SNAKE like constants, because
 * they are written once at first use and read-only after; ordinary mutable state stays lowerCamel.
 */
public final class CustomGlintRenderer extends RenderStateShard {

    // Texture cache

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
        for (ChromaRT c : BY_CHROMATIC.values())            unregisterFixedBuffer(c.rt);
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
        grayPixels.clear(); // re-stashed by generateTexture when a design is next asked for
        ChromaticTextureBaker.release(); // baked slicks are re-created on demand at the next draw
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
        long lumSum = 0; // Σ lum×alpha, 0..255*255 per texel; feeds the design's mean energy (see envelopeDim)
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

    /** Sampler state every glint design is drawn with: REPEAT so {@code patternScale > 1} tiles, NEAREST
     *  because that is what the designs' look is calibrated against. The tinted copies
     *  ({@link #getTintedTexture}) have to match the greyscale originals here or they'd filter differently
     *  under a shader pack only. */
    private static void configureGlintSampler(DynamicTexture tex) {
        tex.bind();
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
    }

    // Pre-tinted design textures (shader-pack only)
    //
    // A texture glint is the greyscale design in Sampler0 times the layer's animated colour in ColorModulator,
    // and off-pack our own copy of vanilla's program multiplies the two (glint.fsh). Under a pack it doesn't:
    // Iris hands the draw to the pack's own gbuffers_armor_glint, and whether the colour survives is that
    // pack's business. Complementary and BSL multiply by gl_Color, which Iris feeds from ColorModulator, so
    // the split works. Photon's armor_glint samples gtexture and nothing else. gl_Color appears in neither of
    // its stages, so the colour is dropped and every glint renders greyscale. Nothing we can put in
    // ColorModulator fixes that; it is never read. Vanilla's glint carries no colour, so a pack leaving
    // gl_Color out of this program is a reasonable thing to write. Expect the next one to do it too.
    //
    // The one input every pack agrees on is the texture. So under a pack, bind a design that is ALREADY tinted
    // and leave ColorModulator white: same product the fragment computed before (tinted × white == greyscale ×
    // colour), so the packs that read gl_Color are unaffected and Photon gets the colour it was dropping.
    //
    // Gated on irisShouldOverrideShaders(), the same question resolveGlintShader() asks. Off-pack, and in the
    // GUI/HUD phase where our own program runs and reads ColorModulator correctly, none of this runs and the
    // draw is what it always was. That gate also keeps the cache down to what is on screen in the world rather
    // than every stack in an open chest.
    //
    // Baking the tint also gives the brightness calibration somewhere to live. See envelopeDim.

    /** One design's greyscale texels (ABGR, as {@link #generateTexture} packed them), its dimensions, and the
     *  under-pack brightness scalar {@link #envelopeDim} derived from its own coverage. */
    private record Gray(int[] px, int w, int h, float dim) {}

    // Vanilla's glint envelope
    //
    // Mean luminance of vanilla's enchanted_glint_item.png, measured off the 1.20.1 asset. Its peak is 0.66,
    // so it never goes near white. Packs that treat glint as emissive and amplify it are calibrated against
    // this texture, which makes it the only contract they all share.
    //
    // Our designs don't respect it: solid.png is mean 1.00, grid 0.63, crosshatch 0.54, and a dozen more sit
    // above vanilla with peaks pinned at 1.0. A pack tuned for vanilla is then handed up to 3x the energy it
    // expects, amplifies it as designed, and the item blows out to a solid slab with the texture lost
    // underneath. The pack is not wrong. So scale each design under a pack until its mean energy lands inside
    // vanilla's envelope, and a pack nobody here has tested is handled too, because our glint now looks like
    // the one it was tuned against.
    //
    // Deliberately measured against a vanilla asset rather than keyed on Iris.getCurrentPackName(): a table of
    // per-pack scalars was tried first and is not maintainable. Every new pack is a new entry, and the two
    // eyeballed numbers it held (0.6) turned out to be this envelope anyway. Don't reintroduce one.
    private static final float VANILLA_GLINT_MEAN = 0.36f;

    /** Under-pack brightness for a design of this mean energy: enough to bring it into vanilla's envelope,
     *  never more than 1.0. The clamp matters as much as the scale: sparse designs (sparkle at 0.05, ember at
     *  0.01) already sit far below vanilla, and scaling those up would blow a few scattered specks into
     *  something the design never meant to be. */
    private static float envelopeDim(float mean) {
        if (mean <= 0.0f) return 1.0f; // fully transparent or fully black design; nothing to scale
        return Math.min(1.0f, VANILLA_GLINT_MEAN / mean);
    }

    // Photon compat
    //
    // Photon is the one pack that consumes the glint texture through a raw power law, in
    // program/gbuffers_armor_glint.fsh:
    //     frag_color.rgb = (srgb_eotf_inv(armor_glint) * rec709_to_working_color) * ENCHANTMENT_GLINT_BRIGHTNESS;
    // srgb_eotf_inv is sRGB to linear, near enough pow(x, 2.2), and nothing walks it back. envelopeDim's scale is
    // linear, so the two compound instead of composing: a design dimmed to D reaches the screen at D^2.2, not D.
    // solid (D = 0.36) lands at 0.099 against vanilla's brightest texel at 0.66^2.2 = 0.40, i.e. 4x too dark, and
    // reads as no glint at all. Sparse designs clamp to D = 1.0, are untouched by the power law, and come out
    // vivid. That is the whole "some designs are dead, some are vivid" split, ordered by design density, and it
    // hits every glinted surface (items and armor as much as the slime shell).
    //
    // Pre-compensating with pow(D, 1/2.2) makes Photon's own pow(2.2) land the design at exactly D, which is the
    // scale every other pack already applies. This does not tune Photon to taste; it restores the intent.
    //
    // VANILLA_GLINT_MEAN's note bans keying on the pack name. What it bans is a table of EYEBALLED per-pack
    // scalars, which decays the moment a new pack ships. This is a different thing: one gate, an exponent read
    // out of that pack's own source, and derived arithmetic. Do not grow it into a table. If another pack looks
    // like it needs an entry, first check that it really does linearise without undoing it. BSL looks like it
    // qualifies and does not, because ALPHA_BLEND == 0 follows its pow(2.2) with a sqrt for a net pow(1.1).
    private static final double PHOTON_GLINT_GAMMA = 2.2;

    /** {@link #envelopeDim}'s scale, corrected for how the active pack consumes it. */
    private static float packCorrectedDim(float dim) {
        if (dim >= 1.0f) return dim; // an unscaled design survives any transfer function unchanged
        if (!packAppliesGlintGamma()) return dim;
        return (float) Math.pow(dim, 1.0 / PHOTON_GLINT_GAMMA);
    }

    private static volatile String PACK_GAMMA_LAST_NAME = null;
    private static volatile boolean PACK_GAMMA_LAST_RESULT = false;

    /** True while the active pack raises the glint texture to a power and leaves it there. Photon only. */
    private static boolean packAppliesGlintGamma() {
        String name = currentPackName();
        if (name == null) return false;
        if (!name.equals(PACK_GAMMA_LAST_NAME)) { // recomputed only when the pack actually changes
            PACK_GAMMA_LAST_NAME = name;
            PACK_GAMMA_LAST_RESULT = name.toLowerCase(Locale.ROOT).contains("photon");
        }
        return PACK_GAMMA_LAST_RESULT;
    }

    private static final Map<ResourceLocation, Gray> grayPixels = new HashMap<>();

    private static final class Tinted {
        final ResourceLocation loc;
        final DynamicTexture tex;
        int lastColor = -1; // packed premultiplied colour last uploaded; -1 = nothing uploaded yet
        int frame;          // glintFrame it was last bound in
        Tinted(ResourceLocation loc, DynamicTexture tex) { this.loc = loc; this.tex = tex; }
    }

    /** One tinted design per glint RenderType key. Bounded for the same reason the model-path RT caches are:
     *  a scene of many differently-coloured glints would otherwise grow one texture per config for the whole
     *  session. Access-ordered LRU; eviction frees the texture rather than orphaning it. */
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

    /**
     * Bind Sampler0 and ColorModulator for one texture-glint draw: a pre-tinted design and a white modulator
     * under a shader pack, the greyscale design and the colour itself everywhere else. {@code boost} scales the
     * colour on the way in, clamped to 1, so it can only lift a colour that is not already saturated.
     */
    public static void bindGlintTexture(String key, ResourceLocation design, float[] holder, float boost) {
        float r = Math.min(1.0f, holder[0] * boost);
        float g = Math.min(1.0f, holder[1] * boost);
        float b = Math.min(1.0f, holder[2] * boost);
        ResourceLocation tinted = irisShouldOverrideShaders()
                ? getTintedTexture(key, design, r, g, b, holder[3]) : null;
        if (tinted != null) {
            RenderSystem.setShaderTexture(0, tinted);
            RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        } else {
            RenderSystem.setShaderTexture(0, getTexture(design));
            RenderSystem.setShaderColor(r, g, b, holder[3]);
        }
    }

    public static void bindGlintTexture(String key, ResourceLocation design, float[] holder) {
        bindGlintTexture(key, design, holder, 1.0f);
    }

    /**
     * The design tinted by this colour, re-uploading only when the colour actually moves: a static or
     * simultaneous layer pays one upload and then nothing, a sequential one pays a 64×64 multiply per frame.
     * Null if the design never generated, which sends the caller back to the greyscale path.
     *
     * <p>The colour is scaled by the design's {@link #envelopeDim} on the way in, so a full-coverage design
     * reaches the pack's glint program carrying no more energy than vanilla's would. It rides the multiply the
     * tint already does, and scaling here rather than at the call site keeps it off the off-pack path.
     *
     * <p>Unlike the chromatic bake this is safe to call mid-pass, which is where every {@code setupRenderState}
     * runs: it uploads to a texture and never touches an FBO, so there is no framebuffer binding to lose (see
     * the LOAD-BEARING note on {@link ChromaticTextureBaker#textureId}).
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

    private static final Map<GlintKey, GlintRT> BY_GLINT              = boundedGlintCache();
    private static final Map<GlintKey, GlintRT> BY_ARMOR_GLINT        = boundedGlintCache();
    private static final Map<GlintKey, GlintRT> BY_HORSE_ARMOR_GLINT  = boundedGlintCache();
    private static final Map<GlintKey, GlintRT> BY_MOUNT_ARMOR_GLINT  = boundedGlintCache();
    private static final Map<ResourceLocation, RenderType> BY_MOUNT_ARMOR_MASK = boundedTypeCache(CustomGlintRenderer.GLINT_CACHE_CAP);

    // Capped because every distinct palette (varied mobs, /glint entity spam) would otherwise keep a RenderType and
    // a native BufferBuilder for the whole session. Access-ordered LRU; eviction recycles the builder.
    //
    // Never evicts an entry handed out this frame: its vertices are still in that builder waiting for the batch
    // flush, and recycling drops them. Nor one the last frame drew, or a cache past its cap rebuilds its whole
    // working set every frame (see usedRecently). The cache grows to that working set instead.
    private static final int GLINT_CACHE_CAP = 256;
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

    // Hands BlendMode.lastApplied back for the same reason GLINT_SHADER_SHARD does.
    private static final RenderStateShard.ShaderStateShard GLINT_MULTI_SHADER_SHARD =
            new RenderStateShard.ShaderStateShard(() -> glintMultiShader) {
                private BlendMode before;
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
            };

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

    private static void sweepIdleFixedBuffers() {
        List<RenderType> idle = null;
        for (Map.Entry<RenderType, Live> e : OWN.entrySet()) {
            Live l = e.getValue();
            if (l.permanent || glintFrame - l.frame <= IDLE_FRAMES) continue;
            if (idle == null) idle = new ArrayList<>();
            idle.add(e.getKey());
        }
        if (idle != null) for (RenderType rt : idle) unregisterFixedBuffer(rt);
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
    /** Reused per-thread texture matrix for the scroll/chromatic shards. These run in a RenderType setup
     *  lambda once per glint flush per frame, so a fresh Matrix4f each call is needless GC churn. {@code
     *  translation()} fully overwrites the matrix, so no explicit {@code identity()} is needed. */
    private static final ThreadLocal<Matrix4f> SCROLL_MAT = ThreadLocal.withInitial(Matrix4f::new);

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
            // 110000/30000 ms periods and the 8× rate mirror vanilla's enchant-glint scroll (GlintTexturing).
            long t = (long) (Util.getMillis() * 8.0 * layer.speed());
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
        Matrix4f m = SCROLL_MAT.get().translation(sc[0], sc[1], 0.0F);
        m.translate(0.5f, 0.5f, 0.0f);
        m.scale(scaleU * layer.patternScale(), scaleV * layer.patternScale(), 1.0f);
        m.translate(-0.5f, -0.5f, 0.0f);
        RenderSystem.setTextureMatrix(m);
    }

    public static void setModelScrollMatrix(Layer layer, int colorIdx, float scale) {
        float[] sc = scrollAmount(layer, colorIdx);
        Matrix4f m = SCROLL_MAT.get().translation(sc[0], sc[1], 0.0F);
        m.translate(0.5f, 0.5f, 0.0f);
        m.scale(scale * layer.patternScale());
        m.translate(-0.5f, -0.5f, 0.0f);
        RenderSystem.setTextureMatrix(m);
    }

    // Glint core shader
    // The texture glints draw through OUR OWN copy of vanilla's rendertype_glint program instead of binding
    // vanilla's. The GLSL is identical (assets/customglint/shaders/core/glint.{vsh,fsh} are verbatim copies);
    // only the JSON's declared blend differs, and that difference is the entire reason this exists. See the
    // LOAD-BEARING note above CHROMATIC_MODEL_UV_SCALE.
    private static ShaderInstance glintShader;

    /** Shader shard for every texture-glint RenderType (items, armor, entities, horse/mount armor, and the
     *  compat builders). Resolved per draw by {@link #resolveGlintShader()}.
     *
     *  <p>It also hands {@code BlendMode.lastApplied} back as it found it. Our program's blend is one nobody else
     *  declares, and our fixed buffers flush near the end of the world pass, so without this it is still the
     *  "last applied" mode when later code applies a shader. Citadel's post-effect blit (Alex's Caves Raycat
     *  glow, among others) sets an additive blend and then applies vanilla's blit_screen; apply() only skips
     *  re-setting blit_screen's srcalpha/1-srcalpha blend when lastApplied already equals it, which is the
     *  normal state of a vanilla frame. With ours in there, the additive blend was replaced by an alpha blend
     *  and the effect target's opaque black covered the screen. Third person only, because a first-person
     *  held item draws after the world pass. */
    public static final RenderStateShard.ShaderStateShard GLINT_SHADER_SHARD =
            new RenderStateShard.ShaderStateShard(CustomGlintRenderer::resolveGlintShader) {
                private BlendMode before; // render thread only, and glint draws never nest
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
            };

    /**
     * LOAD-BEARING: which glint program to bind, decided per draw against Iris's own gate.
     *
     * <p>Iris/Oculus hangs BOTH of these on {@code ShaderRenderingPipeline.shouldOverrideShaders()}
     * (verified in oculus-mc1.20.1-1.8.0):
     * <ul>
     *   <li>{@code MixinGameRenderer.iris$overrideGlintShader}: while true, vanilla's
     *       {@code getRendertypeGlintShader()} returns the PACK's GLINT program (an {@code ExtendedShader}).</li>
     *   <li>{@code MixinShaderInstance.iris$lockDepthColorState}: while true, {@code ShaderInstance.apply()} on
     *       any shader that is NOT an {@code ExtendedShader}/{@code FallbackShader} calls
     *       {@code DepthColorStorage.disableDepthColor()}, i.e. {@code colorMask(false,false,false,false)}.</li>
     * </ul>
     *
     * <p>So the two are exactly complementary. While it is TRUE, our own program would be colour-masked to
     * nothing, and vanilla's accessor is the only way to get a program Iris will actually draw, so use that.
     * While it is FALSE (GUI/HUD and off-pack) nothing is overridden or masked, so use ours, and its declared
     * blend is what keeps the glint from filling the item.
     *
     * <p>Ask Iris the same question it asks itself rather than substituting our own {@link #isRenderingWorld()}
     * flag: the two do not agree at every phase, and a mismatch silently binds the wrong program's blend.
     */
    private static ShaderInstance resolveGlintShader() {
        if (glintShader == null || irisShouldOverrideShaders()) return GameRenderer.getRendertypeGlintShader();
        return glintShader;
    }

    // Procedural chromatic glint
    // The chromatic design has no PNG, so a custom core shader (registered via RegisterShadersEvent) synthesises
    // an oil-slick from value-noise. That shader no longer draws the glint: ChromaticTextureBaker runs it once per
    // frame into an offscreen texture, and the glint RTs below sample that texture through the ordinary
    // GLINT_SHADER_SHARD, so chromatic is just design #56 as far as the render path is concerned. Up to 8 colours
    // ride a 1px palette strip the BAKE reads on Sampler1; the glint draw itself binds only the baked slick. One
    // RenderType per (colours, speed, scale, seed, surface): a single draw, no per-colour fan-out.
    //
    // It used to bind its own program at draw time, which is the root of every workaround this file has since shed:
    // Iris colour-masks a non-ExtendedShader to nothing during the level pass (see resolveGlintShader), so the draw
    // had to be captured and replayed after the pack composited, and a post-composite draw is downstream of the
    // pack's TAA resolve, which is why chromatic was the only thing in the frame that flickered under BSL/Bliss.
    private static ShaderInstance chromaticShader;
    /** Each applied chromatic trim rolls a fresh seed, and the RenderType key includes that seed, so without
     *  a bound these accumulate one RenderType + BufferBuilder per distinct seed for the whole session. Cap
     *  with an access-ordered LRU whose eviction unregisters the evicted RT (recycling its builder via
     *  {@link #unregisterFixedBuffer}), mirroring {@link #clearTextures()}. Never evicts an entry handed out this
     *  frame, for the same reason as {@link #boundedGlintCache}: its vertices are still waiting in that builder. */
    private static final int CHROMATIC_CACHE_CAP = 256;
    private static final class ChromaRT {
        final RenderType rt;
        int frame;
        ChromaRT(RenderType rt) { this.rt = rt; this.frame = glintFrame; }
    }
    private static final Map<ChromaKey, ChromaRT> BY_CHROMATIC =
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override protected boolean removeEldestEntry(Map.Entry<ChromaKey, ChromaRT> eldest) {
                    if (size() <= CHROMATIC_CACHE_CAP || usedRecently(eldest.getValue().frame)) return false;
                    unregisterFixedBuffer(eldest.getValue().rt);
                    return true;
                }
            };

    private static ResourceLocation whiteTex;

    // All three are POSITION_TEX so they fit the same fixed-buffer paths.
    public static void registerShaders(RegisterShadersEvent event) {
        // All three cleared first, so a program that fails to load on a reload doesn't leave the closed one in
        // use. With none, the texture glints fall back to vanilla's program, chromatic layers are skipped and
        // simultaneous layers draw one pass per color.
        glintShader = null;
        chromaticShader = null;
        glintMultiShader = null;
        registerShader(event, "glint", DefaultVertexFormat.POSITION_TEX, shader -> glintShader = shader);
        registerShader(event, "chromatic", DefaultVertexFormat.POSITION_TEX, shader -> chromaticShader = shader);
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

    /** 1×1 opaque-white texture for Sampler0 (declared by the shader pipeline but unused by the fsh). */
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

    /** The chromatic BAKE program, for {@link ChromaticTextureBaker}. Never bound by a glint RenderType any more:
     *  chromatic draws through {@link #GLINT_SHADER_SHARD} like every other design, and this only ever draws the
     *  baker's offscreen quad. */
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

    /** Chromatic texture matrix: scales the baked slick about the texture centre exactly like the texture glint's
     *  scroll matrix does, with no drift. Chromatic's motion is baked into the texture, one frame at a time, so
     *  the sampler only has to place it. The bake spreads {@code DENSITY} noise cells across the texture, so a
     *  surface scaled by S shows S x DENSITY cells, the same density the pre-bake shader produced from
     *  {@code noiseCoord * DENSITY}, which is why every caller's scaleU/scaleV carried over untouched. */
    private static void setChromaticMatrix(Layer layer, float scaleU, float scaleV) {
        Matrix4f m = SCROLL_MAT.get().translation(0.0f, 0.0f, 0.0f);
        m.translate(0.5f, 0.5f, 0.0f);
        m.scale(scaleU * layer.patternScale(), scaleV * layer.patternScale(), 1.0f);
        m.translate(-0.5f, -0.5f, 0.0f);
        RenderSystem.setTextureMatrix(m);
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
                             boolean late, boolean lateBucket) {}

    // {@code lateBucketTag} tags the RT into the shader-pack LINES bucket (tagAsLateRenderForShaders), for a
    // surface that must flush AFTER the mod's own draw lands its depth. Epic Knights decorations are the only user:
    // their glint EQUAL-tests against a depth pre-pass, and without the tag FullyBuffered can schedule the glint
    // first, leaving EQUAL to compare against clear-depth. Distinct from lateForShaders, which is the slime shell's
    // OPAQUE_DECAL flag and also flips depth/write-mask/layering.
    private static RenderType chromaticRT(Layer layer, String tag, int layerIdx, float scaleU, float scaleV,
                                          RenderStateShard.LayeringStateShard layering, VertexFormat.Mode mode,
                                          boolean lateForShaders, boolean lateBucketTag) {
        ChromaKey ck = new ChromaKey(tag, layerIdx, layer, scaleU, scaleV, mode, lateForShaders, lateBucketTag);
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
                + "|" + (lateBucketTag ? "lb" : "");
        // Slime shell chromatic glint: the same no depth write, CULL, LEQUAL and lift as its texture twin (see
        // buildHorseArmorGlint for why all four are needed together).
        RenderType cached = chromaticType("custom_chromatic", k, layer, colors, mode,
                lateForShaders ? CULL : NO_CULL,
                lateForShaders ? LEQUAL_DEPTH_TEST : EQUAL_DEPTH_TEST,
                lateForShaders ? SHELL_GLINT_LIFT_LAYERING : layering, scaleU, scaleV);
        useFixedBuffer(cached);
        BY_CHROMATIC.put(ck, new ChromaRT(cached));
        // Both flags want the LINES bucket: lateForShaders to land on top of the shell, lateBucketTag to flush after
        // the depth its EQUAL test needs.
        if (lateForShaders || lateBucketTag) tagAsLateRenderForShaders(cached);
        return cached;
    }

    private static RenderType chromaticType(String name, String key, Layer layer, int[] colors, VertexFormat.Mode mode,
                                            RenderStateShard.CullStateShard cull,
                                            RenderStateShard.DepthTestStateShard depthTest,
                                            RenderStateShard.LayeringStateShard layering, float scaleU, float scaleV) {
        final String bakeKey = ChromaticTextureBaker.key(colors, layer.speed(), layer.seed());
        return RenderType.create(
                MOD_ID + ":" + name + "|" + key.hashCode(),
                DefaultVertexFormat.POSITION_TEX,
                mode,
                256,
                false,
                false,
                RenderType.CompositeState.builder()
                        // The SAME shard the 54 PNG designs use, which is the whole point: under a pack this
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
    // Note lastApplied is static and NOT GL state, so a GL probe in a RenderType shard reads perfectly correct
    // blend right up to the broken draw. Do not go looking for this class of bug there.
    /** Noise UV scale for armor / elytra / horse-armor / entity-body chromatic. */
    private static final float CHROMATIC_MODEL_UV_SCALE = 8.0f;

    // The slime outer shell is the one surface a glint cannot simply draw onto. Its rules live on the shards in
    // forHorseArmorGlint; the short version is LINES bucket (on top of the shell), LEQUAL + a lift to clear the
    // shell's coplanar depth, CULL so the lift doesn't flicker, and never a depth write.
    //
    // There used to be a SHELL_GLINT_SHADER_BOOST here, a 2.6x pre-brighten of the shell glint's colour. It
    // existed because the glint drew UNDER the shell and was attenuated by it, and it never worked: both call
    // sites clamped at Math.min(1, colour*BOOST), so any bright colour saturated and came out unboosted, which is
    // why raising 1.6 to 2.6 did nothing. Drawing the glint on top of the shell removes the attenuation it was
    // compensating for. Do not reintroduce a boost to paper over a dim shell glint; find what is eating it.
    //
    // TRIED (do NOT retry): replacing this whole scheme with a stencil two-pass: mask the shell's visible
    // pixels in OPAQUE_DECAL, then draw the glint in the LINES bucket with NO_DEPTH_TEST + stencil EQUAL, so it
    // lands on top of the shell undimmed. Dropping the depth write cost the view-independent self-occlusion this
    // RT's COLOR_DEPTH_WRITE provides, and produced exactly what the note above predicts: every face visible
    // from every side, plus angle-dependent dropout. The stencil mark is not a substitute for the depth write.
    //
    // (That note predates CULL. Its "every face visible from every side" was NO_CULL competing with itself, which
    // culling settles, so the two-pass is no longer structurally doomed. It is still not worth retrying: a stencil
    // route needs a reserved value, and nextStencilSlot() already hands outlines 1..255 across the whole byte with
    // mount armor holding 0x80, so a third consumer means bit-per-item isolation. The lift needs no stencil.)

    // How far the shell glint rides toward the camera, as a view-space scale, and the ONE knob for this surface.
    // It has to clear the shell's own depth, and the number is set by a shader pack rather than by us.
    //
    // Complementary Reimagined pulls slimes toward the camera in its entity program (gbuffers_entities.glsl):
    //     } else if (entityId == 50084) { // Slime, Chicken
    //         gl_Position.z -= 0.00015;
    //     }
    // gated on FLICKERING_FIX, which its common.glsl defines unconditionally, with entity.50084=slime chicken in
    // entity.properties. The shell picks that shift up. Our glint goes through gbuffers_armor_glint, a bare
    // ftransform() with no such mutation, so the shell lands IN FRONT of the glint and LEQUAL loses every fragment.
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

    /** Returns the buffer a chromatic layer's geometry should be fed into: a straight {@code src.getBuffer(crt)}
     *  on every path.
     *
     *  <p>It used to hand the geometry to a post-composite replay under an active pack, because a chromatic draw
     *  bound our own private program, which Iris colour-masks to nothing during the level pass. The slick is a
     *  baked texture now ({@link ChromaticTextureBaker}), so chromatic binds {@link #GLINT_SHADER_SHARD} like the
     *  54 PNG designs, resolves to the pack's own GLINT program, and draws in-gbuffer at full strength, with the
     *  pack's TAA resolving it, which the replay by construction could never do.
     *
     *  <p>Kept as the call site every fan-out already routes through (core mixins, EK, Mekanism, backpacks,
     *  EntityGlintRender) rather than churning them all to {@code getBuffer}, and as the one place to re-introduce
     *  special handling if a chromatic surface ever needs it again. */
    public static VertexConsumer chromaticWorldBuffer(MultiBufferSource src, RenderType crt) {
        return glintBuffer(src, crt);
    }

    /** Flat item / 3D held-item chromatic glint (EQUAL depth, no polygon offset). isItem mirrors
     *  {@link #forGlint}'s atlas-calibrated scale so the slick density matches the texture glints. */
    public static RenderType forChromaticGlint(Data glint, int layerIdx, boolean isItem) {
        if (chromaticShader == null) return null;
        // Flat item: uvScale = atlasW/16 (per-axis atlasH/16) cancels the block-atlas sprite compression so a
        // 16px sprite spans patternScale UV units → identical GUI + world. 3D items (trident) keep uvScale 1.0.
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

    /** Stencil-gated chromatic mount-armor glint (vanilla horse barding / IaF mounts). Chromatic's baked slick is
     *  one full-colour texture rather than the per-colour grayscale fan-out {@link #forMountArmorGlint} builds, so
     *  this stays its own factory, but it shares that one's stencil bit 0x80 EQUAL test, so the draw only lands on
     *  the armor texels {@link #forMountArmorStencilMask} marked. The mask is needed because this geometry is not
     *  this surface: HorseArmorLayer renders the whole horse model with the barding texture, so the armor mesh is
     *  also the saddle and body mesh, and only the barding texture's alpha tells them apart.
     *
     *  @param armorTex retained for call-site symmetry with {@link #forMountArmorStencilMask}; no longer read. It
     *                  used to be alpha-tested by the post-composite sibling, which stood in for the stencil bit
     *                  because that bit does not survive the composite. Chromatic draws in-pass now, so the stencil
     *                  itself does the gating again, the same way the texture glint always has. */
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

    /** Chromatic armor-decoration glint for the STENCIL paths (Epic Knights, shaders off / no shader mod).
     *  {@code layering} carries the decoration's stencil-slot EQUAL test; the caller caches the result and registers
     *  the fixed buffer, matching the texture-glint factories beside it in EK.
     *
     *  <p>Uncached, unlike every other chromatic RT. EK bakes a fresh {@link #nextStencilSlot()} into
     *  {@code layering} every frame, so the key moves with slot allocation order: through {@link #BY_CHROMATIC}, an
     *  LRU capped at {@link #CHROMATIC_CACHE_CAP} whose eviction recycles the RT's builder, that rebuilds
     *  RenderTypes every frame on the hot path.
     *
     *  <p>LEQUAL rather than the EQUAL the built-in chromatic RTs use: EK's decoration depth misses EQUAL by an FP
     *  epsilon, which is why the stencil exists at all (see EpicKnightsGlintRT's header). The stencil does the
     *  trimming here, not the depth func. */
    public static RenderType buildChromaticStencilGlint(Layer layer, String key,
                                                        RenderStateShard.LayeringStateShard layering) {
        if (chromaticShader == null) return null;
        return chromaticType("custom_chromatic_stencil", key, layer, chromaticColors(layer.colors()),
                VertexFormat.Mode.QUADS, NO_CULL, LEQUAL_DEPTH_TEST, layering,
                CHROMATIC_MODEL_UV_SCALE, CHROMATIC_MODEL_UV_SCALE);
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
    private static RenderType itemTrimCover;
    private static final Map<GlintKey, GlintRT> BY_ITEM_TRIM_GLINT = boundedGlintCache();

    // entityCutout on the block atlas, where the item trim sprites live, with ITEM_TRIM_LIFT_LAYERING. Permanent, so
    // it flushes after the item's own glint (which then can't show on the trim) and before the trim glint.
    public static RenderType forItemTrimCover() {
        if (itemTrimCover == null) {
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
        return itemTrimCover;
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

    /** TRIANGLES-mode entity-body glint, for renderers that draw through a triangle-list RenderType
     *  (Epic Fight patched entity meshes). Same render state as {@link #forEntityGlint}; only the
     *  primitive mode differs, so a triangle vertex stream assembles correctly instead of shattering
     *  into quads. */
    public static RenderType forEntityGlintTriangles(Data glint, int layerIdx, float[] frameColor, int colorIdx) {
        return forHorseArmorGlint(glint, layerIdx, frameColor, colorIdx, VertexFormat.Mode.TRIANGLES, false);
    }

    /**
     * Entity glint for a TRANSLUCENT base surface (e.g. the slime's outer shell), under an active shader pack
     * only. A distinct RT instance from the opaque one, so the opaque path's state is never touched.
     *
     * <p>One rule governs this surface, and {@link #forHorseArmorGlint}'s shard comments carry the detail: the
     * glint draws AFTER the shell (LINES bucket) so the shell cannot dim it, and it earns the right to by
     * writing no depth at all. Everything else follows from that. LEQUAL then tests against the shell's own
     * coplanar depth, so it needs the lift to land in front rather than behind, and the lift needs CULL or the
     * shell's near and far faces flicker against each other.
     *
     * <p>Both halves of this were shipped separately and both failed. Drawing before the shell (OPAQUE_DECAL)
     * gave a stable depth reference and a glint too dim to see. Nudging depth in front of the shell made it
     * bright and erased the shell on BSL, Bliss and Proton. They are the same mechanism pulling opposite ways,
     * and drawing late is what stops having to choose.
     */
    public static RenderType forEntityGlintTranslucent(Data glint, int layerIdx, float[] frameColor, int colorIdx,
                                                       boolean triangles) {
        return forHorseArmorGlint(glint, layerIdx, frameColor, colorIdx,
                triangles ? VertexFormat.Mode.TRIANGLES : VertexFormat.Mode.QUADS, true);
    }

    // Horse armor uses entityCutoutNoCull (no polygon offset / no VIEW_OFFSET_Z_LAYERING).
    // forArmorGlint uses EQUAL + VIEW_OFFSET_Z_LAYERING: wrong offset → invisible on horses.
    // This variant keeps EQUAL + NO_LAYERING so depth matches, and scale 1.0 matches forArmorGlint visually.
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
        String key = glintKeyString("horse|", layer, ci, layerIdx, "|" + mode + "|" + (lateForShaders ? "late" : ""));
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
        if (lateForShaders) tagAsLateRenderForShaders(g.rt());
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
        RenderType cached = BY_MOUNT_ARMOR_MASK.computeIfAbsent(tex, t -> {
            RenderType rt = RenderType.create(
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
                            .createCompositeState(false));
            return rt;
        });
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
        GlintRT g = buildGlintRT(MOD_ID + ":custom_glint|" + key.hashCode(), key, layer, ci, VertexFormat.Mode.QUADS,
                NO_CULL, EQUAL_DEPTH_TEST, NO_LAYERING, MOD_ID + ":custom_glint_texturing",
                () -> setItemScrollMatrix(layer, phase, scaleU, scaleV));
        return g;
    }

    public static int computeAnimatedColor(Data glint, int layerIdx) {
        return computeAnimatedColor(glint, layerIdx, 0.0f);
    }

    /** As {@link #computeAnimatedColor(Data, int)} but shifts the loop by {@code phaseFraction} of a full
     *  cycle (0.5 = half a loop). Used by the glow ring so it never shows the glint's own colour. */
    public static int computeAnimatedColor(Data glint, int layerIdx, float phaseFraction) {
        Layer layer = glint.layers()[layerIdx];
        return animateColors(layer.colors(), layer.speed(), layer.interpolate(), phaseFraction);
    }

    /** Animates through an int[] color array using game time. Default speed=1, interpolate=true. */
    public static int computeAnimatedGlowColor(int[] colors) {
        return computeAnimatedGlowColor(colors, 1.0f, true);
    }

    /** Animates through an int[] color array using game time, at {@code speed} (a higher speed cycles
     *  faster, mirroring the glint layer speed) and either blending between colors ({@code interpolate}) or
     *  stepping hard between them. */
    public static int computeAnimatedGlowColor(int[] colors, float speed, boolean interpolate) {
        return computeAnimatedGlowColor(colors, speed, interpolate, 0.0f);
    }

    /** As {@link #computeAnimatedGlowColor(int[], float, boolean)} but shifts the loop by
     *  {@code phaseFraction} of a full cycle (0.5 = half a loop). */
    public static int computeAnimatedGlowColor(int[] colors, float speed, boolean interpolate, float phaseFraction) {
        return animateColors(colors, speed, interpolate, phaseFraction);
    }

    // At speed 1, one second per colour.
    private static final float TICKS_PER_COLOR = 20.0f;

    private static int animateColors(int[] colors, float speed, boolean interpolate, float phaseFraction) {
        if (colors.length == 0) return 0xFFFFFFFF;
        if (colors.length == 1) return colors[0];
        if (!Float.isFinite(speed) || speed <= 0) speed = 1.0f;
        Minecraft mc = Minecraft.getInstance();
        long gameTime = mc.level != null ? mc.level.getGameTime() : 0;
        float totalTicks = (TICKS_PER_COLOR * colors.length) / speed;
        float t = (gameTime % Math.max(1L, (long) totalTicks)) / totalTicks * colors.length;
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

    /** Guards re-entrance during the glow-outline special-item capture: set true while a special / 3D
     *  BEWLR item is re-rendered into the recording buffer (see {@code ItemRendererMixin}), so the
     *  re-render's nested {@code ItemRenderer.render} RETURN doesn't recurse into capture and
     *  {@code applyGlint} routes to the bare recording buffer instead of fanning glint layers. */
    public static final ThreadLocal<Boolean> IN_OUTLINE = ThreadLocal.withInitial(() -> false);

    /** Phase offset (fraction of a full colour loop) applied to the glow OUTLINE ring so it never shows the
     *  same colour as the glint's own animated tint at the same instant. Half a cycle = maximum contrast:
     *  when the inner glint is on one colour, the ring is on the opposite side of the loop. */
    public static final float GLOW_RING_PHASE_OFFSET = 0.5f;

    /** Glow-outline colour for an item: prefers the Glow Trim colours ({@code glowColors} NBT),
     *  falls back to glint layer 0, else white. Consumed by the post-process glow outline
     *  ({@link GlowOutlineRenderer}). The ring is shifted by {@link #GLOW_RING_PHASE_OFFSET} so it stays
     *  out of phase with the glint's inner tint (which animates at offset 0). */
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

    // Per-glint stencil-slot pool
    // Allocates a unique stencil value (1..255) per glint-mask call so overlapping decoration
    // glints (multiple Epic Knights decorations on one figure) don't share a stencil silhouette.
    private static int stencilSlotCounter = 0;

    /** Reserve a unique stencil slot value (1..255) for this glint-mask call. Wraps if exceeded. */
    public static int nextStencilSlot() {
        stencilSlotCounter++;
        if (stencilSlotCounter > 255) stencilSlotCounter = 1;
        return stencilSlotCounter;
    }

    /** Frame-start reset; called from {@code CustomGlintClientInit}. */
    public static void resetStencilSlots() { stencilSlotCounter = 0; }

    // OutputStateShard that binds the main render target. Exposed for compat glint RTs (Epic Knights
    // decoration depth pre-write under a shader pack) that need the Oculus-no-pack-safe FBO binding.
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
    // entities in it) are being drawn. Compat that re-renders worn armor/curios through a mod's own
    // renderer (Mekanism special armor, Artifacts) uses this to skip the inventory player preview and
    // GUI item icons, whose GUI-ortho context would otherwise stretch our entity-space glint/glow into a
    // giant projected ray. Set by LevelRendererMixin; reset each frame at RenderTick START.
    private static volatile boolean renderingWorld = false;

    public static boolean isRenderingWorld() { return renderingWorld; }

    public static void setRenderingWorld(boolean value) { renderingWorld = value; }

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

    // Iris's own override-and-mask gate. See resolveGlintShader for why the glint asks this and not
    // isRenderingWorld.
    public static boolean irisShouldOverrideShaders() {
        if (!IrisBridge.installed()) return false;
        GlintProfiler.count(GlintProfiler.Stat.IRIS_CALL);
        return IrisBridge.shouldOverrideShaders();
    }

}
