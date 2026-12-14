package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import org.lwjgl.opengl.GL11;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Photon shader-pack compatibility for the textured glint. Lives in {@code common.client} (the api jar) so it
 * covers embedders that bundle the api jar as well as the standalone mod.
 *
 * <p>Every textured glint RenderType draws through vanilla's {@code rendertype_glint} shader and carries its
 * colour on {@code ColorModulator} ({@code RenderSystem.setShaderColor}). Under a pack Iris swaps that program
 * for the pack's {@code gbuffers_armor_glint} and rewrites {@code gl_Color} in it to
 * {@code vec4(iris_ColorModulator.rgb, iris_ColorModulator.a * iris_GlintAlpha)}, so a pack that reads
 * {@code gl_Color} keeps our colour for free. Photon's glint program reads only {@code gtexture} and never
 * touches {@code gl_Color}, so the modulator is dropped on the floor and the design renders as the raw
 * grayscale it is stored as.
 *
 * <p>The fix is to move the colour out of the uniform and into the thing Photon does read: bind a tinted copy
 * of the design texture instead of the grayscale one, with the modulator left at white. Result is identical to
 * the no-pack path (the glint blend func is {@code SRC_COLOR, ONE}, so only RGB matters), which is why the same
 * tinted texture is safe to use for every draw once the pack is detected, GUI included.
 *
 * <p>Detection reads behaviour rather than trusting a name: pull the active pack's glint fragment source
 * through Iris and check whether it mentions {@code gl_Color}. A pack that doesn't gets the tinted path. If
 * the source can't be read (Iris internals moved), fall back to matching the pack name. All Iris access is
 * reflective, per the project's soft-compat rule; no Iris means no pack means no tinting.
 */
public final class PhotonCompat {
    private PhotonCompat() {}

    private static final Logger LOGGER = LogUtils.getLogger();

    /** Pack name the cached verdict belongs to; a different name re-runs the probe. The name can be null (Iris
     *  internals moved), so a separate flag says whether the probe has run at all. */
    private static String verdictPack = null;
    private static boolean probed = false;
    private static boolean verdict = false;
    private static int checkedFrame;

    public static boolean dropsGlintColor() {
        if (!CustomGlintRenderer.isShaderPackActive()) return false;
        // Asked on every glint flush under a pack, and a pack only changes between frames.
        int frame = CustomGlintRenderer.glintFrame();
        if (probed && frame == checkedFrame) return verdict;
        checkedFrame = frame;
        String pack = currentPackName();
        if (!probed || !Objects.equals(pack, verdictPack)) {
            verdictPack = pack;
            probed = true;
            Boolean sniffed = glintProgramIgnoresColor();
            verdict = sniffed != null ? sniffed
                    : pack != null && pack.toLowerCase(Locale.ROOT).contains("photon");
            if (verdict) LOGGER.info("[customglint] shader pack '{}' drops the glint colour uniform; "
                    + "baking glint colour into the design texture", pack);
        }
        return verdict;
    }

    // Asked on every glint flush under a pack, so the method is looked up once. Null after the lookup: Iris isn't
    // there or moved.
    private static boolean packNameLooked;
    @Nullable private static Method packNameMethod;

    @Nullable
    static String currentPackName() {
        if (!packNameLooked) {
            packNameLooked = true;
            try {
                packNameMethod = Class.forName("net.irisshaders.iris.Iris").getMethod("getCurrentPackName");
            } catch (Throwable t) {
                packNameMethod = null;
            }
        }
        if (packNameMethod == null) return null;
        GlintProfiler.count(GlintProfiler.Stat.IRIS_CALL);
        try {
            return (String) packNameMethod.invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    /** {@code TRUE} when the pack's glint fragment shader never reads {@code gl_Color}, {@code FALSE} when it
     *  does, {@code null} when the source can't be reached (caller falls back to the name match). */
    @Nullable
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Boolean glintProgramIgnoresColor() {
        try {
            Class<?> irisCls = Class.forName("net.irisshaders.iris.Iris");
            Object pack = ((Optional<?>) irisCls.getMethod("getCurrentPack").invoke(null)).orElse(null);
            if (pack == null) return null;
            Object dim = irisCls.getMethod("getCurrentDimension").invoke(null);
            Class<?> nsIdCls = Class.forName("net.irisshaders.iris.shaderpack.materialmap.NamespacedId");
            Object programSet = pack.getClass().getMethod("getProgramSet", nsIdCls).invoke(pack, dim);
            if (programSet == null) return null;

            Class<?> progIdCls = Class.forName("net.irisshaders.iris.shaderpack.loading.ProgramId");
            Object armorGlint = Enum.valueOf((Class<? extends Enum>) (Class<?>) progIdCls, "ArmorGlint");
            Object source = ((Optional<?>) programSet.getClass().getMethod("get", progIdCls)
                    .invoke(programSet, armorGlint)).orElse(null);
            // No glint program at all: Iris falls back to a program that does read gl_Color, so colour survives.
            if (source == null) return Boolean.FALSE;

            String frag = (String) ((Optional<?>) source.getClass().getMethod("getFragmentSource")
                    .invoke(source)).orElse(null);
            if (frag == null) return null;
            if (frag.contains("gl_Color")) return Boolean.FALSE;
            // Most packs read the colour in the vertex stage and hand it on: Complementary r5.7.1 writes
            // `glColor = gl_Color;` in gbuffers_armor_glint's vertex half and `color *= glColor;` in its fragment
            // half. Judged on the fragment alone it read as dropping the colour, so it took the tinted path and
            // re-tinted every animated layer on the CPU each frame (33 of 41 samples inside its glint draws).
            String vert = (String) ((Optional<?>) source.getClass().getMethod("getVertexSource")
                    .invoke(source)).orElse(null);
            if (vert == null) return Boolean.TRUE;
            Matcher m = COLOR_HANDOFF.matcher(vert);
            while (m.find()) {
                if (Pattern.compile("\\b" + Pattern.quote(m.group(1)) + "\\b").matcher(frag).find()) return Boolean.FALSE;
            }
            return Boolean.TRUE;
        } catch (Throwable t) {
            return null;
        }
    }

    // A vertex-stage assignment that carries gl_Color: `name = gl_Color;`, `name = gl_Color * x;` and the like.
    private static final Pattern COLOR_HANDOFF = Pattern.compile("\\b(\\w+)\\s*=[^;=]*\\bgl_Color\\b");

    /** One tinted texture per glint RenderType, keyed by the identity of that RenderType's colour holder (the
     *  float[4] its setup closure reads each flush), so an animated colour re-tints in place instead of
     *  churning texture objects. Render thread only; dropped with the RenderTypes on resource reload. */
    private static final Map<float[], Tint> TINTS = new IdentityHashMap<>();
    private static int tintSerial = 0;

    static {
        GlintProfiler.gauge("texture.tinted", TINTS::size);
    }

    private static final class Tint {
        final ResourceLocation loc;
        final DynamicTexture texture;
        ResourceLocation design;   // design the current contents were tinted from
        int rgb = -1;              // packed colour the current contents were tinted with

        Tint(ResourceLocation loc, DynamicTexture texture) {
            this.loc = loc;
            this.texture = texture;
        }
    }

    @Nullable
    public static ResourceLocation tintedDesign(ResourceLocation design, float[] holder, float brightness) {
        ResourceLocation grayLoc = CustomGlintRenderer.getTexture(design);
        if (grayLoc == null) return null;
        Gray gray = grayOf(grayLoc);
        if (gray == null) return null;

        int rgb = packColor(holder, brightness);
        Tint tint = TINTS.get(holder);
        if (tint == null || tint.texture.getPixels() == null
                || tint.texture.getPixels().getWidth() != gray.width
                || tint.texture.getPixels().getHeight() != gray.height) {
            tint = create(gray.width, gray.height);
            TINTS.put(holder, tint);
        }
        if (tint.rgb != rgb || !design.equals(tint.design)) {
            long started = GlintProfiler.begin();
            retint(tint, gray, rgb);
            GlintProfiler.end(GlintProfiler.Stat.TINT_UPLOAD, started);
            tint.rgb = rgb;
            tint.design = design;
        }
        return tint.loc;
    }

    // A design's texels, read out of its NativeImage once: an animated layer re-tints every frame its colour moves,
    // and reading and writing through NativeImage's getPixelRGBA / setPixelRGBA checks format and bounds per texel.
    private record Gray(int[] px, int width, int height) {}

    private static final Map<ResourceLocation, Gray> GRAYS = new HashMap<>();

    @Nullable
    private static Gray grayOf(ResourceLocation grayLoc) {
        Gray g = GRAYS.get(grayLoc);
        if (g != null) return g;
        NativeImage img = pixelsOf(grayLoc);
        if (img == null) return null;
        int w = img.getWidth(), h = img.getHeight();
        int[] px = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) px[y * w + x] = img.getPixelRGBA(x, y);
        }
        g = new Gray(px, w, h);
        GRAYS.put(grayLoc, g);
        return g;
    }

    // Render thread only.
    @Nullable private static IntBuffer tintScratch;

    private static IntBuffer tintScratch(int texels) {
        if (tintScratch == null || tintScratch.capacity() < texels) {
            tintScratch = ByteBuffer.allocateDirect(texels * 4).order(ByteOrder.nativeOrder()).asIntBuffer();
        }
        tintScratch.clear().limit(texels);
        return tintScratch;
    }

    public static void release(float[] holder) {
        Tint t = TINTS.remove(holder);
        if (t != null) Minecraft.getInstance().getTextureManager().release(t.loc);
    }

    /** Release every tinted texture. Called from {@link CustomGlintRenderer#clearTextures()}, which also evicts
     *  the RenderTypes (and so the colour holders) these are keyed by. */
    public static void clear() {
        Minecraft mc = Minecraft.getInstance();
        for (Tint t : TINTS.values()) mc.getTextureManager().release(t.loc);
        TINTS.clear();
        GRAYS.clear();
        verdictPack = null;
        probed = false;
        verdict = false;
    }

    @Nullable
    private static NativeImage pixelsOf(ResourceLocation loc) {
        AbstractTexture tex = Minecraft.getInstance().getTextureManager().getTexture(loc, null);
        return tex instanceof DynamicTexture dt ? dt.getPixels() : null;
    }

    private static Tint create(int width, int height) {
        NativeImage img = new NativeImage(width, height, false);
        DynamicTexture dt = new DynamicTexture(img);
        ResourceLocation loc = CustomGlint.res("glint_tinted/" + (tintSerial++));
        Minecraft.getInstance().getTextureManager().register(loc, dt);
        // The design tiles across the model UVs, so it needs the same REPEAT + NEAREST state the grayscale
        // texture is created with; DynamicTexture's defaults clamp and would smear the last row/column.
        dt.bind();
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        return new Tint(loc, dt);
    }

    /** Multiply the grayscale design by {@code rgb} into {@code tint} and push it to the GPU. Alpha is copied
     *  through untouched: the glint blend func is {@code SRC_COLOR, ONE}, so the design's shape has always been
     *  carried by its RGB and folding alpha in here would darken it against the no-pack path. */
    // Uploaded straight from a direct buffer, as 1.20.1's getTintedTexture does, rather than written into the
    // texture's NativeImage texel by texel and uploaded from there. The NativeImage keeps its old contents: nothing
    // reads it back, and a reload releases the texture.
    private static void retint(Tint tint, Gray gray, int rgb) {
        int cr = (rgb >> 16) & 0xFF, cg = (rgb >> 8) & 0xFF, cb = rgb & 0xFF;
        int[] src = gray.px;
        int n = gray.width * gray.height;
        IntBuffer out = tintScratch(n);
        for (int i = 0; i < n; i++) {
            // NativeImage pixel format is ABGR stored as int: (A<<24)|(B<<16)|(G<<8)|R
            int px = src[i];
            int lum = px & 0xFF;
            int a = (px >>> 24) & 0xFF;
            out.put(i, (a << 24) | ((lum * cb / 255) << 16) | ((lum * cg / 255) << 8) | (lum * cr / 255));
        }
        tint.texture.bind();
        GlStateManager._pixelStore(GL11.GL_UNPACK_ROW_LENGTH, 0);
        GlStateManager._pixelStore(GL11.GL_UNPACK_SKIP_ROWS, 0);
        GlStateManager._pixelStore(GL11.GL_UNPACK_SKIP_PIXELS, 0);
        GlStateManager._pixelStore(GL11.GL_UNPACK_ALIGNMENT, 4);
        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, gray.width, gray.height, GL11.GL_RGBA,
                GL11.GL_UNSIGNED_BYTE, out);
    }

    private static int packColor(float[] holder, float brightness) {
        int r = channel(holder[0] * brightness);
        int g = channel(holder[1] * brightness);
        int b = channel(holder[2] * brightness);
        return (r << 16) | (g << 8) | b;
    }

    private static int channel(float v) {
        return Math.clamp(Math.round(v * 255.0f), 0, 255);
    }
}
