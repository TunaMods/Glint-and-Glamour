package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderPass;
import javax.annotation.Nullable;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import com.mojang.logging.LogUtils;
import net.minecraft.util.ARGB;
import net.minecraft.util.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.rendertype.LayeringTransform;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.resources.Identifier;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.GlintProfiler.Stat;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.Set;
import java.util.SequencedMap;
import java.util.Collections;
import java.util.WeakHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

import static net.tunamods.customglint.CustomGlintMod.MOD_ID;

import net.tunamods.customglint.common.CustomGlint.Data;
import net.tunamods.customglint.common.CustomGlint.Layer;

/**
 * Client-only rendering backend. Split out of {@link CustomGlint} so that the data-API class
 * remains loadable on dedicated servers (where the render classes are absent). Mods bundling the
 * api jar should call render-pipeline methods through this class; NBT/data API stays on
 * {@link CustomGlint}.
 *
 * <p>On 26.1 the GPU state is built on {@link GlintPipelines} (immutable RenderPipeline /
 * RenderSetup) instead of the 1.20-era {@code RenderStateShard}/{@code CompositeState}
 * model. Per-RenderType color rides the vertex color (callers inject it via a color-overriding
 * VertexConsumer); animation rides a {@code TextureTransform}
 * supplier.
 *
 * <p>Naming convention: {@code forXxx} mints (and caches) a RenderType for a draw path, {@code getXxx}
 * resolves a cached texture, {@code computeXxx} derives a per-frame value, and {@code fanXxx} tees an
 * existing draw into a second buffer.
 */
public final class CustomGlintRenderer {

    private CustomGlintRenderer() {}

    // Texture cache

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Map<Identifier, Identifier> textureCache = new HashMap<>();
    /** Palette strips (1px-tall RGBA, one texel per color), keyed by the color-array CONTENTS: Arrays.hashCode
     *  alone collides, which would silently hand a trim the wrong cached strip. Opaque ones feed the chromatic
     *  shaders, full ARGB ones the one-pass color layers.
     *
     *  Access-order LRU capped like the RenderType caches, but a strip is never released while a cached
     *  RenderType binds it ({@code refs}, see {@link #holdPalette}) or was asked for this frame (the GUI binds
     *  strips by Identifier with no RenderType). Releasing one under a live type left it drawing a missing
     *  texture once more than the cap's worth of chromatic configs had been seen. */
    private static final int PALETTE_CACHE_CAP = 256;
    private record PaletteKey(boolean opaque, int[] colors) {
        @Override public boolean equals(Object o) {
            return o instanceof PaletteKey k && opaque == k.opaque && Arrays.equals(colors, k.colors);
        }
        @Override public int hashCode() { return 31 * Arrays.hashCode(colors) + (opaque ? 1 : 0); }
    }
    private static final class Palette {
        final Identifier loc;
        int refs;
        int frame = glintFrame;
        Palette(Identifier loc) { this.loc = loc; }
    }
    private static final Map<PaletteKey, Palette> paletteCache =
        new LinkedHashMap<>(64, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<PaletteKey, Palette> eldest) {
                Palette p = eldest.getValue();
                if (size() <= PALETTE_CACHE_CAP || p.refs > 0 || p.frame == glintFrame) return false;
                try { Minecraft.getInstance().getTextureManager().release(p.loc); } catch (Throwable ignored) {}
                return true;
            }
        };
    // The strip each cached RenderType binds, released with the type.
    private static final Map<RenderType, PaletteKey> RT_PALETTE = new IdentityHashMap<>();
    /** 1×1 opaque-white dummy (lazily built), bound to the chromatic pipeline's unused Sampler0 and, on the
     *  overlay paths, as the no-cutout fallback: alpha 1 discards nothing, so the whole mesh draws. */
    private static Identifier whiteTexture;
    /** Cached block-atlas dimensions feeding the item-glint scale. The atlas size only changes on resource
     *  reload, so resolving it once (vs every {@link #forGlint} call) avoids a per-item-draw TextureManager
     *  lookup + instanceof. 0 = unresolved; reset in {@link #clearTextures}. */
    private static int cachedAtlasW = 0, cachedAtlasH = 0;
    /** GUI scale (clamped 1..127) cached once per frame by {@link #refreshFrameGuiScale()}. The GUI glint/glow
     *  overlay packs this into a colour's alpha byte for every glinted icon; it can't change mid-frame, so the
     *  per-icon Window lookup it replaces was redundant on the full-creative-tab path. */
    private static int frameGuiScale = 1;

    public static void refreshFrameGuiScale() {
        frameGuiScale = Math.max(1, Math.min(127, (int) Minecraft.getInstance().getWindow().getGuiScale()));
    }

    public static int frameGuiScale() { return frameGuiScale; }

    /** Returns the cached grayscale design texture, building it on first request. A missing/unreadable design
     *  caches {@code null} on purpose: {@link #generateTexture} does file I/O + an image pass, so retrying it
     *  every frame for an absent design would stall the GUI. The null entry is cleared on the next resource
     *  reload ({@link #clearTextures}), so a design that appears later recovers. Callers MUST null-check both
     *  this result AND the subsequent {@code TextureManager.getTexture} before dereferencing. */
    @Nullable
    public static Identifier getTexture(Identifier design) {
        if (textureCache.containsKey(design)) return textureCache.get(design);
        long started = GlintProfiler.begin();
        Identifier result = generateTexture(design);
        GlintProfiler.end(Stat.TEXTURE_BUILD, started);
        textureCache.put(design, result);
        return result;
    }

    /** Hard cap on each per-config glint RenderType cache. The keys embed continuous params (speed, pattern
     *  scale, scroll offset) and the per-trim chromatic seed, so without a bound these grow once per distinct
     *  trim configuration ever seen this session and leak a native {@link ByteBufferBuilder} apiece (only
     *  freed on resource reload). An access-order LRU keeps the live working set and frees the rest. The cap
     *  sits far above any single frame's distinct-config count, so in-use entries are never evicted mid-frame. */
    private static final int RT_CACHE_CAP = 256;

    // Rendered frames, so a cache can tell an entry used this frame from one it may drop.
    private static int glintFrame;

    // Called once per rendered frame, from RenderFrameEvent.Pre.
    public static void beginGlintFrame() { glintFrame++; }

    private static final class RtSlot {
        final RenderType rt;
        int frame = glintFrame;
        RtSlot(RenderType rt) { this.rt = rt; }
    }

    // Access-ordered LRU of RenderTypes that closes an evicted type's native buffers. Never evicts an entry
    // handed out this frame: a submit node drawn later in the frame still holds the type, and its builder may
    // already hold vertices, so closing it then drops them or writes into freed memory. The eldest entry is
    // the least recently used, so when it was used this frame every entry was, and the cache grows to the
    // frame's working set instead.
    private static final class RtCache<K> extends LinkedHashMap<K, RtSlot> {
        RtCache() { super(64, 0.75f, true); }
        @Override protected boolean removeEldestEntry(Map.Entry<K, RtSlot> eldest) {
            if (size() <= RT_CACHE_CAP || eldest.getValue().frame == glintFrame) return false;
            evictRenderType(eldest.getValue().rt);
            return true;
        }
        @Nullable RenderType use(K key) {
            RtSlot s = get(key);
            if (s == null) return null;
            s.frame = glintFrame;
            return s.rt;
        }
        @SuppressWarnings("unchecked")
        RenderType add(K key, RenderType rt) {
            put(key instanceof RtKey k ? (K) k.owned() : key, new RtSlot(rt));
            return rt;
        }
        List<RenderType> types() {
            List<RenderType> out = new ArrayList<>(size());
            for (RtSlot s : values()) out.add(s.rt);
            return out;
        }
    }

    // A value key for the RenderType caches. The factories look one up per layer per color every frame, where
    // the String keys they replace were concatenated (and the color list hex-printed) on every call. kind names
    // the factory and its switches. colors is compared by value and set only where the type bakes them in
    // (chromatic palettes, one-pass layers), so types that take their color from the vertices stay shared
    // across colors. ref and ref2 carry each surface's own texture inputs.
    //
    // Every lookup fills the one PROBE_KEY and a cache stores a copy of it (owned), so a lookup that hits
    // allocates nothing: a key per lookup was 6 to 10% of what a frame of glints allocated under a shader pack
    // (JFR 225615, world_glint and world_trims_trim_glint). Render thread only, as the caches are. A factory
    // looks its type up, and on a miss adds it, before it makes another key.
    private static final class RtKey {
        int kind, colorIdx, layerIdx, colorCount, scrollDir, seed;
        float speed, scale, scrollOffset;
        @Nullable Identifier design;
        @Nullable Object ref, ref2;
        @Nullable int[] colors;

        RtKey set(int kind, @Nullable Identifier design, float speed, float scale, int colorIdx, int layerIdx,
                  int colorCount, int scrollDir, float scrollOffset, int seed,
                  @Nullable Object ref, @Nullable Object ref2, @Nullable int[] colors) {
            this.kind = kind; this.design = design; this.speed = speed; this.scale = scale;
            this.colorIdx = colorIdx; this.layerIdx = layerIdx; this.colorCount = colorCount;
            this.scrollDir = scrollDir; this.scrollOffset = scrollOffset; this.seed = seed;
            this.ref = ref; this.ref2 = ref2; this.colors = colors;
            return this;
        }
        @Override public boolean equals(Object o) {
            return this == o || (o instanceof RtKey k && kind == k.kind && colorIdx == k.colorIdx && layerIdx == k.layerIdx
                    && colorCount == k.colorCount && scrollDir == k.scrollDir && seed == k.seed
                    && Float.compare(speed, k.speed) == 0 && Float.compare(scale, k.scale) == 0
                    && Float.compare(scrollOffset, k.scrollOffset) == 0 && Objects.equals(design, k.design)
                    && Objects.equals(ref, k.ref) && Objects.equals(ref2, k.ref2) && Arrays.equals(colors, k.colors));
        }
        @Override public int hashCode() {
            int h = kind;
            h = 31 * h + Objects.hashCode(design);
            h = 31 * h + Float.floatToIntBits(speed);
            h = 31 * h + Float.floatToIntBits(scale);
            h = 31 * h + colorIdx;
            h = 31 * h + layerIdx;
            h = 31 * h + colorCount;
            h = 31 * h + scrollDir;
            h = 31 * h + Float.floatToIntBits(scrollOffset);
            h = 31 * h + seed;
            h = 31 * h + Objects.hashCode(ref);
            h = 31 * h + Objects.hashCode(ref2);
            return 31 * h + Arrays.hashCode(colors);
        }
        // The key a cache keeps: a copy, with its own copy of colors, so neither the next lookup nor a caller
        // reusing the array can change a stored key.
        RtKey owned() {
            return new RtKey().set(kind, design, speed, scale, colorIdx, layerIdx, colorCount,
                    scrollDir, scrollOffset, seed, ref, ref2, colors == null ? null : colors.clone());
        }
    }
    private static final RtKey PROBE_KEY = new RtKey();

    // RenderType names are labels (and texture-transform names derive from them). A serial keeps two configs
    // whose keys happen to hash alike from sharing one.
    private static int rtSerial;
    private static int nextRtSerial() { return ++rtSerial; }

    // A texture glint's key: the layer's look, without its colors unless the type bakes them in.
    private static RtKey glintKey(int kind, Layer layer, int colorIdx, int layerIdx, @Nullable Object ref, @Nullable Object ref2) {
        return PROBE_KEY.set(kind, layer.design(), layer.speed(), layer.patternScale(), colorIdx, layerIdx,
                layer.colors().length, layer.scrollDir(), layer.scrollOffset(), 0, ref, ref2,
                colorIdx == ALL_COLORS ? layer.colors() : null);
    }

    // RtKey kinds. Switches ride the bits above the factory id.
    private static final int K_ITEM = 1, K_ARMOR = 2, K_ENTITY_BODY = 3, K_BLOCK = 4, K_ENTITY_LAYER = 5,
            K_TRANSLAYER = 6, K_OVERLAY_MODEL = 7, K_OVERLAY_SPECIAL = 8, K_OVERLAY_ITEM = 9,
            K_CHROMATIC = 10, K_CHROMATIC_OVERLAY = 11;
    private static final int K_FLAG_A = 1 << 8, K_FLAG_B = 1 << 9, K_FLAG_C = 1 << 10;

    /** Removes {@code rt} from both the captured registry and the live BufferSource's fixedBuffers, closing
     *  each native {@link ByteBufferBuilder}. Covers the live map, which
     *  Iris/Sodium may swap for an immutable one (its {@code remove} throws, and that is swallowed), and every
     *  other buffer source a glint type was put into. The RT re-mints lazily on its next access. */
    private static void evictRenderType(RenderType rt) {
        if (rt == null) return;
        if (fixedBufferRegistry != null) freeFixed(fixedBufferRegistry.remove(rt));
        try {
            SequencedMap<RenderType, ByteBufferBuilder> live =
                    Minecraft.getInstance().renderBuffers().bufferSource().fixedBuffers;
            if (live != null && live != fixedBufferRegistry) freeFixed(live.remove(rt));
        } catch (Throwable ignored) {}
        for (Iterator<WeakReference<Map<RenderType, ByteBufferBuilder>>> it = ADOPTED.iterator(); it.hasNext(); ) {
            Map<RenderType, ByteBufferBuilder> fixed = it.next().get();
            if (fixed == null) { it.remove(); continue; }
            try {
                freeFixed(fixed.remove(rt));
            } catch (UnsupportedOperationException ignored) {}
        }
        freeBuilder(GLOW_BODY_FIXED.remove(rt));
        BODY_MASK_RUNS.remove(rt);
        DRAIN_MASK_RUNS.remove(rt);
        releasePalette(rt);
    }

    private static void freeFixed(@Nullable ByteBufferBuilder removed) {
        if (removed == null) return;
        GlintProfiler.count(Stat.FIXED_REMOVE);
        freeBuilder(removed);
    }

    private static void freeBuilder(@Nullable ByteBufferBuilder builder) {
        if (builder == null) return;
        GlintProfiler.count(Stat.BUILDER_FREE);
        try { builder.close(); } catch (Throwable ignored) {}
    }

    // Fixed-buffer maps of buffer sources other than the main one that a glint type was put into (the item
    // draw puts each layer's type into whatever source it draws through, see adoptFixedBuffer), so an evicted
    // type's builder leaves those too instead of staying there for the source's life. Weak, so a dropped
    // source leaves with it, and compared by identity.
    private static final List<WeakReference<Map<RenderType, ByteBufferBuilder>>> ADOPTED = new ArrayList<>();

    /** Gives {@code rt} its own builder in {@code source}'s fixed buffers if it has none. A type that isn't
     *  there shares the source's one spare builder, and asking for a second such type flushes the first,
     *  which drops every glint layer past the first. No-op when the map is immutable (Iris, Sodium). */
    public static void adoptFixedBuffer(MultiBufferSource.BufferSource source, RenderType rt) {
        if (GlintDrawBatch.sinks(source)) return;
        SequencedMap<RenderType, ByteBufferBuilder> fixed = source.fixedBuffers;
        if (fixed.containsKey(rt) || !putFixed(fixed, rt) || fixed == fixedBufferRegistry) return;
        for (WeakReference<Map<RenderType, ByteBufferBuilder>> ref : ADOPTED) if (ref.get() == fixed) return;
        ADOPTED.add(new WeakReference<>(fixed));
        GlintProfiler.count(Stat.ADOPT);
    }

    public static void clearTextures() {
        Minecraft mc = Minecraft.getInstance();
        cachedAtlasW = cachedAtlasH = 0; // atlas may resize on reload, re-resolve lazily in forGlint
        for (Identifier loc : textureCache.values())
            if (loc != null) mc.getTextureManager().release(loc);
        textureCache.clear();
        designDim.clear(); // re-measured by loadGrayscale when a design is next read
        // The stitched GUI design atlas is a DynamicTexture too; release it and force a lazy rebuild so a
        // resource reload (or a data pack that adds designs) re-stitches the current design set.
        invalidateGuiDesignAtlas();
        // Chromatic palette strips + the white dummy are DynamicTextures too, release and rebuild on reload.
        for (Palette p : paletteCache.values()) mc.getTextureManager().release(p.loc);
        paletteCache.clear();
        RT_PALETTE.clear();
        if (whiteTexture != null) { mc.getTextureManager().release(whiteTexture); whiteTexture = null; }
        // Drop the borrowed scene-depth holder's TextureManager registration so it doesn't dangle across a
        // reload; bindSceneDepth re-registers a fresh holder on the next frame. (The view itself is owned by
        // the main render target, releasing here only removes our registration, never frees the view.)
        if (sceneDepthTex != null) { mc.getTextureManager().release(SCENE_DEPTH_ID); sceneDepthTex = null; }
        if (solidDepthTex != null) { mc.getTextureManager().release(SOLID_DEPTH_ID); solidDepthTex = null; }
        // The entity-surface RenderType identity cache keys on interned singletons; clear it so a pack/dimension
        // swap that re-mints those RenderTypes doesn't keep stale identities alive.
        EntityGlintRender.clearSurfaceCache();
        // Free the glow/chromatic composite RenderTargets' GPU textures, they're otherwise never closed and
        // dangle across reloads; rebuilt lazily on the next drain.
        EntityGlintRender.releaseTargets();
        for (Runnable r : additionalReloadCleanup) {
            try { r.run(); } catch (Throwable t) {
                LOGGER.warn("[{}/CustomGlint] additional reload cleanup threw", MOD_ID, t);
            }
        }
        // Evicted rather than dropped from the registry alone, so their builders also leave the live source (when
        // Iris or Sodium swapped it) and every other source the item draw put them into. A ByteBufferBuilder is a
        // raw native allocation with no Cleaner, so a builder only removed from a map leaks on every reload.
        for (RtCache<?> cache : List.of(BY_GLOW_MASK, BY_WING_DEPTH, BY_GLINT, BY_ARMOR_GLINT, BY_ENTITY_BODY_GLINT,
                BY_BLOCK_GLINT, BY_CHROMATIC, BY_CHROMATIC_OVERLAY, BY_GLINT_OVERLAY, BY_ENTITY_LAYER_GLINT)) {
            for (RenderType rt : cache.types()) evictRenderType(rt);
            cache.clear();
        }
        // Free the in-phase glow-body native buffers. Their keys are RenderTypes that the cleared
        // BY_GLOW_MASK maps just dropped, so after a reload glowMaskRT mints fresh RenderType instances
        // and computeIfAbsent would orphan these builders, a slow per-reload native-memory leak. Close
        // and drop them so the next frame rebuilds against the new RenderTypes.
        for (ByteBufferBuilder b : GLOW_BODY_FIXED.values()) freeBuilder(b);
        GLOW_BODY_FIXED.clear();
        ITEM_TRIM_SPRITES.clear();
        BODY_MASK_RUNS.clear();
        DRAIN_MASK_RUNS.clear();
        BODY_RUNS_IN_USE.clear();
        // The shared fallback builder lives inside glowBodyBuffer, not in GLOW_BODY_FIXED, so the loop
        // above never closed it, close it here so it doesn't leak one native allocation per reload.
        if (glowBodySpare != null) {
            try { glowBodySpare.close(); } catch (Throwable ignored) {}
            glowBodySpare = null;
        }
        glowBodyBuffer = null;
        // TRIED (did not fix): after Iris/Oculus pack ON→OFF toggle, items in item frames develop
        // a "lens through walls" effect, looking through one outlined item shows other outlined
        // items behind walls. Hypothesis was that Iris's pipeline-destroy path leaves vanilla's
        // RenderTarget.useStencil = false even though the depth-stencil attachment is still there
        // (forced by iris's MixinRenderTarget_StencilBufferTest), making glStencilFunc undefined.
        // Tried: `Minecraft.getInstance().getMainRenderTarget().enableStencil()` here in
        // clearTextures (fires on resource reload = shader toggle) AND every frame in
        // CustomGlintClientInit's RenderTickEvent.START. Both no-ops in practice, symptom
        // persisted. Stencil-flag is NOT the cause. Real cause unknown; do not re-attempt this
        // angle without new evidence.
    }

    // Isolated glow-outline (silhouette target + composite)
    // The 26.1 replacement for the entity-body stencil ring the 1.20.1/1.21.1 builds used (confirmed
    // dead end, the dilated band's depth flickered at silhouette edges). Orchestrated by
    // EntityGlintRender.drainBodyOutlines at RenderLevelStageEvent.AfterWeather (off-shader) /
    // LevelRendererMixin renderLevel TAIL (under an active Iris pack).

    private static final RtCache<Identifier> BY_GLOW_MASK = new RtCache<>();

    /** Identifier the combined-mask RenderType binds for the scene-depth sampler. Resolved through
     *  TextureManager to {@link #sceneDepthTex}, a holder whose view is re-pointed at the live main-target
     *  depth each frame by {@link #bindSceneDepth}. The mask shader (core/glow_silhouette) samples this to
     *  decide per-fragment occlusion, which is why no separate depth-downsample pass is needed any more. */
    public static final Identifier SCENE_DEPTH_ID = CustomGlint.res("scene_depth");

    /** Per-texture combined-mask RenderType (GLOW_MASK_PIPE: ALWAYS_PASS depth, shape + per-fragment
     *  visibility encoded in alpha by core/glow_silhouette). One render per mob writes everything the
     *  composite needs, no separate shape pass. The draw is redirected to the half-res mask target by
     *  the caller via RenderSystem.outputColor/DepthTextureOverride. */
    public static RenderType glowMaskRT(Identifier texture) {
        RenderType rt = BY_GLOW_MASK.use(texture);
        if (rt == null) {
            rt = cacheNew(BY_GLOW_MASK, texture,
                    GlintPipelines.glowMaskType(MOD_ID + ":glow_mask_" + texTag(texture), texture, SCENE_DEPTH_ID));
        }
        registerFixed(rt);
        registerLiveFixedBuffer(rt);
        return rt;
    }

    private static final RtCache<Identifier> BY_WING_DEPTH = new RtCache<>();

    /** Depth-only pre-pass RenderType for folded elytra/cape wings, keyed by the equipment texture (its alpha
     *  is the wing cutout). Drawn first in the post-Iris overlay drain to prime the isolated target's depth
     *  with the NEAREST overlapping surface, so the following wing glint/chromatic pass (LEQUAL,
     *  {@link GlintPipelines#GLINT_OVERLAY_WING} / {@link GlintPipelines#CHROMATIC_OVERLAY_WING}) drops the
     *  farther one instead of additively doubling the seam down the spine. Shared by the normal and chromatic
     *  wing passes; the depth depends only on geometry + cutout, not the design. Quad items reuse it, keyed by atlas, to
     *  hide their own far faces in the same drain. */
    public static RenderType forWingDepthPrepass(Identifier texture) {
        if (texture == null) return null;
        RenderType rt = BY_WING_DEPTH.use(texture);
        if (rt == null) {
            rt = cacheNew(BY_WING_DEPTH, texture,
                    GlintPipelines.wingDepthType(MOD_ID + ":wing_depth_" + texTag(texture), texture));
        }
        registerFixed(rt);
        registerLiveFixedBuffer(rt);
        return rt;
    }

    /** Accumulates one {@link Model} into the combined-mask buffer with ONE model render and ONE vertex emit
     *  (the old path rendered the model into TWO fanned buffers, a full-shape pass and a visible pass,
     *  doubling the per-mob CPU emit and the GPU silhouette fill). Occlusion is now decided per-fragment in the
     *  shader against the bound scene depth, so a single pass carries both. Nothing draws yet: every model
     *  sharing a texture piles into the same fixed buffer, and one {@link #flushGlowRT} per texture then draws
     *  them all (1×textures draws, not 2×models). Entity BODIES are captured in-phase by {@link #fanBodyGlow};
     *  this method's caller is the worn-armor loop ({@code EntityGlintRender.drainBodyOutlines}), which has no
     *  in-phase hook. */
    public static void accumulateGlowMask(PoseStack pose, Model<?> model,
            RenderType maskRT, int packedLight, int color, int glowKey) {
        if (model == null || maskRT == null) return;
        MultiBufferSource.BufferSource bs = Minecraft.getInstance().renderBuffers().bufferSource();
        VertexConsumer c = maskConsumer(bs.getBuffer(maskRT), color, glowKey, glowMaskBox, drainRuns(maskRT));
        model.renderToBuffer(pose, c, packedLight, OverlayTexture.NO_OVERLAY, 0xFFFFFFFF);
    }

    private static VertexConsumer maskConsumer(VertexConsumer maskBuffer, int color, int glowKey, float[] box,
                                               MaskRuns runs) {
        runs.start(maskBuffer instanceof BufferBuilder builder ? builder.vertices : -1, glowKey >>> 8);
        return new AABBTrackingConsumer(new FullColorOverrideConsumer(
                maskBuffer, (color >> 16) & 0xFF, (color >> 8) & 0xFF, color & 0xFF, glowKey & 0x7F), box);
    }

    // Which object wrote which stretch of a mask builder's vertices: the builder's vertex count as each writer is
    // made, in order. A drain that moves an object to another id (EntityGlintRender.assignMaskIds) rewrites those
    // vertices in the mesh by this. One per mask RenderType per source: bodies are written in phase into
    // glowBodyBuffer, the rest in the drain.
    private static final class MaskRuns {
        int[] starts = new int[16], objects = new int[16];
        int count;
        // A start that is not a BufferBuilder's, or one below the start before it (the builder was drawn in between).
        boolean broken;

        void start(int vertex, int object) {
            if (vertex < 0 || count > 0 && vertex < starts[count - 1]) broken = true;
            if (count == starts.length) {
                starts = Arrays.copyOf(starts, count * 2);
                objects = Arrays.copyOf(objects, count * 2);
            }
            starts[count] = vertex;
            objects[count++] = object;
        }

        void reset() {
            count = 0;
            broken = false;
        }
    }

    private static final Map<RenderType, MaskRuns> BODY_MASK_RUNS = new IdentityHashMap<>();
    private static final Map<RenderType, MaskRuns> DRAIN_MASK_RUNS = new IdentityHashMap<>();
    private static final List<MaskRuns> BODY_RUNS_IN_USE = new ArrayList<>();

    private static MaskRuns drainRuns(RenderType maskRT) {
        return DRAIN_MASK_RUNS.computeIfAbsent(maskRT, k -> new MaskRuns());
    }

    // ids[object] is the id that object's vertices take in place of the one they were written with, 0 to keep
    // it. Null ends the remap. Set around a group's mask flush.
    @Nullable private static int[] glowIdRemap;
    private static boolean flushingBodyGlow;

    public static void remapGlowIds(@Nullable int[] ids) { glowIdRemap = ids; }

    // For each mesh GlintDrawBatch takes: vertices holds its ENTITY copy from byte from.
    static void applyGlowIdRemap(RenderType type, ByteBuffer vertices, int from, int vertexCount) {
        int[] ids = glowIdRemap;
        if (ids == null) return;
        MaskRuns runs = (flushingBodyGlow ? BODY_MASK_RUNS : DRAIN_MASK_RUNS).get(type);
        if (runs == null || runs.broken || runs.count == 0 || runs.starts[runs.count - 1] > vertexCount) return;
        int stride = DefaultVertexFormat.ENTITY.getVertexSize();
        // Vertex colors are the bytes R, G, B, A in memory order.
        int alpha = from + DefaultVertexFormat.ENTITY.getOffset(VertexFormatElement.COLOR) + 3;
        for (int i = 0; i < runs.count; i++) {
            int object = runs.objects[i];
            int id = object < ids.length ? ids[object] : 0;
            if (id == 0) continue;
            int at = alpha + runs.starts[i] * stride;
            int end = alpha + (i + 1 < runs.count ? runs.starts[i + 1] : vertexCount) * stride;
            for (; at < end; at += stride) vertices.put(at, (byte) (vertices.get(at) & 0x60 | id));
        }
    }

    // In-phase entity-body glow capture (option A, vanilla-parity)
    // Vanilla's glowing-entity outline tees a SECOND renderToBuffer into a shared OutlineBufferSource
    // right after the body draw, while the model is still posed + setupAnim'd (ModelFeatureRenderer.
    // renderModel). No second setupAnim, no per-entity pose alloc, no deferred re-walk. We mirror that:
    // ModelFeatureRendererMixin calls fanBodyGlow at renderModel TAIL, capturing the posed silhouette
    // into our OWN buffer source (so the main BufferSource's endBatch at the end of renderSolidFeatures
    // never flushes it into the main target), then drainBodyOutlines flushes it into the mask + composites.
    //
    // Its fixed-buffer map is private to this source (NOT the shared fixedBufferRegistry), so getBuffer
    // never auto-flushes on a texture switch and the main endBatch can't touch it.
    private static final SequencedMap<RenderType, ByteBufferBuilder> GLOW_BODY_FIXED = new LinkedHashMap<>();
    private static MultiBufferSource.BufferSource glowBodyBuffer;
    // The shared fallback builder handed to immediateWithBuffers below. It lives inside glowBodyBuffer (not
    // in GLOW_BODY_FIXED), so the GLOW_BODY_FIXED close loop in clearTextures() never reaches it, keep a
    // direct handle so it can be closed on reload instead of leaking one native allocation per reload.
    private static ByteBufferBuilder glowBodySpare;
    private static boolean bodyGlowPresent;
    private static int bodyGlowCount; // this frame's fanned body count, for the outlineMaxEntities cap
    // One camera-relative silhouette AABB per body and per layer, filled while the model draws. The drain
    // scissors the composite passes to them.
    private static final List<float[]> bgTightBoxes = new ArrayList<>();
    // The object number of each box in bgTightBoxes.
    private static int[] bgBoxObjects = new int[64];
    // Per-frame per-object mask key stamped into the vertex-colour alpha so the id-aware composite
    // (post/glow_outline_id) keeps each silhouette's outline separate AND picks a per-category thickness.
    // key = (category << 5) | id : top 2 bits = category, low 5 = a running 1..31 id. Reset in resetBodyGlow.
    // Above those 7 bits a key carries its object's number in the drain (1, 2, ...), which never wraps.
    private static int glowIdCounter = 0;
    /** Outline category, top 2 bits of the mask key, indexes THICKNESS[] in post/glow_outline_id.
     *  CAT_ITEM = 3rd-person held + dropped; CAT_HELD_FP = first-person held. */
    public static final int CAT_ENTITY = 0, CAT_ARMOR = 1, CAT_ITEM = 2, CAT_HELD_FP = 3;
    /** Running per-object id, 1..31 (wraps). 5 bits, leaving 2 for the category in the 7-bit mask key. */
    public static int nextGlowId() {
        glowIdsAllocated++;
        glowIdCounter = (glowIdCounter % 31) + 1;
        return glowIdCounter;
    }
    // Ids handed out since the last drain. At exactly one, the mask being composited holds a single object.
    private static int glowIdsAllocated;
    /** Mask key = (category << 5) | id (1..127). The composite separates objects by key and reads the
     *  per-category outline thickness from the category bits. */
    public static int nextGlowKey(int category) {
        int id = nextGlowId();
        return (glowIdsAllocated << 8) | (category << 5) | id;
    }

    /** One id per outline IDENTITY, shared by every silhouette that belongs to it, an entity's body and
     *  ALL its worn armor (identity = the entity render-state instance), or a special item's sub-models
     *  (identity = the submit token). Same id ⇒ the id-aware composite skips ringing between them, so two
     *  overlapping armor pieces (or body↔armor) compose as ONE ring with no doubled thickness along the
     *  seam, while DISTINCT identities still get distinct ids and stay separated. Identity-keyed (render
     *  states can collide on equals/hashCode); cleared each drain by {@link #resetBodyGlow}. */
    private static final Map<Object,Integer> GLOW_ID_BY_IDENTITY = new IdentityHashMap<>();
    /** Mask key for a silhouette belonging to {@code identity}: that identity's shared id (allocated on
     *  first use this frame) combined with {@code category} for per-category thickness. */
    public static int glowKeyFor(Object identity, int category) {
        return GLOW_ID_BY_IDENTITY.computeIfAbsent(identity, k -> nextGlowKey(0)) | (category << 5);
    }

    /**
     * Wraps a glowing entity body's draw buffer so its SINGLE model walk fans into both the normal body
     * buffer AND our glow-mask buffer. The silhouette is captured for the cost of a few extra vertex
     * writes, with no second model traversal and no second setupAnim (strictly cheaper than vanilla's
     * outline, which re-renders the model). Called from {@code ModelFeatureRendererMixin}'s redirect of
     * the body {@code renderToBuffer}. Also records the silhouette's camera-relative bbox for the composite scissor.
     */
    public static VertexConsumer fanBodyGlow(VertexConsumer bodyBuffer, PoseStack.Pose pose,
            int color, Identifier texture, Object entityState) {
        return fanEntityGlow(bodyBuffer, pose, color, texture, entityState, true);
    }

    /** Full-opaque silhouette for layer/special models: alpha never discards, so the whole model shape
     *  outlines (the 1.21.1 BEWLR "white.png full fill" approach). RenderLayer models (sheep wool, slime
     *  outer cube, saddle, mushrooms) are 3D geometry whose hull IS the visible shape, so this is correct.
     *  It also sidesteps recovering each layer's bound texture from the immutable RenderType. */
    static final Identifier WHITE_SILHOUETTE = Identifier.fromNamespaceAndPath("neoforge", "textures/white.png");

    /**
     * Fans a glowing entity's secondary-model draw (a {@code RenderLayer} surface, wool, slime outer
     * cube, saddle, stray clothing, …) into the SAME glow mask the body uses, sharing the entity's outline
     * id ({@link #glowKeyFor}, CAT_ENTITY) so the whole mob composites as ONE ring with no doubled seam.
     * Like {@link #fanBodyGlow} this is in-phase (no second model walk, no second setupAnim); the layer is
     * already posed when {@code ModelFeatureRenderer.renderModel} draws it. Uses white.png (full geometry)
     * so the silhouette follows the layer's real shape, and does NOT count toward the entity cap (the body
     * already accounts the entity); it records its own silhouette box so the composite scissor covers a layer
     * that sticks out past the body (mushrooms, wool).
     */
    public static VertexConsumer fanLayerGlow(VertexConsumer layerBuffer, PoseStack.Pose pose,
            int color, Object entityState) {
        return fanEntityGlow(layerBuffer, pose, color, WHITE_SILHOUETTE, entityState, false);
    }

    private static VertexConsumer fanEntityGlow(VertexConsumer baseBuffer, PoseStack.Pose pose,
            int color, Identifier texture, Object entityState, boolean isBody) {
        if (texture == null || pose == null || !GlintClientConfig.entityOutlines()) return baseBuffer;
        // Iris re-renders the body into its shadow map through this same tee; capturing there adds a
        // second, light-posed silhouette that the world drain flushes as a detached floating ring.
        if (isInShadowPass()) return baseBuffer;
        // Neither limit is for a GUI picture: its pose is in pixels, and it is one mob the player is looking at.
        if (EntityGlintRender.beyondOutlineDistance(pose)) return baseBuffer;
        if (isBody && !guiFigure) {
            int maxEnt = GlintClientConfig.outlineMaxEntities();
            if (maxEnt > 0 && bodyGlowCount >= maxEnt) return baseBuffer; // entity cap reached this frame
            bodyGlowCount++;
        }
        RenderType rt = glowMaskRT(texture);
        GLOW_BODY_FIXED.computeIfAbsent(rt, k -> {
            GlintProfiler.count(Stat.BUILDER_ALLOC);
            return new ByteBufferBuilder(k.bufferSize());
        });
        if (glowBodyBuffer == null) {
            glowBodySpare = new ByteBufferBuilder(256); // fallback only; every mask RT gets its own sized builder above
            glowBodyBuffer = MultiBufferSource.immediateWithBuffers(GLOW_BODY_FIXED, glowBodySpare);
        }
        // Added now, filled as the model draws through the returned consumer, complete by drain time.
        float[] tight = {Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY,
                Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY};
        // The builder is made here, in phase: under a pack Iris would widen it and fill attributes per vertex
        // that the mask shader never reads.
        boolean wasSkipping = IrisCompat.skipVertexExtension(true);
        VertexConsumer maskBuffer;
        try {
            maskBuffer = glowBodyBuffer.getBuffer(rt);
        } finally {
            IrisCompat.skipVertexExtension(wasSkipping);
        }
        int glowKey = glowKeyFor(entityState, CAT_ENTITY);
        MaskRuns runs = BODY_MASK_RUNS.get(rt);
        if (runs == null) BODY_MASK_RUNS.put(rt, runs = new MaskRuns());
        if (runs.count == 0) BODY_RUNS_IN_USE.add(runs);
        VertexConsumer mask = maskConsumer(maskBuffer, color, glowKey, tight, runs);
        if (bgTightBoxes.size() == bgBoxObjects.length) bgBoxObjects = Arrays.copyOf(bgBoxObjects, bgBoxObjects.length * 2);
        bgBoxObjects[bgTightBoxes.size()] = glowKey >>> 8;
        bgTightBoxes.add(tight);
        // A layer fanning before its body (rare) still needs the entity group to be processed.
        bodyGlowPresent = true;
        return VertexMultiConsumer.create(baseBuffer, mask);
    }

    public static boolean hasBodyGlow() { return bodyGlowPresent; }

    // Live list, valid only during the drain. A model that never drew leaves its empty sentinel (min > max).
    public static List<float[]> bodyGlowBoxes() { return bgTightBoxes; }

    public static int bodyGlowObject(int box) { return bgBoxObjects[box]; }

    /** Draws all captured body silhouettes into the current output override (the mask target). The
     *  endBatch consumes + resets the builders, so next frame starts clean. */
    public static void flushBodyGlow() {
        if (glowBodyBuffer == null) return;
        flushingBodyGlow = true;
        try {
            glowBodyBuffer.endBatch();
        } finally {
            flushingBodyGlow = false;
        }
    }

    public static void resetBodyGlow() {
        bodyGlowPresent = false;
        bodyGlowCount = 0;
        bgTightBoxes.clear();
        glowIdCounter = 0;
        glowIdsAllocated = 0;
        GLOW_ID_BY_IDENTITY.clear();
        for (MaskRuns runs : BODY_RUNS_IN_USE) runs.reset();
        BODY_RUNS_IN_USE.clear();
    }

    // Silhouette AABB of the job being accumulated. The drain resets it before each job and reads it after,
    // so every armor piece and item gets its own scissor box.
    private static final float[] glowMaskBox = new float[6];
    public static void resetGlowMaskBox() {
        glowMaskBox[0] = glowMaskBox[1] = glowMaskBox[2] = Float.POSITIVE_INFINITY;
        glowMaskBox[3] = glowMaskBox[4] = glowMaskBox[5] = Float.NEGATIVE_INFINITY;
    }
    @Nullable
    public static float[] glowMaskBox() {
        return glowMaskBox[0] <= glowMaskBox[3] ? glowMaskBox.clone() : null;
    }

    // Mirrors post/glow_outline_id's THICKNESS / REF_DIST / MIN_SCALE / EDGE_FEATHER so the drain can pick
    // the smallest composite kernel per pass. Keep in sync with the shader: a value here below the shader's
    // clips the ring.
    private static final float[] RING_THICKNESS = {4.0f, 4.0f, 3.0f, 7.0f}; // index = CAT_*
    private static final float RING_REF_DIST = 4.0f;
    private static final float RING_MIN_SCALE = 0.40f;
    private static final float RING_EDGE_FEATHER = 1.0f;

    // Kernel radius in mask texels for a source whose nearest texel sits minEyeDist blocks deep (view-space).
    // minEyeDist <= 0 means no distance thinning.
    public static int glowSearchRadius(int category, float minEyeDist) {
        float scale = minEyeDist > 0.0f
                ? Math.clamp(RING_REF_DIST / minEyeDist, RING_MIN_SCALE, 1.0f) : 1.0f;
        float r = RING_THICKNESS[category] * scale;
        // The shader's coverage reaches zero at distance r + EDGE_FEATHER/2.
        int s = (int) Math.ceil(r + 0.5f * RING_EDGE_FEATHER);
        return Math.clamp(s, 1, GlintPipelines.MAX_GLOW_SEARCH);
    }

    /** {@link ModelPart} variant of {@link #accumulateGlowMask} for special-renderer 3D items that
     *  submit model parts (e.g. trident, shaft + prongs, several {@code submitModelPart} calls). Same
     *  forced-colour silhouette into the combined glow mask; the caller passes the white.png mask RT for a
     *  full-shape ring (the 1.21.1 BEWLR approach). All parts of one item submit share {@code glowKey} (one
     *  id per submit token) so they compose as ONE outline instead of ringing each other into boxes. */
    public static void accumulatePartGlowMask(PoseStack pose, ModelPart part,
            RenderType maskRT, int packedLight, int color, int glowKey) {
        if (part == null || maskRT == null) return;
        MultiBufferSource.BufferSource bs = Minecraft.getInstance().renderBuffers().bufferSource();
        VertexConsumer c = maskConsumer(bs.getBuffer(maskRT), color, glowKey, glowMaskBox, drainRuns(maskRT));
        part.render(pose, c, packedLight, OverlayTexture.NO_OVERLAY);
    }

    // Reused by every accumulateItemGlowMask call (render thread only), cleared at the start of each.
    private static final Map<Identifier, VertexConsumer> ITEM_MASK_BY_ATLAS = new HashMap<>();

    /** Accumulates one held/dropped item's silhouette into the combined glow mask, the item analog of
     *  {@link #accumulateGlowMask}. Items are a list of {@link BakedQuad}s rather than an {@link EntityModel},
     *  so each quad is re-emitted into the {@link #glowMaskRT} for its sprite's atlas (so the mask shader's
     *  Sampler0 alpha-discard follows the real item shape: flat sprites trace the sprite, 3D models trace
     *  the model). The quad's vertex colour is forced to the resolved glow colour via
     *  {@link FullColorOverrideConsumer}; the pose is the camera-relative {@code ItemSubmit} pose, the same
     *  space the entity bodies drew in, so the silhouette lands at the right screen position. Each distinct
     *  atlas used is added to {@code texturesOut} so the drain flushes its buffer once. Runs inside the
     *  AfterWeather drain, sharing the mask + composite with entity outlines (one unioned ring). */
    public static int accumulateItemGlowMask(PoseStack.Pose pose, List<BakedQuad> quads, int packedLight,
            int color, Set<Identifier> texturesOut, int category) {
        if (quads == null || quads.isEmpty()) return 0;
        MultiBufferSource.BufferSource bs = Minecraft.getInstance().renderBuffers().bufferSource();
        QuadInstance qi = new QuadInstance();
        qi.setLightCoords(packedLight);
        qi.setOverlayCoords(OverlayTexture.NO_OVERLAY);
        qi.setColor(0xFFFFFFFF); // white base; FullColorOverrideConsumer forces the glow colour per-vertex
        int gid = nextGlowKey(category); // one key (category + id) for the item so its quads share an outline
        // The wrappers are quad-invariant (same r/g/b/gid + shared glowMaskBox); only the underlying buffer
        // changes per atlas. Build one wrapper per distinct atlas instead of one per quad, a modeled item
        // (crossbow, banner) has dozens of quads but usually a single atlas, so this drops the per-frame
        // allocation from O(quads) to O(distinct atlases).
        Map<Identifier, VertexConsumer> byAtlas = ITEM_MASK_BY_ATLAS;
        byAtlas.clear();
        for (BakedQuad quad : quads) {
            Identifier tex = quad.materialInfo().sprite().atlasLocation();
            VertexConsumer c = byAtlas.get(tex);
            if (c == null) {
                RenderType maskRT = glowMaskRT(tex);
                c = maskConsumer(bs.getBuffer(maskRT), color, gid, glowMaskBox, drainRuns(maskRT));
                byAtlas.put(tex, c);
                texturesOut.add(tex);
            }
            c.putBakedQuad(pose, quad, qi);
        }
        return gid;
    }

    /** Draws one accumulated glow RT (all mobs that shared its texture) to the current output override. */
    public static void flushGlowRT(RenderType rt) {
        if (rt == null) return;
        try {
            Minecraft.getInstance().renderBuffers().bufferSource().endBatch(rt);
        } finally {
            MaskRuns runs = DRAIN_MASK_RUNS.get(rt);
            if (runs != null) runs.reset();
        }
    }

    /** Re-points the scene-depth holder at the live main-target depth view (registering it with
     *  TextureManager on first use). Must be called each frame before the mask RTs flush, so the combined
     *  mask shader samples the current frame's committed scene depth. The holder borrows the view; it never
     *  owns or closes it (see {@link SceneDepthTexture#close}). */
    public static void bindSceneDepth(GpuTextureView view) {
        if (sceneDepthTex == null || sceneDepthTex.view != view) textureEpoch++;
        if (sceneDepthTex == null) {
            sceneDepthTex = new SceneDepthTexture();
            Minecraft.getInstance().getTextureManager().register(SCENE_DEPTH_ID, sceneDepthTex);
        }
        sceneDepthTex.view = view;
    }

    private static SceneDepthTexture sceneDepthTex;

    // Bumped whenever a texture a glint RenderType binds by id starts resolving to another view inside a frame
    // (the two depth holders are re-pointed per drain), so GlintDrawBatch knows a setup's resolved textures are stale.
    private static int textureEpoch;
    public static int textureEpoch() { return textureEpoch; }
    public static int glintFrame() { return glintFrame; }

    /** Identifier for the STABLE opaque-depth snapshot (main depth copied at renderTranslucent HEAD, before
     *  any translucent shell draws). The translucent-layer glint samples this so it occludes against terrain +
     *  solid bodies instead of the shell's per-frame re-sorted depth. See {@code EntityGlintRender.captureSolidDepth}. */
    public static final Identifier SOLID_DEPTH_ID = CustomGlint.res("solid_depth");
    private static SceneDepthTexture solidDepthTex;

    /** Re-points the solid-depth holder at the opaque-depth snapshot view (see {@link #SOLID_DEPTH_ID}).
     *  Borrowed view; the snapshot target is owned by {@code EntityGlintRender}. */
    public static void bindSolidDepth(GpuTextureView view) {
        if (solidDepthTex == null || solidDepthTex.view != view) textureEpoch++;
        if (solidDepthTex == null) {
            solidDepthTex = new SceneDepthTexture();
            Minecraft.getInstance().getTextureManager().register(SOLID_DEPTH_ID, solidDepthTex);
        }
        solidDepthTex.view = view;
    }

    /** Borrowed-view holder so a RenderType (which resolves textures by Identifier through TextureManager)
     *  can sample the main-target depth, which is a raw GpuTextureView with no Identifier of its own. The
     *  view is owned by the main render target, close() must NOT free it. */
    private static final class SceneDepthTexture extends AbstractTexture {
        GpuTextureView view;
        @Override public GpuTextureView getTextureView() { return view; }
        @Override public void close() { /* borrowed view, owned by the main render target, never freed here */ }
    }

    /**
     * Composite the per-object mask into the ring via the single-pass id-aware shader
     * (post/glow_outline_id): a pixel rings where a DIFFERENT object's visible silhouette is within reach,
     * so each glowing entity / armor / item keeps its own outline instead of merging into one union ring.
     * The mask packs object id + visibility into alpha (core/glow_silhouette). {@code scissor} ({x,y,w,h},
     * bottom-left origin, full-res pixels) confines the pass to a group's screen bbox; null draws full
     * screen. {@code search} is the kernel radius in mask texels ({@link #glowSearchRadius}), which picks
     * the pipeline variant. MaskSampler is NEAREST (the alpha is a packed classifier, not a continuous value).
     */
    public static void compositeGlowOutline(GpuTextureView maskColorView, GpuTextureView maskDepthView,
                                            GpuTextureView outColorView, @Nullable int[] scissor, int search) {
        compositeGlowOutline(maskColorView, maskDepthView, outColorView, scissor, search, null, 0, 0);
    }

    // Estimate, not measured: below this many mask texels the row scan's extra pass likely costs more than
    // the kernel taps it saves.
    private static final int ROW_SCAN_MIN_AREA = 64 * 64;

    /** As above, first filling {@code rowView} (a {@code maskW} x {@code maskH} color target) with the row
     *  scan for this pass when the kernel is wide and the pass big enough, so the composite skips its kernel
     *  on every texel no source can reach (post/glow_rowscan). Null {@code rowView} composites without it. */
    public static void compositeGlowOutline(GpuTextureView maskColorView, GpuTextureView maskDepthView,
                                            GpuTextureView outColorView, @Nullable int[] scissor, int search,
                                            @Nullable GpuTextureView rowView, int maskW, int maskH) {
        int s = Math.clamp(search, 1, GlintPipelines.MAX_GLOW_SEARCH);
        boolean rowScan = glowRowScans(scissor, search, rowView, maskW, maskH);
        GlintProfiler.count(Stat.GLOW_COMPOSITE_PASS);
        if (rowScan) GlintProfiler.count(Stat.GLOW_ROW_SCAN);
        if (rowScan) {
            int scanQuery = GlintGpuTimer.begin();
            // The composite reads the scan up to s rows above and below the pass, so those rows are scanned too.
            try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder()
                    .createRenderPass(() -> "customglint glow row scan", rowView, OptionalInt.empty())) {
                pass.setPipeline(GlintPipelines.GLOW_ROWSCAN_PIPES[s]);
                RenderSystem.bindDefaultUniforms(pass);
                pass.bindTexture("MaskSampler", maskColorView,
                        RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
                if (scissor != null) {
                    int y0 = Math.max(0, scissor[1] - s);
                    int y1 = Math.min(maskH, scissor[1] + scissor[3] + s);
                    pass.enableScissor(scissor[0], y0, scissor[2], y1 - y0);
                }
                pass.draw(0, 3);
            }
            GlintGpuTimer.end(scanQuery, Stat.GPU_GLOW_ROW_SCAN);
        }
        int compositeQuery = GlintGpuTimer.begin();
        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder()
                .createRenderPass(() -> "customglint glow outline composite", outColorView, OptionalInt.empty())) {
            boolean single = glowIdsAllocated == 1;
            pass.setPipeline(rowScan
                    ? (single ? GlintPipelines.GLOW_COMPOSITE_ROWSCAN_SINGLE_PIPES : GlintPipelines.GLOW_COMPOSITE_ROWSCAN_PIPES)[s]
                    : (single ? GlintPipelines.GLOW_COMPOSITE_SINGLE_PIPES : GlintPipelines.GLOW_COMPOSITE_ID_PIPES)[s]);
            if (rowScan) {
                pass.bindTexture("RowSampler", rowView, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
            }
            RenderSystem.bindDefaultUniforms(pass);
            pass.bindTexture("MaskSampler", maskColorView,
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
            // Scene depth, for the ring-occlusion test at the RING pixel (what world geometry stands there).
            // bindSceneDepth(main depth) runs each frame before any composite (EntityGlintRender), so the
            // holder's view is live here. NEAREST + clamp: a depth read needs the exact texel, not a blend.
            pass.bindTexture("DepthSampler", sceneDepthTex.view,
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
            // The mask target's OWN depth, written by GLOW_MASK_PIPE at exactly the silhouette texels, which
            // is where the SOURCE's distance has to come from. See the srcDist note in post/glow_outline_id.
            pass.bindTexture("MaskDepthSampler", maskDepthView,
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
            if (scissor != null) pass.enableScissor(scissor[0], scissor[1], scissor[2], scissor[3]);
            pass.draw(0, 3);
        }
        GlintGpuTimer.end(compositeQuery, Stat.GPU_GLOW_COMPOSITE);
    }

    static boolean glowRowScans(@Nullable int[] scissor, int search, @Nullable GpuTextureView rowView, int maskW, int maskH) {
        int s = Math.clamp(search, 1, GlintPipelines.MAX_GLOW_SEARCH);
        long area = scissor != null ? (long) scissor[2] * scissor[3] : (long) maskW * maskH;
        return rowView != null && s >= GlintPipelines.ROW_SCAN_MIN_SEARCH && area >= ROW_SCAN_MIN_AREA;
    }

    // One composite without a row scan, drawn into a pass the caller holds open on the output target, so a
    // group's composites share one framebuffer bind. The textures are bound by the first draw only.
    static void drawGlowComposite(RenderPass pass, boolean first, GpuTextureView maskColorView,
                                  GpuTextureView maskDepthView, @Nullable int[] scissor, int search) {
        int s = Math.clamp(search, 1, GlintPipelines.MAX_GLOW_SEARCH);
        GlintProfiler.count(Stat.GLOW_COMPOSITE_PASS);
        pass.setPipeline((glowIdsAllocated == 1 ? GlintPipelines.GLOW_COMPOSITE_SINGLE_PIPES : GlintPipelines.GLOW_COMPOSITE_ID_PIPES)[s]);
        if (first) {
            RenderSystem.bindDefaultUniforms(pass);
            var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
            pass.bindTexture("MaskSampler", maskColorView, nearest);
            pass.bindTexture("DepthSampler", sceneDepthTex.view, nearest);
            pass.bindTexture("MaskDepthSampler", maskDepthView, nearest);
        }
        if (scissor != null) pass.enableScissor(scissor[0], scissor[1], scissor[2], scissor[3]);
        else pass.disableScissor();
        pass.draw(0, 3);
    }

    static void drawGlowUpscale(RenderPass pass, boolean first, GpuTextureView ringColorView, @Nullable int[] scissor) {
        if (first) {
            pass.setPipeline(GlintPipelines.GLOW_UPSCALE_PIPE);
            RenderSystem.bindDefaultUniforms(pass);
            pass.bindTexture("InSampler", ringColorView, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
        }
        if (scissor != null) pass.enableScissor(scissor[0], scissor[1], scissor[2], scissor[3]);
        else pass.disableScissor();
        pass.draw(0, 3);
    }


    private static Identifier generateTexture(Identifier design) {
        Minecraft mc = Minecraft.getInstance();
        NativeImage gray = loadGrayscale(design);
        if (gray == null) return null;
        String safePath = design.getNamespace() + "/" + design.getPath().replace('/', '_').replace('.', '_');
        Identifier loc = CustomGlint.res("glint/" + safePath);
        // 26.1: DynamicTexture needs a label supplier; wrap/filter (REPEAT + NEAREST) is no longer set
        // on the texture, GlintPipelines.glintSampler() supplies it per binding.
        DynamicTexture dt = new DynamicTexture(() -> MOD_ID + ":glint/" + safePath, gray);
        mc.getTextureManager().register(loc, dt);
        return loc;
    }

    /** Reads a design PNG and converts it to a fresh grayscale {@link NativeImage} (the caller owns and must
     *  close it). Returns null when the design is absent/unreadable. Shared by {@link #generateTexture} (one
     *  texture per design, the world path) and {@link #ensureGuiDesignAtlas} (all designs stitched into one
     *  GUI atlas so the inventory glint overlays batch). */
    private static NativeImage loadGrayscale(Identifier design) {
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
        // Allocate `gray` and run the copy INSIDE the try whose finally closes `source`: the
        // `new NativeImage(...)` can itself throw (native allocation failure), and if it sat outside
        // the try the already-read `source` would leak its native buffer on every retry. If the copy
        // throws after gray is allocated, close gray too before propagating.
        NativeImage gray = null;
        long lumSum = 0; // Σ lum×alpha over the design, 0..255*255 per texel; feeds envelopeDim
        try {
            gray = new NativeImage(source.getWidth(), source.getHeight(), false);
            for (int y = 0; y < source.getHeight(); y++) {
                for (int x = 0; x < source.getWidth(); x++) {
                    // 26.1: getPixel/setPixel are ARGB (0xAARRGGBB). The gray result is channel-
                    // symmetric so the packing is unchanged; only the channel reads differ.
                    int pixel = source.getPixel(x, y);
                    int r = (pixel >> 16) & 0xFF;
                    int g = (pixel >>  8) & 0xFF;
                    int b =  pixel        & 0xFF;
                    int a = (pixel >> 24) & 0xFF;
                    int lum = (r + g + b) / 3;
                    gray.setPixel(x, y, (a << 24) | (lum << 16) | (lum << 8) | lum);
                    lumSum += (long) lum * a;
                }
            }
            // long divisor: a 256×256 data-pack design overflows this product in int arithmetic.
            float mean = lumSum / (float) ((long) source.getWidth() * source.getHeight() * 255 * 255);
            designDim.put(design, envelopeDim(mean));
        } catch (Throwable t) {
            if (gray != null) gray.close();
            throw t;
        } finally {
            source.close();
        }
        return gray;
    }

    // Vanilla's glint envelope (shader-pack brightness compat)
    //
    // Mean luminance of vanilla's enchanted_glint_item.png. Its peak is 0.66, so it never goes near white.
    // Packs that treat the glint as emissive and amplify it are calibrated against that texture, which makes
    // it the only contract they all share.
    //
    // Our designs don't respect it: solid is mean 1.00, grid 0.63, crosshatch 0.54, and a dozen more sit
    // above vanilla with peaks pinned at 1.0. A pack tuned for vanilla is then handed up to 3x the energy it
    // expects, amplifies it as designed, and every channel saturates. The colour is gone and the glint reads
    // as a white-on-black print of the design. The pack is not wrong. So scale each design under such a pack
    // until its mean energy lands inside vanilla's envelope.
    private static final float VANILLA_GLINT_MEAN = 0.36f;

    /** Per-design brightness scalar for the pack path, measured in {@link #loadGrayscale}. */
    private static final Map<Identifier, Float> designDim = new HashMap<>();

    /** Under-pack brightness for a design of this mean energy: enough to bring it into vanilla's envelope,
     *  never more than 1.0. The clamp matters as much as the scale: sparse designs (sparkle at 0.05, ember
     *  at 0.01) already sit far below vanilla, and scaling those up would blow a few scattered specks into
     *  something the design never meant to be. */
    private static float envelopeDim(float mean) {
        if (mean <= 0.0f) return 1.0f; // fully transparent or fully black design; nothing to scale
        return Math.min(1.0f, VANILLA_GLINT_MEAN / mean);
    }

    // Photon compat
    //
    // The one pack that drives our glint into the saturation described above. Its gbuffers_armor_glint runs
    // the texture through a raw power law and scales by ENCHANTMENT_GLINT_BRIGHTNESS:
    //     frag_color.rgb = (srgb_eotf_inv(armor_glint) * rec709_to_working_color) * ENCHANTMENT_GLINT_BRIGHTNESS;
    // and its tonemapper bleaches what comes out of that. Sparse designs never reach the ceiling and keep
    // their colour, which is the whole "some designs still have colour" split, ordered by design density.
    // BSL, Bliss and Complementary stay inside their range at the same input, so they take no envelope.
    //
    // This is a pack-NAME gate feeding one scalar derived from a vanilla asset, not a table of tuned
    // per-pack numbers. Do not grow it into one: every new pack would be a new entry and it decays the
    // moment one ships. If another pack looks like it needs an entry, first check that it really does
    // amplify past saturation rather than just looking bright.
    private static volatile String PACK_DIM_LAST_NAME = null;
    private static volatile boolean PACK_DIM_LAST_RESULT = false;

    /** True while the active pack pushes our glint past its own ceiling and needs the envelope. */
    private static boolean packNeedsGlintDim() {
        if (!frameShaderActive) return false;
        String name = currentPackName();
        if (name == null) return false;
        if (!name.equals(PACK_DIM_LAST_NAME)) { // recomputed only when the pack actually changes
            PACK_DIM_LAST_NAME = name;
            PACK_DIM_LAST_RESULT = name.toLowerCase(Locale.ROOT).contains("photon");
        }
        return PACK_DIM_LAST_RESULT;
    }

    private static volatile boolean PACK_NAME_LOOKUP_DONE = false;
    private static volatile Field IRIS_PACK_NAME = null;

    /** The active shaderpack's name, or null with no shader mod / no pack. Reads Iris's private
     *  {@code currentPackName}: neither IrisApi nor Iris exposes a public accessor, and an access transformer
     *  only reaches Minecraft classes, so there is no cleaner route to it. */
    @Nullable
    public static String currentPackName() {
        if (!PACK_NAME_LOOKUP_DONE) {
            synchronized (CustomGlintRenderer.class) {
                if (!PACK_NAME_LOOKUP_DONE) {
                    try {
                        Field f = Class.forName("net.irisshaders.iris.Iris").getDeclaredField("currentPackName");
                        f.setAccessible(true);
                        IRIS_PACK_NAME = f;
                    } catch (Throwable ignored) {
                        IRIS_PACK_NAME = null;
                    }
                    PACK_NAME_LOOKUP_DONE = true;
                }
            }
        }
        if (IRIS_PACK_NAME == null) return null;
        try {
            return (String) IRIS_PACK_NAME.get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * One glint layer's draw colour, with the active pack's brightness envelope applied. Every world glint
     * colour goes through here (the animated single colour via {@link #computeAnimatedColor}, each colour of
     * a simultaneous layer at the call site), so a pack that needs the envelope gets it on every surface.
     * Returns {@code argb} untouched off a pack and on every pack that doesn't need one. The GUI path
     * ({@link #computeAnimatedColorGui}) is excluded on purpose: no pack program ever touches it.
     */
    public static int packAdjustedColor(Data glint, int layerIdx, int argb) {
        if (!packNeedsGlintDim()) return argb;
        Layer[] layers = glint.layers();
        if (layerIdx < 0 || layerIdx >= layers.length) return argb;
        Float d = designDim.get(layers[layerIdx].design());
        if (d == null || d >= 1.0f) return argb;   // chromatic, unloaded, or already inside the envelope
        return (argb & 0xFF000000)
                | (Math.round(((argb >> 16) & 0xFF) * d) << 16)
                | (Math.round(((argb >>  8) & 0xFF) * d) <<  8)
                |  Math.round(( argb        & 0xFF) * d);
    }

    // GUI design atlas (inventory glint-overlay batching)
    // Each glinted inventory icon draws its scrolling glint as a live overlay GLYPH (GuiRendererMixin),
    // one per layer/colour. Those glyphs are NOT sorted by the GUI renderer (only blits are), and the GUI
    // mesher flushes a new draw on every texture change, so with a per-design Sampler1 each distinct design
    // forced its own draw call (an inventory full of trims = dozens of draws/frame). Stitching every design
    // into ONE shared atlas makes every glint glyph carry the SAME TextureSetup, so they batch into a single
    // draw regardless of how many distinct designs are on screen. The per-glyph design is selected in-shader
    // from a cell index (packed into the spare high bits of UV2.y); each cell is built with a wrapped gutter
    // so the in-shader fract() tiling stays seamless under LINEAR filtering.
    private static final int GUI_ATLAS_CONTENT = 64;  // design content size per cell (designs are <=64px)
    private static final int GUI_ATLAS_GUTTER  = 4;   // wrapped border per side, so LINEAR can't seam-bleed
    private static final int GUI_ATLAS_STRIDE  = GUI_ATLAS_CONTENT + 2 * GUI_ATLAS_GUTTER; // 72
    // The grid is sized to the design count at build time (ceil(sqrt(n)) cells per side) so data-pack designs
    // batch too, not just the built-ins. Only the grid dimension varies; the shader recovers it from
    // textureSize(Sampler1)/STRIDE, so no per-draw uniform is needed. The cell index rides 8 bits of the GUI
    // glint vertex payload (UV2.y bits 8-15), so at most 256 designs share the atlas; any beyond that fall
    // back to the per-design draw path (still correct, just one draw each).
    private static final int GUI_ATLAS_MAX_CELLS = 256;
    public static final Identifier GUI_DESIGN_ATLAS_ID = CustomGlint.res("gui_design_atlas");
    private static boolean guiDesignAtlasBuilt = false;
    /** design Identifier → its 0-based cell index in the atlas. Absent designs (CHROMATIC, load failures, or
     *  beyond {@link #GUI_ATLAS_MAX_CELLS}) fall back to the per-design draw path. */
    private static final Map<Identifier, Integer> guiDesignCell = new HashMap<>();
    /** Full design list to atlas (built-ins + data-pack designs), installed by the full mod at client init
     *  since the data-pack design list lives in the module, not the api jar. Null → built-ins only (an
     *  api-only embedder without the full mod's data-pack list). */
    private static volatile Supplier<List<Identifier>> guiAtlasDesignSource = null;

    /** Installs the design source for the shared GUI atlas: the full mod passes its data-pack-inclusive
     *  design list here so those designs batch like the built-ins. Forces a rebuild on the next draw. */
    public static void setGuiAtlasDesignSource(Supplier<List<Identifier>> source) {
        guiAtlasDesignSource = source;
        invalidateGuiDesignAtlas();
    }

    /** Drops the built GUI atlas so the next inventory glint draw re-stitches it; call after the design list
     *  changes (data-pack reload / server sync) or a resource reload. Idempotent; no-op if not yet built. */
    public static void invalidateGuiDesignAtlas() {
        if (!guiDesignAtlasBuilt) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc != null) mc.getTextureManager().release(GUI_DESIGN_ATLAS_ID);
        guiDesignCell.clear();
        guiDesignAtlasBuilt = false;
    }

    /** Builds the shared GUI design atlas once (lazily, on first inventory glint draw). Idempotent; the
     *  {@code built} flag is set first so a failed build degrades to the per-design fallback for the whole
     *  session instead of retrying (and stalling) every frame. Rebuilt after a resource reload via
     *  {@link #clearTextures}. */
    private static void ensureGuiDesignAtlas() {
        if (guiDesignAtlasBuilt) return;
        guiDesignAtlasBuilt = true;
        long started = GlintProfiler.begin();
        buildGuiDesignAtlas();
        GlintProfiler.end(Stat.TEXTURE_BUILD, started);
    }

    private static void buildGuiDesignAtlas() {
        // Source list: the full mod's data-pack-inclusive designs when installed, else the built-ins. Guarded
        // because the source reads a list mutated on other threads (the data-pack reload), a torn read falls
        // back to the built-ins rather than aborting the build.
        List<Identifier> designs;
        try {
            Supplier<List<Identifier>> src = guiAtlasDesignSource;
            designs = src != null ? src.get() : Arrays.asList(CustomGlint.PATTERNS);
        } catch (Throwable t) {
            designs = Arrays.asList(CustomGlint.PATTERNS);
        }
        if (designs == null || designs.isEmpty()) designs = Arrays.asList(CustomGlint.PATTERNS);
        int count = Math.min(designs.size(), GUI_ATLAS_MAX_CELLS);
        int grid = (int) Math.ceil(Math.sqrt(count));       // cells per side, so grid*grid >= count
        int dim = grid * GUI_ATLAS_STRIDE;
        NativeImage atlas = new NativeImage(dim, dim, false);
        try {
            for (int i = 0; i < count; i++) {
                Identifier design = designs.get(i);
                if (design == null || design.equals(CustomGlint.CHROMATIC)) continue; // procedural: no texture
                NativeImage gray = loadGrayscale(design);
                if (gray == null) continue;                          // missing → per-design fallback
                try {
                    int col = i % grid, row = i / grid;
                    int ox = col * GUI_ATLAS_STRIDE, oy = row * GUI_ATLAS_STRIDE;
                    int sw = gray.getWidth(), sh = gray.getHeight();
                    for (int gy = 0; gy < GUI_ATLAS_STRIDE; gy++) {
                        for (int gx = 0; gx < GUI_ATLAS_STRIDE; gx++) {
                            // Local cell coord (content origin at GUTTER,GUTTER), wrapped into the design so
                            // the gutter holds the opposite-edge texels: seamless LINEAR tiling in the shader.
                            int lx = gx - GUI_ATLAS_GUTTER, ly = gy - GUI_ATLAS_GUTTER;
                            int cx = ((lx % GUI_ATLAS_CONTENT) + GUI_ATLAS_CONTENT) % GUI_ATLAS_CONTENT;
                            int cy = ((ly % GUI_ATLAS_CONTENT) + GUI_ATLAS_CONTENT) % GUI_ATLAS_CONTENT;
                            atlas.setPixel(ox + gx, oy + gy,
                                    gray.getPixel(cx * sw / GUI_ATLAS_CONTENT, cy * sh / GUI_ATLAS_CONTENT));
                        }
                    }
                    guiDesignCell.put(design, i);
                } finally {
                    gray.close();
                }
            }
            // DynamicTexture takes ownership of `atlas` on register (don't close it on the success path).
            Minecraft.getInstance().getTextureManager().register(GUI_DESIGN_ATLAS_ID,
                    new DynamicTexture(() -> MOD_ID + ":gui_design_atlas", atlas));
        } catch (Throwable t) {
            atlas.close();
            guiDesignCell.clear();
            LOGGER.warn("[{}/CustomGlint] GUI design atlas build failed; falling back to per-design glint draws", MOD_ID, t);
        }
    }

    /** The shared GUI design-atlas texture view (one for every glinted icon → the glint glyphs batch), or
     *  null if the atlas isn't built/available (caller falls back to the per-design path). */
    public static GpuTextureView guiDesignAtlasView() {
        ensureGuiDesignAtlas();
        AbstractTexture t = Minecraft.getInstance().getTextureManager().getTexture(GUI_DESIGN_ATLAS_ID);
        return t != null ? t.getTextureView() : null;
    }

    /** The atlas cell index for {@code design}, or null when it isn't atlased (CHROMATIC, a load failure, or
     *  past {@link #GUI_ATLAS_MAX_CELLS}) and the per-design draw path must be used. */
    public static Integer guiDesignCellIndex(Identifier design) {
        ensureGuiDesignAtlas();
        return guiDesignCell.get(design);
    }

    /** Sampler for the GUI design atlas: CLAMP (tiling is done in-shader via fract + the wrapped gutters,
     *  so the bound sampler must NOT wrap across cell boundaries) + LINEAR (matches the per-design design
     *  sampler's filtering). Cached instance, so every atlas glyph shares one TextureSetup and batches. */
    public static GpuSampler guiDesignAtlasSampler() {
        return RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR);
    }

    // Procedural chromatic

    /** Lazily builds the 1×1 opaque-white texture bound to the chromatic pipeline's unused Sampler0
     *  (the chromatic shader never samples it, but the inherited binding must point somewhere). */
    private static Identifier getWhiteTexture() {
        if (whiteTexture != null) return whiteTexture;
        NativeImage img = new NativeImage(1, 1, false);
        img.setPixel(0, 0, 0xFFFFFFFF);
        Identifier loc = CustomGlint.res("chromatic_white");
        Minecraft.getInstance().getTextureManager().register(loc, new DynamicTexture(() -> MOD_ID + ":chromatic_white", img));
        whiteTexture = loc;
        return loc;
    }

    /** Builds (and caches) the palette strip for {@code colors}, one opaque RGBA texel per color. An empty
     *  list yields a 1×1 dummy; the shader reads the real count from the animation matrix and takes the
     *  rainbow-fallback path, so the dummy texel is never read. */
    private static Identifier getPaletteTexture(int[] colors) {
        return palette(colors, true).loc;
    }

    // opaque strips force alpha to 255 so texelFetch returns the pure color (chromatic); the others keep each
    // color's alpha, which the one-pass glint scales brightness by as the per-color passes did.
    private static Palette palette(int[] colors, boolean opaque) {
        PaletteKey key = new PaletteKey(opaque, colors);
        Palette cached = paletteCache.get(key);
        if (cached != null) {
            cached.frame = glintFrame;
            return cached;
        }
        long started = GlintProfiler.begin();
        int w = Math.max(1, colors.length);
        NativeImage img = new NativeImage(w, 1, false);
        for (int i = 0; i < w; i++) {
            int c = i < colors.length ? colors[i] : 0xFFFFFFFF;
            img.setPixel(i, 0, opaque ? 0xFF000000 | (c & 0xFFFFFF) : c);
        }
        String name = (opaque ? "chromatic_palette/" : "glint_palette/") + colorsKey(colors);
        Identifier loc = CustomGlint.res(name);
        Minecraft.getInstance().getTextureManager().register(loc, new DynamicTexture(() -> MOD_ID + ":" + name, img));
        Palette p = new Palette(loc);
        paletteCache.put(new PaletteKey(opaque, colors.clone()), p);
        GlintProfiler.end(Stat.TEXTURE_BUILD, started);
        return p;
    }

    // rt binds this strip for as long as it stays cached.
    private static Identifier holdPalette(RenderType rt, int[] colors, boolean opaque) {
        Palette p = palette(colors, opaque);
        if (RT_PALETTE.putIfAbsent(rt, new PaletteKey(opaque, colors.clone())) == null) p.refs++;
        return p.loc;
    }

    private static void releasePalette(RenderType rt) {
        PaletteKey key = RT_PALETTE.remove(rt);
        if (key == null) return;
        Palette p = paletteCache.get(key);
        if (p != null) p.refs--;
    }

    /** Content key for a color array, distinct colors map to distinct keys (unlike {@code Arrays.hashCode},
     *  which collides). Hex digits + {@code '_'} only, so it doubles as a valid resource-path segment. */
    private static String colorsKey(int[] colors) {
        StringBuilder sb = new StringBuilder(colors.length * 9);
        for (int c : colors) sb.append(Integer.toHexString(c)).append('_');
        return sb.toString();
    }

    /** The palette an UNCOLORED chromatic layer renders with, white / grey / dark grey, so an "empty"
     *  chromatic trim reads as a neutral greyscale oil-slick instead of the full-spectrum rainbow fallback. */
    public static final int[] CHROMATIC_EMPTY_PALETTE = { 0xFFFFFFFF, 0xFF8A8A8A, 0xFF3A3A3A };

    /** A chromatic layer's effective palette: its own colors, or {@link #CHROMATIC_EMPTY_PALETTE} when it has
     *  none. Both the world RenderType and the GUI overlay resolve colors through this so an empty chromatic
     *  trim looks the same everywhere. */
    public static int[] chromaticColors(int[] colors) {
        return colors.length == 0 ? CHROMATIC_EMPTY_PALETTE : colors;
    }

    public static Identifier paletteTexture(int[] colors) {
        return getPaletteTexture(colors);
    }

    /** Reduces a 32-bit seed to a small, well-distributed float so {@code seed*offset} in the shader stays
     *  within float precision (the raw seed would blow up the noise coordinates). */
    private static float packSeed(int seed) {
        return (seed & 0xFFFF) / 256.0f; // 0..256
    }

    /** Noise UV scale for chromatic on MODEL surfaces (armor, entity bodies, horse armor). These sample their
     *  own 0..1 model UV. Tunable: higher = smaller/more colour cells.
     *
     *  <p>4.0 against the shaders' {@code DENSITY} of 14 puts 56 colour cells across a model's 0..1 UV at
     *  scale 1, which is the 1.20.1 look ({@code CHROMATIC_MODEL_UV_SCALE} 8.0 against a baked field of 7
     *  cells per repeat). TRIED 0.5, carried over from the 1.21.1 port on the theory that 8.0 was tiling the
     *  field too densely: that is 8× coarser than 1.20.1 and reads as a few big smears on a chestplate
     *  instead of an oil-slick. 1.20.1 is the reference; do not lower this again without comparing side by
     *  side against it. */
    private static final float CHROMATIC_MODEL_UV_SCALE = 4.0f;

    /** Standardized noise UV scale for chromatic on SPECIAL 3D BEWLR items (shield, trident). 1.21.1 parity:
     *  a special item is small on screen, so the plain 3D scale (1.0) reads as one coarse blob rather than a
     *  slick (the reported "hard to see in 3rd person"). 3.0 gives enough colour cells to read as an oil-slick
     *  at small on-screen sizes, and is applied BOTH in-phase ({@link #forChromaticSpecialGlint}) and in the
     *  post-Iris overlay ({@link #forSpecialItemGlintOverlay}) so the slick is identical on and off a pack. */
    private static final float CHROMATIC_SPECIAL_ITEM_UV_SCALE = 3.0f;

    /** Brings the IN-WORLD flat held/dropped item's chromatic slick to the same cell scale as worn ARMOR.
     *  The flat-item noise scale ({@code atlasW/16}) is calibrated to the block atlas so the world item matches
     *  the INVENTORY ICON's density. But the item sprite IS the whole visible surface, while armor's 0..1 UV
     *  wraps a large body (a visible face shows only a slice of it), so for the SAME scale slider the held item
     *  measured ~16× finer than the armor. This divisor cancels that: the same trim at the same scale now reads
     *  at the same density on a held item and on worn armor. Tunable: raise the denominator for a coarser item,
     *  lower it for finer; {@code 1.0} = the old GUI-icon-matched density (~16× finer than armor). NOTE: this
     *  decouples the in-world item from the inventory icon.
     *
     *  <p>1/2 against {@code DENSITY} 14 puts 7 colour cells across a 16px sprite at scale 1, the 1.20.1
     *  density. The earlier 1/16 was paired with the 0.5 model scale and left the icon 8× coarser. */
    private static final float CHROMATIC_FLAT_ITEM_MATCH = 1.0f / 2.0f;

    /** The flat-item chromatic-density match factor (see {@link #CHROMATIC_FLAT_ITEM_MATCH}), for the GUI
     *  overlay path to apply to its packed patternScale so the inventory icon reads at the same cell scale as
     *  the in-world held item (and thus worn armor). Shared so the two flat-item paths never drift. */
    public static float chromaticFlatItemMatch() {
        return CHROMATIC_FLAT_ITEM_MATCH;
    }

    /** Single-draw chromatic RenderType for {@code layer}. The palette carries every color, so unlike the
     *  normal glint factories this is never looped per-color. {@code tag} keeps the item / armor / entity
     *  layering variants in separate cache buckets. {@code uvScale} multiplies the noise UV so the on-item
     *  density matches the GUI overlay: flat items sample the BLOCK ATLAS, where a 16px sprite spans only
     *  {@code spritePx/atlasPx} of UV space, so without this the whole oil-slick collapses to one zoomed-in
     *  blob. {@code atlasW/16} makes a 16px sprite span ~1 UV unit (= the GUI's item-local 0..1), so both show
     *  the same ~DENSITY cells. Armor/entity sample their own 0..1 model UV, so they pass {@code 1.0}. */
    private static RenderType chromaticRT(Layer layer, LayeringTransform layering, int tag, float uvScale) {
        return chromaticRT(layer, layering, tag, uvScale, false, GlintPipelines.TRIM_NONE, null);
    }

    // Chromatic surface tags: each keeps its own layering and noise scale in its own cache bucket.
    private static final int CT_ARMOR = 1, CT_ENTITY_BODY = 2, CT_ITEM_FLAT = 3, CT_ITEM_3D = 4, CT_SPECIAL = 5,
            CT_BLOCK = 6;
    private static final int CO_LAYER_SOLID = 1, CO_ARMOR = 2, CO_ENTITY = 3, CO_ENTITY_LOOSE = 4, CO_SPECIAL = 5,
            CO_ITEM = 6;

    /** {@code overlay=true} builds on {@link GlintPipelines#CHROMATIC_OVERLAY} (LEQUAL depth) for chromatic
     *  drawn on top of a separately-rendered surface, block-model entity layers. See {@link #forBlockGlint}.
     *  trimMask and trim mask the slick to, or off, the piece's armor trim (see {@link #forArmorGlint}). */
    private static RenderType chromaticRT(Layer layer, LayeringTransform layering, int tag, float uvScale, boolean overlay,
                                          int trimMask, @Nullable TextureAtlasSprite trim) {
        return chromaticRT(layer, layering, tag, uvScale, overlay, trimMask, trim, null);
    }

    // trimFrom: see trimRect.
    private static RenderType chromaticRT(Layer layer, LayeringTransform layering, int tag, float uvScale, boolean overlay,
                                          int trimMask, @Nullable TextureAtlasSprite trim,
                                          @Nullable TextureAtlasSprite trimFrom) {
        int[] colors = chromaticColors(layer.colors());
        final float effScale = layer.patternScale() * uvScale;
        if (trim == null || overlay) { trimMask = GlintPipelines.TRIM_NONE; trim = null; trimFrom = null; }
        RtKey key = PROBE_KEY.set(K_CHROMATIC, null, layer.speed(), effScale, tag, trimMask, colors.length, 0, 0.0f,
                layer.seed(), trim, trimFrom, colors);
        RenderType cached = BY_CHROMATIC.use(key);
        if (cached == null) {
            final double speed = layer.speed();
            final int cc = colors.length;
            final float seedPacked = packSeed(layer.seed());
            final float[] rect = trimRect(trim, trimFrom);
            Identifier white = getWhiteTexture();
            Identifier palette = getPaletteTexture(colors);
            String name = MOD_ID + ":custom_chromatic|" + nextRtSerial();
            Supplier<Matrix4f> anim = withPayload(
                    () -> GlintPipelines.chromaticMatrix(speed, effScale, cc, seedPacked), null, rect);
            cached = cacheNew(BY_CHROMATIC, key, overlay
                    ? GlintPipelines.chromaticBlockType(name, white, palette, TextureAtlas.LOCATION_BLOCKS, layering, anim)
                    : GlintPipelines.chromaticType(name, white, palette, layering, anim, trimMask,
                            trim != null ? trim.atlasLocation() : null));
            holdPalette(cached, colors, true);
        }
        registerLiveFixedBuffer(cached);
        return cached;
    }

    private static <K> RenderType cacheNew(RtCache<K> cache, K key, RenderType built) {
        registerFixed(built);
        cache.add(key, built);
        GlintProfiler.count(Stat.RT_BUILD);
        return built;
    }

    // anim with a one-pass layer's phase step and a trim sprite's rect in its spare slots, each when given.
    private static Supplier<Matrix4f> withPayload(Supplier<Matrix4f> anim, @Nullable float[] step, @Nullable float[] rect) {
        if (step == null && rect == null) return anim;
        return () -> {
            Matrix4f m = anim.get();
            if (step != null) GlintPipelines.withPhaseStep(m, step[0], step[1]);
            if (rect != null) GlintPipelines.withTrimRect(m, rect);
            return m;
        };
    }

    // One color pass of a layer's scroll on a model's own UV.
    private static Supplier<Matrix4f> modelScroll(Layer layer, int colorIdx) {
        final int cc = layer.colors().length;
        final double speed = layer.speed();
        final float ps = layer.patternScale();
        final int scrollDir = layer.scrollDir();
        final float scrollOffset = layer.scrollOffset();
        return () -> GlintPipelines.armorAnimationMatrix(speed, ps, colorIdx, cc, scrollDir, scrollOffset);
    }

    // The same on atlas UV, or on a 3D item's at scale 1.
    private static Supplier<Matrix4f> itemScroll(Layer layer, float scaleU, float scaleV, int colorIdx) {
        final int cc = layer.colors().length;
        final double speed = layer.speed();
        final float ps = layer.patternScale();
        final int scrollDir = layer.scrollDir();
        final float scrollOffset = layer.scrollOffset();
        return () -> GlintPipelines.itemAnimationMatrix(speed, scaleU, scaleV, ps, colorIdx, cc, scrollDir, scrollOffset);
    }

    // A trim sprite's {u0, v0, u1 - u0, v1 - v0}, see GlintPipelines.withTrimRect. Null for no trim.
    @Nullable
    private static float[] trimRect(@Nullable TextureAtlasSprite trim) {
        return trimRect(trim, null);
    }

    // from is the sprite the vertex UVs are on: null for a model's own 0..1 UV, trim itself for the trim's own quads
    // on an item (already on the trim's texels), an item's base sprite for the quads that lie under its trim.
    @Nullable
    private static float[] trimRect(@Nullable TextureAtlasSprite trim, @Nullable TextureAtlasSprite from) {
        if (trim == null) return null;
        float w = trim.getU1() - trim.getU0(), h = trim.getV1() - trim.getV0();
        if (from == null) return new float[]{trim.getU0(), trim.getV0(), w, h};
        if (from == trim) return new float[]{0.0f, 0.0f, 1.0f, 1.0f};
        float su = w / (from.getU1() - from.getU0()), sv = h / (from.getV1() - from.getV0());
        return new float[]{trim.getU0() - from.getU0() * su, trim.getV0() - from.getV0() * sv, su, sv};
    }

    // The item overlay a vanilla armor trim adds to its piece's item model comes from a trims/items/ sprite (and
    // any mod's that follows it). Sprites are remade on a resource reload, when clearTextures drops these.
    private static final Map<TextureAtlasSprite, Boolean> ITEM_TRIM_SPRITES = new IdentityHashMap<>();

    public static boolean isItemTrimSprite(TextureAtlasSprite sprite) {
        Boolean trim = ITEM_TRIM_SPRITES.get(sprite);
        if (trim == null) {
            trim = sprite.contents().name().getPath().startsWith("trims/items/");
            ITEM_TRIM_SPRITES.put(sprite, trim);
        }
        return trim;
    }

    @Nullable
    public static TextureAtlasSprite itemTrimSprite(List<BakedQuad> quads) {
        for (BakedQuad quad : quads) {
            TextureAtlasSprite sprite = quad.materialInfo().sprite();
            if (isItemTrimSprite(sprite)) return sprite;
        }
        return null;
    }

    /**
     * Post-Iris chromatic OVERLAY RenderType for {@code layer}, the {@link #chromaticRT} counterpart on
     * {@link GlintPipelines#CHROMATIC_OVERLAY} (ALWAYS depth + an in-shader scene-depth occlusion test).
     * Same palette / seed / speed / count / pattern-scale payload, so the slick matches the in-phase look;
     * it just survives an active shader pack by being re-rendered after the framegraph (see
     * {@code EntityGlintRender.drainChromaticOverlays}). Only meaningful for chromatic layers; callers gate
     * on {@code CustomGlint.isChromatic} and {@link #isShaderPackActive()}.
     */
    private static RenderType chromaticOverlayRT(Layer layer, int tag, float uvScale, @Nullable Identifier texture) {
        return chromaticOverlayRT(layer, tag, uvScale, texture, SCENE_DEPTH_ID);
    }

    /** As {@link #chromaticOverlayRT(Layer, int, float, Identifier)} but samples {@code depthId} for the
     *  occlusion test. The post-Iris path uses {@link #SCENE_DEPTH_ID}; the in-phase translucent-shell path
     *  uses {@link #SOLID_DEPTH_ID} (the stable opaque-depth snapshot) so a slime shell's chromatic doesn't
     *  fight the shell's re-sorted depth. */
    private static RenderType chromaticOverlayRT(Layer layer, int tag, float uvScale, @Nullable Identifier texture,
                                                 Identifier depthId) {
        return chromaticOverlayRT(layer, tag, uvScale, texture, depthId, false);
    }

    /** As above but {@code wing=true} routes onto {@link GlintPipelines#CHROMATIC_OVERLAY_WING} for thin
     *  double-sided equipment (elytra wings), so the additive slick doesn't double where the wings overlap. */
    private static RenderType chromaticOverlayRT(Layer layer, int tag, float uvScale, @Nullable Identifier texture,
                                                 Identifier depthId, boolean wing) {
        return chromaticOverlayRT(layer, tag, uvScale, texture, depthId, false, wing, GlintPipelines.TRIM_NONE, null);
    }

    /** @param loose true routes onto {@link GlintPipelines#CHROMATIC_OVERLAY_LOOSE} (flat generous occlusion)
     *      for a translucent shell; false is the standard slope-scaled {@link GlintPipelines#CHROMATIC_OVERLAY}.
     *      Mutually exclusive with {@code wing} (a thin wing is never a translucent shell).
     *  @param trimMask with {@code trim}, masks the slick to or off the piece's armor trim (never loose). */
    private static RenderType chromaticOverlayRT(Layer layer, int tag, float uvScale, @Nullable Identifier texture,
                                                 Identifier depthId, boolean loose, boolean wing, int trimMask,
                                                 @Nullable TextureAtlasSprite trim) {
        return chromaticOverlayRT(layer, tag, uvScale, texture, depthId, loose, wing, trimMask, trim, null);
    }

    // trimFrom: see trimRect. With one, texture is its atlas.
    private static RenderType chromaticOverlayRT(Layer layer, int tag, float uvScale, @Nullable Identifier texture,
                                                 Identifier depthId, boolean loose, boolean wing, int trimMask,
                                                 @Nullable TextureAtlasSprite trim,
                                                 @Nullable TextureAtlasSprite trimFrom) {
        int[] colors = chromaticColors(layer.colors());
        final float effScale = layer.patternScale() * uvScale;
        // Sampler0 is the MODEL texture (its alpha cuts the slick to the real silhouette, a rectangular
        // elytra/armor mesh would otherwise fill its whole bounding quad). Fall back to the opaque white
        // dummy (alpha 1 → no discard, full mesh) when the caller has no texture (e.g. an opaque body).
        final Identifier sampler0 = texture != null ? texture : getWhiteTexture();
        if (trim == null || loose) { trimMask = GlintPipelines.TRIM_NONE; trim = null; trimFrom = null; }
        int kind = K_CHROMATIC_OVERLAY | (wing ? K_FLAG_A : 0) | (loose ? K_FLAG_B : 0)
                | (SOLID_DEPTH_ID.equals(depthId) ? K_FLAG_C : 0);
        RtKey key = PROBE_KEY.set(kind, null, layer.speed(), effScale, tag, trimMask, colors.length, 0, 0.0f,
                layer.seed(), trimFrom != null ? trimFrom : sampler0, trim, colors);
        RenderType cached = BY_CHROMATIC_OVERLAY.use(key);
        if (cached == null) {
            final double speed = layer.speed();
            final int cc = colors.length;
            final float seedPacked = packSeed(layer.seed());
            final float[] rect = trimRect(trim, trimFrom);
            Identifier palette = getPaletteTexture(colors);
            String name = MOD_ID + ":custom_chromatic_overlay|" + nextRtSerial();
            Supplier<Matrix4f> anim = withPayload(
                    () -> GlintPipelines.chromaticMatrix(speed, effScale, cc, seedPacked), null, rect);
            RenderPipeline pipeline = loose ? GlintPipelines.CHROMATIC_OVERLAY_LOOSE
                    : GlintPipelines.variant(wing ? GlintPipelines.CHROMATIC_OVERLAY_WING : GlintPipelines.CHROMATIC_OVERLAY,
                            false, trim != null ? trimMask : GlintPipelines.TRIM_NONE);
            cached = cacheNew(BY_CHROMATIC_OVERLAY, key, GlintPipelines.chromaticOverlayType(pipeline, name, sampler0,
                    palette, depthId, anim, trim != null && !loose ? trim.atlasLocation() : null));
            holdPalette(cached, colors, true);
        }
        registerLiveFixedBuffer(cached);
        return cached;
    }

    /** In-phase (off shader-pack) chromatic RT for an entity LAYER (sheep wool, slime outer shell), drawn on
     *  top at AfterWeather and occluded against the stable opaque-depth snapshot ({@link #SOLID_DEPTH_ID}),
     *  the chromatic counterpart of {@link #forEntityTranslucentLayerGlint}. Replaces routing layer chromatic
     *  through the EQUAL-depth body RT (which flickered against the layer's re-sorted / different-pipeline depth). */
    public static RenderType forEntityLayerChromaticSolid(Data glint, int layerIdx) {
        return chromaticOverlayRT(glint.layers()[layerIdx], CO_LAYER_SOLID, CHROMATIC_MODEL_UV_SCALE,
                getWhiteTexture(), SOLID_DEPTH_ID);
    }

    /** Post-Iris chromatic overlay RT for worn equipment (humanoid armor, elytra/cape, barding), the
     *  {@link #forArmorGlint} chromatic branch re-routed onto {@link GlintPipelines#CHROMATIC_OVERLAY}.
     *  {@code texture} is the equipment-layer texture whose alpha cuts the slick to the real armor shape. */
    public static RenderType forArmorGlintOverlay(Data glint, int layerIdx, @Nullable Identifier texture) {
        return forArmorGlintOverlay(glint, layerIdx, texture, false);
    }

    /** {@code wing=true} routes the elytra/cape (thin double-sided wings) onto the LEQUAL wing overlay pipeline
     *  so the additive slick doesn't double where the wings overlap; it pairs with the depth pre-pass the
     *  caller queues alongside it. */
    public static RenderType forArmorGlintOverlay(Data glint, int layerIdx, @Nullable Identifier texture, boolean wing) {
        return forArmorGlintOverlay(glint, layerIdx, texture, wing, GlintPipelines.TRIM_NONE, null);
    }

    // trimMask and trim: see forArmorGlint.
    public static RenderType forArmorGlintOverlay(Data glint, int layerIdx, @Nullable Identifier texture, boolean wing,
                                                  int trimMask, @Nullable TextureAtlasSprite trim) {
        return chromaticOverlayRT(glint.layers()[layerIdx], CO_ARMOR, CHROMATIC_MODEL_UV_SCALE, texture, SCENE_DEPTH_ID,
                false, wing, trimMask, trim);
    }

    /** Post-Iris chromatic overlay RT for entity bodies / horse armor, the {@link #forEntityGlint} chromatic
     *  branch re-routed onto {@link GlintPipelines#CHROMATIC_OVERLAY}. {@code texture} is the body texture
     *  (its alpha cuts the slick to the entity shape); null for an opaque body draws the whole mesh. */
    public static RenderType forEntityGlintOverlay(Data glint, int layerIdx, @Nullable Identifier texture) {
        return chromaticOverlayRT(glint.layers()[layerIdx], CO_ENTITY, CHROMATIC_MODEL_UV_SCALE, texture);
    }

    /** LOOSE-occlusion chromatic overlay RT for a TRANSLUCENT shell (slime outer cube), the chromatic twin of
     *  {@link #forEntityGlintOverlayNormalLoose}. The shell's committed depth is re-sorted every frame under
     *  Iris, so the standard slope-scaled occlusion self-culls the slick on some faces at some angles. */
    public static RenderType forEntityGlintOverlayLoose(Data glint, int layerIdx, @Nullable Identifier texture) {
        return chromaticOverlayRT(glint.layers()[layerIdx], CO_ENTITY_LOOSE, CHROMATIC_MODEL_UV_SCALE, texture,
                SCENE_DEPTH_ID, true, false, GlintPipelines.TRIM_NONE, null);
    }

    /** Post-Iris chromatic overlay RT for SPECIAL 3D items (shield/trident): the standardized special-item
     *  noise scale ({@link #CHROMATIC_SPECIAL_ITEM_UV_SCALE}, matching the in-phase {@link
     *  #forChromaticSpecialGlint} so the slick is identical on and off a pack) + the white dummy cutout (full
     *  model shape, like the glow part path). Flat/quad items use {@link #forItemGlintOverlay} instead. */
    public static RenderType forSpecialItemGlintOverlay(Data glint, int layerIdx) {
        return chromaticOverlayRT(glint.layers()[layerIdx], CO_SPECIAL, CHROMATIC_SPECIAL_ITEM_UV_SCALE, getWhiteTexture());
    }

    /** In-phase (off shader-pack) chromatic RT for a SPECIAL 3D item (shield/trident): the standardized
     *  special-item noise scale ({@link #CHROMATIC_SPECIAL_ITEM_UV_SCALE}), so the slick matches the post-Iris
     *  overlay ({@link #forSpecialItemGlintOverlay}) exactly. NO_LAYERING like the 3D item. 1.21.1 parity
     *  ({@code forChromaticSpecialGlint}). Replaces routing special chromatic through {@code forGlint}
     *  (isItem=false → the plain 1.0 3D scale that read as a coarse blob on a small item). */
    public static RenderType forChromaticSpecialGlint(Data glint, int layerIdx) {
        return chromaticRT(glint.layers()[layerIdx], LayeringTransform.NO_LAYERING, CT_SPECIAL,
                CHROMATIC_SPECIAL_ITEM_UV_SCALE);
    }

    /** Post-Iris chromatic overlay RT for a flat/quad item, cut out against the quad's OWN sprite atlas.
     *  {@code atlas} must be the quad's {@code materialInfo().sprite().atlasLocation()} (item sprites can live
     *  on different atlases; binding a fixed atlas samples the wrong texels, so the slick either fills the
     *  whole quad or vanishes). Sampler0 = that atlas drives the cutout; the noise scale stays
     *  {@code atlasW/16}, matching {@link #forGlint}'s flat-item calibration. */
    public static RenderType forItemGlintOverlay(Data glint, int layerIdx, Identifier atlas) {
        return forItemGlintOverlay(glint, layerIdx, atlas, null, null);
    }

    // With trim, the slick stays off the item's armor trim: base is the sprite of the quads it is written on.
    public static RenderType forItemGlintOverlay(Data glint, int layerIdx, Identifier atlas,
                                                 @Nullable TextureAtlasSprite base, @Nullable TextureAtlasSprite trim) {
        ensureAtlasDims();
        // wing=true: LEQUAL against the item depth pre-pass, see drainChromaticOverlays.
        return chromaticOverlayRT(glint.layers()[layerIdx], CO_ITEM,
                cachedAtlasW / 16.0f * CHROMATIC_FLAT_ITEM_MATCH, atlas, SCENE_DEPTH_ID, false, true,
                trim != null ? GlintPipelines.TRIM_EXCLUDE : GlintPipelines.TRIM_NONE, trim, trim != null ? base : null);
    }

    // Post-Iris NORMAL-glint overlay RenderTypes
    //
    // The {@code forXxxGlintOverlayNormal} family is the {@code forXxxGlint} counterpart on {@link
    // GlintPipelines#GLINT_OVERLAY} (ALWAYS depth + an in-shader scene-depth occlusion test + a cutout
    // sampler). Same design + animation-matrix payload as the in-phase RT, so the look matches; it just
    // survives an active shader pack by being re-rendered after the framegraph (see
    // {@code EntityGlintRender.drainChromaticOverlays}). Colour rides the vertices (drain passes it as
    // tintedColor), so {@code colorIdx} here only phases the design's per-colour scroll, matching in-phase.

    /** Shared builder for a model-UV overlay RT (armor / entity body): grayscale design on Sampler0,
     *  {@code cutout} (the model texture, or the white dummy when null) on Sampler1, scene depth on
     *  DepthSampler, and the armor-style scroll matrix. */
    private static RenderType modelGlintOverlayRT(Layer layer, int tag, int colorIdx, @Nullable Identifier cutout) {
        return modelGlintOverlayRT(layer, tag, colorIdx, cutout, false, false, GlintPipelines.TRIM_NONE, null);
    }

    /** @param loose true routes onto {@link GlintPipelines#GLINT_OVERLAY_LOOSE} (flat generous occlusion) for a
     *      translucent shell; false is the tight per-part-occluding {@link GlintPipelines#GLINT_OVERLAY}.
     *  @param wing true routes onto {@link GlintPipelines#GLINT_OVERLAY_WING} for thin double-sided equipment
     *      (elytra wings), so the additive glint doesn't double where the wings overlap. Mutually exclusive
     *      with {@code loose} (the translucent-shell path is never a thin wing).
     *  @param trimMask with {@code trim}, masks the glint to or off the piece's armor trim (never loose). */
    private static RenderType modelGlintOverlayRT(Layer layer, int tag, int colorIdx, @Nullable Identifier cutout,
                                                  boolean loose, boolean wing, int trimMask,
                                                  @Nullable TextureAtlasSprite trim) {
        final Identifier cut = cutout != null ? cutout : getWhiteTexture();
        if (trim == null || loose) { trimMask = GlintPipelines.TRIM_NONE; trim = null; }
        RtKey key = glintKey(K_OVERLAY_MODEL | (wing ? K_FLAG_A : 0) | (loose ? K_FLAG_B : 0) | (tag << 12)
                | (trimMask << 16), layer, colorIdx, -1, cut, trim);
        RenderType cached = BY_GLINT_OVERLAY.use(key);
        if (cached == null) {
            Identifier gray = getTexture(layer.design());
            if (gray == null) return null;
            String name = MOD_ID + ":custom_glint_overlay|" + nextRtSerial();
            Supplier<Matrix4f> anim = withPayload(modelScroll(layer, colorIdx), null, trimRect(trim));
            RenderPipeline pipeline = loose ? GlintPipelines.GLINT_OVERLAY_LOOSE
                    : GlintPipelines.variant(wing ? GlintPipelines.GLINT_OVERLAY_WING : GlintPipelines.GLINT_OVERLAY,
                            false, trimMask);
            cached = cacheNew(BY_GLINT_OVERLAY, key, GlintPipelines.glintOverlayType(pipeline, name, gray, cut,
                    SCENE_DEPTH_ID, anim, trim != null ? trim.atlasLocation() : null));
        }
        registerLiveFixedBuffer(cached);
        return cached;
    }

    // Overlay surface tags, in the overlay keys.
    private static final int OV_ARMOR = 1, OV_ENTITY = 2, OV_ENTITY_LOOSE = 3;

    /** Post-Iris NORMAL-glint overlay RT for worn equipment (humanoid armor, elytra/cape, barding), the
     *  {@link #forArmorGlint} normal branch re-routed onto {@link GlintPipelines#GLINT_OVERLAY}.
     *  {@code texture} is the equipment-layer texture whose alpha cuts the glint to the real armor shape. */
    public static RenderType forArmorGlintOverlayNormal(Data glint, int layerIdx, int colorIdx, @Nullable Identifier texture) {
        return forArmorGlintOverlayNormal(glint, layerIdx, colorIdx, texture, false);
    }

    /** {@code wing=true} routes the elytra/cape (thin double-sided wings) onto the LEQUAL wing overlay pipeline
     *  so the additive glint doesn't double where the wings overlap; it pairs with the depth pre-pass the
     *  caller queues alongside it. */
    public static RenderType forArmorGlintOverlayNormal(Data glint, int layerIdx, int colorIdx, @Nullable Identifier texture, boolean wing) {
        return forArmorGlintOverlayNormal(glint, layerIdx, colorIdx, texture, wing, GlintPipelines.TRIM_NONE, null);
    }

    // trimMask and trim: see forArmorGlint.
    public static RenderType forArmorGlintOverlayNormal(Data glint, int layerIdx, int colorIdx, @Nullable Identifier texture,
                                                        boolean wing, int trimMask, @Nullable TextureAtlasSprite trim) {
        return modelGlintOverlayRT(glint.layers()[layerIdx], OV_ARMOR, colorIdx, texture, false, wing, trimMask, trim);
    }

    /** Post-Iris NORMAL-glint overlay RT for entity bodies, the {@link #forEntityGlint} normal branch
     *  re-routed onto {@link GlintPipelines#GLINT_OVERLAY}. {@code texture} is the body texture (its alpha
     *  cuts the glint to the entity shape); null draws the whole mesh. */
    public static RenderType forEntityGlintOverlayNormal(Data glint, int layerIdx, int colorIdx, @Nullable Identifier texture) {
        return modelGlintOverlayRT(glint.layers()[layerIdx], OV_ENTITY, colorIdx, texture);
    }

    /** LOOSE-occlusion entity-layer overlay RT for a TRANSLUCENT shell (slime outer cube). Same design +
     *  animation as {@link #forEntityGlintOverlayNormal}, routed onto {@link GlintPipelines#GLINT_OVERLAY_LOOSE}
     *  so the shell's re-sorted committed depth doesn't self-occlude the glint (per-face dropout under Iris). */
    public static RenderType forEntityGlintOverlayNormalLoose(Data glint, int layerIdx, int colorIdx, @Nullable Identifier texture) {
        return modelGlintOverlayRT(glint.layers()[layerIdx], OV_ENTITY_LOOSE, colorIdx, texture, true, false,
                GlintPipelines.TRIM_NONE, null);
    }

    /** Post-Iris NORMAL-glint overlay RT for SPECIAL 3D items (shield/trident): the 3D scale-1 item scroll
     *  (matching the in-phase special-item path, {@link #forGlint} isItem=false) + the white dummy cutout
     *  (full model shape, like the glow part path). Flat/quad items use {@link #forItemGlintOverlayNormal}
     *  (per-quad atlas cutout). */
    public static RenderType forSpecialItemGlintOverlayNormal(Data glint, int layerIdx, int colorIdx) {
        Layer layer = glint.layers()[layerIdx];
        RtKey key = glintKey(K_OVERLAY_SPECIAL, layer, colorIdx, -1, null, null);
        RenderType cached = BY_GLINT_OVERLAY.use(key);
        if (cached == null) {
            Identifier gray = getTexture(layer.design());
            if (gray == null) return null;
            cached = cacheNew(BY_GLINT_OVERLAY, key, GlintPipelines.glintOverlayType(
                    MOD_ID + ":custom_glint_overlay|" + nextRtSerial(), gray, getWhiteTexture(), SCENE_DEPTH_ID,
                    itemScroll(layer, 1.0f, 1.0f, colorIdx)));
        }
        registerLiveFixedBuffer(cached);
        return cached;
    }

    /** Post-Iris NORMAL-glint overlay RT for a flat/quad item, cut out against the quad's OWN sprite atlas.
     *  {@code atlas} must be the quad's {@code materialInfo().sprite().atlasLocation()}. The design scroll
     *  uses the same atlas-calibrated {@code scaleU/scaleV} as {@link #forGlint}'s flat-item path, so the
     *  overlay density matches the in-phase look. */
    public static RenderType forItemGlintOverlayNormal(Data glint, int layerIdx, int colorIdx, Identifier atlas) {
        return forItemGlintOverlayNormal(glint, layerIdx, colorIdx, atlas, null, null);
    }

    // With trim, the glint stays off the item's armor trim: base is the sprite of the quads it is written on.
    public static RenderType forItemGlintOverlayNormal(Data glint, int layerIdx, int colorIdx, Identifier atlas,
                                                       @Nullable TextureAtlasSprite base,
                                                       @Nullable TextureAtlasSprite trim) {
        Layer layer = glint.layers()[layerIdx];
        if (trim == null) base = null;
        RtKey key = trim == null ? glintKey(K_OVERLAY_ITEM, layer, colorIdx, -1, atlas, null)
                : glintKey(K_OVERLAY_ITEM | K_FLAG_A, layer, colorIdx, -1, base, trim);
        RenderType cached = BY_GLINT_OVERLAY.use(key);
        if (cached == null) {
            Identifier gray = getTexture(layer.design());
            if (gray == null) return null;
            ensureAtlasDims();
            final float scaleU = 8.0f * cachedAtlasW / 1024.0f;
            final float scaleV = 8.0f * cachedAtlasH / 512.0f;
            // The wing pipeline: LEQUAL against the item depth pre-pass, see drainChromaticOverlays.
            RenderPipeline pipeline = GlintPipelines.variant(GlintPipelines.GLINT_OVERLAY_WING, false,
                    trim != null ? GlintPipelines.TRIM_EXCLUDE : GlintPipelines.TRIM_NONE);
            cached = cacheNew(BY_GLINT_OVERLAY, key, GlintPipelines.glintOverlayType(pipeline,
                    MOD_ID + ":custom_glint_overlay|" + nextRtSerial(), gray, atlas, SCENE_DEPTH_ID,
                    withPayload(itemScroll(layer, scaleU, scaleV, colorIdx), null, trimRect(trim, base)),
                    trim != null ? trim.atlasLocation() : null));
        }
        registerLiveFixedBuffer(cached);
        return cached;
    }

    /** Composites the isolated chromatic-overlay target ({@code inView}) onto the main target
     *  ({@code outView}) with the GLINT blend, the chromatic analog of {@link #drawGlowUpscale}. Called by
     *  {@code EntityGlintRender.drainChromaticOverlays} after the slick is rendered into its own target. */
    public static void compositeChromatic(GpuTextureView inView, GpuTextureView outView) {
        try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder()
                .createRenderPass(() -> "customglint chromatic composite", outView, OptionalInt.empty())) {
            pass.setPipeline(GlintPipelines.CHROMATIC_COMPOSITE_PIPE);
            RenderSystem.bindDefaultUniforms(pass);
            pass.bindTexture("InSampler", inView,
                    RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
            pass.draw(0, 3);
        }
    }

    // Render types

    /** Assigned by RenderBuffersMixin on RenderBuffers construction; null until then. */
    public static SequencedMap<RenderType, ByteBufferBuilder> fixedBufferRegistry;

    private static final RtCache<RtKey> BY_GLINT = new RtCache<>();
    private static final RtCache<RtKey> BY_ARMOR_GLINT = new RtCache<>();
    private static final RtCache<RtKey> BY_ENTITY_BODY_GLINT = new RtCache<>();
    private static final RtCache<RtKey> BY_BLOCK_GLINT = new RtCache<>();
    private static final RtCache<RtKey> BY_CHROMATIC = new RtCache<>();
    private static final RtCache<RtKey> BY_CHROMATIC_OVERLAY = new RtCache<>();
    private static final RtCache<RtKey> BY_GLINT_OVERLAY = new RtCache<>();
    private static final RtCache<RtKey> BY_ENTITY_LAYER_GLINT = new RtCache<>();

    /** Lazily resolves the block-atlas dimensions feeding the item/block glint scale. Atlas size only
     *  changes on resource reload, so this runs once until {@link #clearTextures} resets the cache. */
    private static void ensureAtlasDims() {
        if (cachedAtlasW != 0) return;
        cachedAtlasW = 2048; cachedAtlasH = 2048; // 26.1 default block-atlas size, used if the atlas isn't stitched yet
        if (Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS)
                instanceof TextureAtlas atlas) {
            cachedAtlasW = atlas.width;
            cachedAtlasH = atlas.height;
        }
    }

    /**
     * Registers {@code rt}'s persistent buffer into the live BufferSource's {@code fixedBuffers}
     * when absent. Iris and Sodium swap the vanilla BufferSource for one whose {@code fixedBuffers}
     * is an IMMUTABLE fastutil map whose {@code put} throws {@link UnsupportedOperationException}
     * (the inline {@code live.put(...)} this replaced crashed armor/entity/item/outline glint the
     * instant Iris was installed: {@code Object2ObjectFunction.put} → UOE). Swallow that: under an
     * active shader pack our RTs render through the forward/shader path, which never pulls from this
     * BufferSource's fixed buffers, so the registration isn't needed there anyway. The vanilla
     * {@code fixedBufferRegistry} (captured in RenderBuffersMixin) still holds the RT for the
     * no-shader path.
     */
    private static void registerFixed(RenderType rt) {
        if (rt == null) return;
        own(rt);
        if (fixedBufferRegistry != null && !GlintDrawBatch.sinks(Minecraft.getInstance().renderBuffers().bufferSource())) {
            putFixed(fixedBufferRegistry, rt);
        }
    }

    /** Every glint/glow {@link RenderType} this class mints, identity-tracked so the ImmediatelyFast compat
     *  mixin can route ONLY ours through IF's non-batched path. IF's {@code enhanced_batching} batches every
     *  consolidatable (QUADS) render type and toggles Iris's vertex-format state mid-flush, which desyncs the
     *  26.1 GpuDevice program cache to program 0 for custom render types under Iris ("No active program"
     *  spam). Routing ours direct (as without IF) avoids it while leaving the rest of the pack batched. Weak
     *  keys so LRU-evicted RTs drop out, no leak. */
    public static final Set<RenderType> OWNED_RENDER_TYPES =
            Collections.newSetFromMap(new WeakHashMap<>());

    /** True if {@code rt} is one of our glint/glow render types (see {@link #OWNED_RENDER_TYPES}). */
    public static boolean isOwnedRenderType(RenderType rt) {
        return rt != null && ((OwnedType) (Object) rt).customglint$owned();
    }

    // The mark RenderTypeMixin keeps on a RenderType. Buffer sources ask on every getBuffer call, where the weak
    // set's lookup was 2% of the render thread (JFR, world_glint).
    public interface OwnedType {
        boolean customglint$owned();
        void customglint$markOwned();
    }

    private static void own(RenderType rt) {
        OwnedType owned = (OwnedType) (Object) rt;
        if (owned.customglint$owned()) return;
        owned.customglint$markOwned();
        OWNED_RENDER_TYPES.add(rt);
    }

    public static void registerLiveFixedBuffer(RenderType rt) {
        if (rt == null) return;
        own(rt);
        MultiBufferSource.BufferSource main = Minecraft.getInstance().renderBuffers().bufferSource();
        if (GlintDrawBatch.sinks(main)) return;
        SequencedMap<RenderType, ByteBufferBuilder> live = main.fixedBuffers;
        // An immutable map (Iris/Sodium) is fine: the forward/shader path handles these RTs there.
        if (live != null) putFixed(live, rt);
    }

    // Fixed-buffer maps that refused a put (Iris and Sodium swap in immutable ones). Weak, identity-compared.
    private static final List<WeakReference<Map<RenderType, ByteBufferBuilder>>> REFUSED = new ArrayList<>();

    // Gives rt its own builder in fixed if it has none. The builder is native memory allocated before the put,
    // so a map that refuses it gets it closed and is skipped from then on: asking again every frame leaked one
    // builder per glint type per frame. False when fixed already refused.
    private static boolean putFixed(Map<RenderType, ByteBufferBuilder> fixed, RenderType rt) {
        if (fixed.containsKey(rt)) return true;
        for (WeakReference<Map<RenderType, ByteBufferBuilder>> ref : REFUSED) if (ref.get() == fixed) return false;
        ByteBufferBuilder b = new ByteBufferBuilder(rt.bufferSize());
        GlintProfiler.count(Stat.BUILDER_ALLOC);
        try {
            fixed.put(rt, b);
            GlintProfiler.count(Stat.FIXED_PUT);
            return true;
        } catch (UnsupportedOperationException e) {
            b.close();
            GlintProfiler.count(Stat.BUILDER_FREE);
            REFUSED.removeIf(r -> r.get() == null);
            REFUSED.add(new WeakReference<>(fixed));
            return false;
        }
    }

    // One-pass color layers
    // A simultaneous layer with several colors used to draw one pass per color: one RenderType, one model walk
    // and one vertex upload each. The MULTI programs (see GlintPipelines.variant) draw them all in one pass and
    // write what the separate passes added, so a five-color layer costs one pass. Off a shader pack only: under
    // one every glint layer is drawn by the post-Iris overlay instead.
    //
    // The factories decide it, not the call sites: color 0 of a combined layer returns the one-pass
    // RenderType and every other color returns null, which every caller already skips, so the fan-out loops
    // in core, compat and other mods need no change.
    public static final int ALL_COLORS = -1;
    // a color the one-pass RenderType already drew; the factories return null for it
    private static final int SKIP_PASS = -2;

    public static boolean combinesColors(Layer layer) {
        int n = layer.colors().length;
        return layer.simultaneous() && n > 1 && n <= CustomGlint.MAX_COLORS_PER_LAYER
                && !CustomGlint.isChromatic(layer) && !isShaderPackActive();
    }

    private static int passColorIdx(Layer layer, int colorIdx) {
        if (colorIdx < 0 || !combinesColors(layer)) return colorIdx;
        return colorIdx == 0 ? ALL_COLORS : SKIP_PASS;
    }

    // The UV shift between neighboring colors: each per-color pass sat 1/colors of a phase further along the
    // scroll, or along U for a static layer (GlintPipelines.scrollVector).
    private static float[] phaseStep(Layer layer) {
        float[] dir = layer.scrollDir() == CustomGlint.SCROLL_STATIC ? STATIC_PHASE_DIR : GlintPipelines.scrollUnit(layer.scrollDir());
        int n = Math.max(1, layer.colors().length);
        return new float[]{dir[0] / n, dir[1] / n};
    }
    private static final float[] STATIC_PHASE_DIR = {1.0f, 0.0f};

    /**
     * Glint for a block-model entity layer (mooshroom mushrooms, snow-golem pumpkin). Mirrors
     * {@link #forGlint}'s flat-item path (block parts carry block-atlas UVs, so the same atlas-calibrated
     * scale applies), but builds on {@link GlintPipelines#GLINT_BLOCK} (LEQUAL depth) + VIEW_OFFSET_Z. The
     * block is drawn by a DIFFERENT pipeline, so EQUAL would flicker against its depth; LEQUAL + a toward-camera
     * bias sits the glint just in front instead. Emitted via {@code submitCustomGeometry} by
     * {@link EntityGlintRender#submitBlockLayerGlintGlow}.
     */
    public static RenderType forBlockGlint(Data glint, int layerIdx, int colorIdx) {
        Layer layer = glint.layers()[layerIdx];
        ensureAtlasDims();
        final int atlasW = cachedAtlasW, atlasH = cachedAtlasH;
        if (CustomGlint.isChromatic(layer))
            return chromaticRT(layer, LayeringTransform.VIEW_OFFSET_Z_LAYERING, CT_BLOCK, atlasW / 16.0f, true, GlintPipelines.TRIM_NONE, null);
        int ci = passColorIdx(layer, colorIdx);
        if (ci == SKIP_PASS) return null;
        RtKey key = glintKey(K_BLOCK, layer, ci, layerIdx, null, null);
        RenderType cached = BY_BLOCK_GLINT.use(key);
        if (cached == null) {
            Identifier gray = getTexture(layer.design());
            if (gray == null) return null;
            final float scaleU = 8.0f * atlasW / 1024.0f;
            final float scaleV = 8.0f * atlasH / 512.0f;
            final float[] step = ci == ALL_COLORS ? phaseStep(layer) : null;
            Supplier<Matrix4f> anim = withPayload(itemScroll(layer, scaleU, scaleV, Math.max(ci, 0)), step, null);
            Identifier palette = step == null ? null : palette(layer.colors(), false).loc;
            cached = cacheNew(BY_BLOCK_GLINT, key, GlintPipelines.blockGlintType(
                    MOD_ID + ":custom_block_glint|" + nextRtSerial(), gray, TextureAtlas.LOCATION_BLOCKS,
                    LayeringTransform.VIEW_OFFSET_Z_LAYERING, anim, palette));
            if (palette != null) holdPalette(cached, layer.colors(), false);
        }
        registerLiveFixedBuffer(cached);
        return cached;
    }

    // Shared by the texture-glint factories below: the cached type for key, built on base (or its MULTI /
    // TRIM_MASK variant) when absent. The matrix is item-style (atlas-calibrated scaleU/scaleV) or armor-style
    // (pattern scale alone, model UV). Null when the design has no texture.
    private static RenderType textureGlint(RtCache<RtKey> cache, RtKey key, String namePrefix, Layer layer, int ci,
                                           RenderPipeline base, LayeringTransform layering, boolean itemMatrix,
                                           float scaleU, float scaleV, int trimMask, @Nullable TextureAtlasSprite trim) {
        return textureGlint(cache, key, namePrefix, layer, ci, base, layering, itemMatrix, scaleU, scaleV, trimMask,
                trim, null);
    }

    // trimFrom: see trimRect.
    private static RenderType textureGlint(RtCache<RtKey> cache, RtKey key, String namePrefix, Layer layer, int ci,
                                           RenderPipeline base, LayeringTransform layering, boolean itemMatrix,
                                           float scaleU, float scaleV, int trimMask, @Nullable TextureAtlasSprite trim,
                                           @Nullable TextureAtlasSprite trimFrom) {
        RenderType cached = cache.use(key);
        if (cached == null) {
            Identifier gray = getTexture(layer.design());
            if (gray == null) return null;
            final boolean multi = ci == ALL_COLORS;
            final int phase = multi ? 0 : ci;
            final float[] rect = trimRect(trim, trimFrom);
            Supplier<Matrix4f> anim = withPayload(
                    itemMatrix ? itemScroll(layer, scaleU, scaleV, phase) : modelScroll(layer, phase),
                    multi ? phaseStep(layer) : null, rect);
            Identifier palette = multi ? palette(layer.colors(), false).loc : null;
            cached = cacheNew(cache, key, GlintPipelines.glintType(MOD_ID + namePrefix + nextRtSerial(),
                    GlintPipelines.variant(base, multi, rect != null ? trimMask : GlintPipelines.TRIM_NONE),
                    gray, layering, anim, palette, trim != null ? trim.atlasLocation() : null));
            if (multi) holdPalette(cached, layer.colors(), false);
        }
        registerLiveFixedBuffer(cached);
        return cached;
    }

    // Armor glint matches armor_cutout_no_cull's VIEW_OFFSET_Z layering (EQUAL depth, D-ε) so the
    // glint depth-test lands exactly on the armor depth. See the project_armor_glint_bleed_fix memory.
    // Elytra/capes need no special casing here: the EQUAL depth test already lands only on the nearest
    // surface the equipment draw wrote, so the wing's far face never passes and the additive glint can't
    // double. (Culling them was tried and is wrong, see the mirrored-wing note on
    // GlintPipelines.CHROMATIC_OVERLAY_WING.) Only the post-shader overlay path, which has no such depth
    // test, needs the wing pre-pass.
    public static RenderType forArmorGlint(Data glint, int layerIdx, int colorIdx) {
        return forArmorGlint(glint, layerIdx, colorIdx, GlintPipelines.TRIM_NONE, null);
    }

    // Trim glint
    // A vanilla trim is drawn on the armor's own geometry at the armor's own depth, so depth alone can't tell a
    // trim texel from an armor texel, and an EQUAL-depth glint lands on both. trim is the piece's trim sprite
    // (EquipmentLayerRendererMixin captures it from vanilla's lookup): with TRIM_EXCLUDE the glint skips every
    // texel the trim covers, with TRIM_ONLY it draws on those alone, both tested against the trim atlas with
    // vanilla's own cutout. So the piece's glint stays off its trim, and a trim glint goes on the trim alone.
    //
    // 1.20.1 draws the trim again over the armor glint and then the trim glint with a polygon offset, because
    // its glint shard can't sample a second texture. Here the glint programs take the mask directly, so there
    // is no second trim draw, no flush ordering to manage, and the same masking holds under a shader pack (the
    // overlay programs take it too, see forArmorGlintOverlayNormal).
    public static RenderType forArmorGlint(Data glint, int layerIdx, int colorIdx, int trimMask,
                                           @Nullable TextureAtlasSprite trim) {
        Layer layer = glint.layers()[layerIdx];
        if (trim == null) trimMask = GlintPipelines.TRIM_NONE;
        // Armor samples its own 0..1 texture UV spanning a large area, so use a SMALL noise scale
        // (CHROMATIC_MODEL_UV_SCALE) to read as an oil-slick rather than a tiny tiled grid.
        if (CustomGlint.isChromatic(layer))
            return chromaticRT(layer, LayeringTransform.VIEW_OFFSET_Z_LAYERING, CT_ARMOR, CHROMATIC_MODEL_UV_SCALE,
                    false, trimMask, trimMask == GlintPipelines.TRIM_NONE ? null : trim);
        int ci = passColorIdx(layer, colorIdx);
        if (ci == SKIP_PASS) return null;
        TextureAtlasSprite t = trimMask == GlintPipelines.TRIM_NONE ? null : trim;
        RtKey key = glintKey(K_ARMOR | (trimMask << 12), layer, ci, -1, t, null);
        return textureGlint(BY_ARMOR_GLINT, key, ":custom_armor_glint|", layer, ci, GlintPipelines.GLINT_COLOR,
                LayeringTransform.VIEW_OFFSET_Z_LAYERING, false, 1.0f, 1.0f, trimMask, t);
    }

    /**
     * Entity body glint (pigs, cows, zombies, … anything rendered through entityCutoutNoCull).
     * Aliases {@link #forEntityBodyGlint}; separate method only for caller clarity.
     */
    public static RenderType forEntityGlint(Data glint, int layerIdx, int colorIdx) {
        return forEntityBodyGlint(glint, layerIdx, colorIdx);
    }

    // Entity bodies render through entityCutoutNoCull (no polygon offset / no VIEW_OFFSET_Z_LAYERING).
    // forArmorGlint uses EQUAL + VIEW_OFFSET_Z_LAYERING, wrong offset → invisible on a body draw.
    // This variant keeps EQUAL + NO_LAYERING so depth matches, and scale 1.0 matches forArmorGlint visually.
    // (Named for horse armor in 1.20.1/1.21.1, where it backed barding; in 26.1 barding routes through the
    // unified EquipmentLayerRenderer → forArmorGlint; this method now backs the entity-body path and the layer chromatic fallbacks.)
    public static RenderType forEntityBodyGlint(Data glint, int layerIdx, int colorIdx) {
        Layer layer = glint.layers()[layerIdx];
        // Entity bodies sample their own 0..1 model UV, same small chromatic scale as armor.
        if (CustomGlint.isChromatic(layer)) return chromaticRT(layer, LayeringTransform.NO_LAYERING, CT_ENTITY_BODY, CHROMATIC_MODEL_UV_SCALE);
        int ci = passColorIdx(layer, colorIdx);
        if (ci == SKIP_PASS) return null;
        RtKey key = glintKey(K_ENTITY_BODY, layer, ci, layerIdx, null, null);
        return textureGlint(BY_ENTITY_BODY_GLINT, key, ":custom_entity_body_glint|", layer, ci,
                GlintPipelines.GLINT_COLOR, LayeringTransform.NO_LAYERING, false, 1.0f, 1.0f, GlintPipelines.TRIM_NONE, null);
    }

    /**
     * Entity LAYER glint (sheep wool, slime outer cube, saddle, stray clothing, any {@code RenderLayer}
     * surface caught by {@code SubmitNodeCollectionMixin}). Same design + scroll as {@link #forEntityBodyGlint}
     * but on {@link GlintPipelines#GLINT_LEQUAL} + a toward-camera {@code VIEW_OFFSET_Z} nudge instead of the
     * body's EQUAL + NO_LAYERING. Layer surfaces are drawn by a different pipeline than our glint and sit
     * flush on / translucent over the base body, so EQUAL flickers on the ~1 ULP raster mismatch between the
     * two draws (the reported sheep-wool / slime shimmer); LEQUAL is deterministic and the nudge sits the
     * glint just in front of the layer. The base body stays on {@link #forEntityBodyGlint} (EQUAL), where it
     * rasterises identically to its own draw and so is stable already.
     */
    public static RenderType forEntityLayerGlint(Data glint, int layerIdx, int colorIdx) {
        Layer layer = glint.layers()[layerIdx];
        // Chromatic layers keep the body's chromatic RT (NO_LAYERING); the flicker fix is for the design path.
        if (CustomGlint.isChromatic(layer)) return forEntityBodyGlint(glint, layerIdx, colorIdx);
        int ci = passColorIdx(layer, colorIdx);
        if (ci == SKIP_PASS) return null;
        RtKey key = glintKey(K_ENTITY_LAYER, layer, ci, layerIdx, null, null);
        return textureGlint(BY_ENTITY_LAYER_GLINT, key, ":custom_entity_layer_glint|", layer, ci,
                GlintPipelines.GLINT_LEQUAL, LayeringTransform.VIEW_OFFSET_Z_LAYERING, false, 1.0f, 1.0f,
                GlintPipelines.TRIM_NONE, null);
    }

    /**
     * TRANSLUCENT entity-layer glint (slime outer shell). Reuses the {@link GlintPipelines#GLINT_OVERLAY}
     * pipeline (ALWAYS depth so it draws ON TOP of the translucent shell, additive GLINT blend) with an
     * in-shader occlusion test against the STABLE opaque-depth snapshot ({@link #SOLID_DEPTH_ID}) instead of
     * the shell's re-sorted depth. Drawn in-place at renderTranslucent TAIL by {@code
     * EntityGlintRender.drainTranslucentLayerGlints}; white dummy cutout (the shell geometry IS the shape).
     * Chromatic layers fall back to the body chromatic RT (rare combo).
     */
    public static RenderType forEntityTranslucentLayerGlint(Data glint, int layerIdx, int colorIdx) {
        Layer layer = glint.layers()[layerIdx];
        if (CustomGlint.isChromatic(layer)) return forEntityBodyGlint(glint, layerIdx, colorIdx);
        RtKey key = glintKey(K_TRANSLAYER, layer, colorIdx, layerIdx, null, null);
        RenderType cached = BY_GLINT_OVERLAY.use(key);
        if (cached == null) {
            Identifier gray = getTexture(layer.design());
            if (gray == null) return null;
            cached = cacheNew(BY_GLINT_OVERLAY, key, GlintPipelines.glintOverlayType(
                    MOD_ID + ":custom_translayer_glint|" + nextRtSerial(), gray, getWhiteTexture(), SOLID_DEPTH_ID,
                    modelScroll(layer, colorIdx)));
        }
        registerLiveFixedBuffer(cached);
        return cached;
    }

    public static RenderType forGlint(Data glint, int layerIdx, boolean isItem, int colorIdx) {
        return itemGlint(glint, layerIdx, isItem, colorIdx, GlintPipelines.TRIM_NONE, null, null);
    }

    // Item form of a trimmed armor piece
    // Its item model draws the trim as a second layer on the same quads' plane, from a trims/items/ sprite, so
    // depth can't tell the trim from the piece, as on the worn piece (see forArmorGlint). Item quads carry atlas
    // UVs, so the mask rect maps those: the trim's own quads are already on its texels, and a quad of the piece
    // under it is mapped from its own sprite onto the trim's.

    // The piece's glint on its quads of sprite base, kept off the trim.
    public static RenderType forItemGlintOffTrim(Data glint, int layerIdx, int colorIdx, TextureAtlasSprite base,
                                                 TextureAtlasSprite trim) {
        return itemGlint(glint, layerIdx, true, colorIdx, GlintPipelines.TRIM_EXCLUDE, trim, base);
    }

    // The trim's glint on the trim's own quads, on its texels alone.
    public static RenderType forItemTrimGlint(Data glint, int layerIdx, int colorIdx, TextureAtlasSprite trim) {
        return itemGlint(glint, layerIdx, true, colorIdx, GlintPipelines.TRIM_ONLY, trim, trim);
    }

    private static RenderType itemGlint(Data glint, int layerIdx, boolean isItem, int colorIdx, int trimMask,
                                        @Nullable TextureAtlasSprite trim, @Nullable TextureAtlasSprite trimFrom) {
        // isItem=true → flat item model → atlas-calibrated 8× scale (matches vanilla glint()).
        // isItem=false → 3D entity model (trident, etc.) → 1.0 for visible pattern detail.
        // 26.1: ModelManager.getAtlas is gone (atlas lives on the private AtlasManager). The block
        // atlas is registered in TextureManager under LOCATION_BLOCKS; read its dims there.
        // Pattern density across a sprite = scale * (spritePx / atlasDim), so scale must track the
        // atlas dimension to keep density (and thus the on-screen look) constant as the atlas grows.
        // The asymmetric 1024/512 denominators are the empirically-square 1.20.1/1.21.1 calibration:
        // they yield density_U = spriteW/128, density_V = spriteH/64, the proven values. On the larger
        // 2048² atlas this resolves to scaleU=16, scaleV=32, the bigger numbers just offset the bigger
        // atlas; the density (16*16/2048 = 16/64) is identical to the 1.21.1 atlas (8*16/512 = 16/64).
        // A previous port collapsed both to /2048 thinking the larger V scale was "too dense"; that
        // actually quartered V density and squared the designs. Do NOT re-symmetrize these.
        ensureAtlasDims();
        final int atlasW = cachedAtlasW, atlasH = cachedAtlasH;
        Layer layer = glint.layers()[layerIdx];
        if (CustomGlint.isChromatic(layer)) {
            // Flat items sample the block atlas (UV0 spans only spritePx/atlasPx) → scale up toward the GUI
            // density, then × CHROMATIC_FLAT_ITEM_MATCH to land on worn-armor's cell scale; 3D items (trident)
            // sample their own 0..1 model UV → scale 1.
            float uvScale = isItem ? (atlasW / 16.0f) * CHROMATIC_FLAT_ITEM_MATCH : 1.0f;
            return chromaticRT(layer, LayeringTransform.NO_LAYERING, isItem ? CT_ITEM_FLAT : CT_ITEM_3D, uvScale,
                    false, trimMask, trim, trimFrom);
        }
        int ci = passColorIdx(layer, colorIdx);
        if (ci == SKIP_PASS) return null;
        // layerIdx is in the key so two equal layers at different indices get two RenderTypes. One RenderType
        // twice in applyGlint's VertexMultiConsumer is the "Duplicate delegates" crash under Embeddium/Sodium.
        RtKey key = glintKey(K_ITEM | (isItem ? K_FLAG_A : 0) | (trimMask << 12), layer, ci, layerIdx, trim, trimFrom);
        return textureGlint(BY_GLINT, key, ":custom_glint|", layer, ci, GlintPipelines.GLINT_COLOR,
                LayeringTransform.NO_LAYERING, true,
                isItem ? (8.0f * atlasW / 1024.0f) : 1.0f, isItem ? (8.0f * atlasH / 512.0f) : 1.0f,
                trimMask, trim, trimFrom);
    }

    public static int computeAnimatedColor(Data glint, int layerIdx) {
        return computeAnimatedColor(glint, layerIdx, 0.0f);
    }

    /** As {@link #computeAnimatedColor(Data,int)} but shifts the colour loop by {@code phaseFraction} of a
     *  full cycle (0.5 = half a loop), so the glow outline ring can run out of phase with the surface tint
     *  (see {@link #GLOW_RING_PHASE_OFFSET}). */
    public static int computeAnimatedColor(Data glint, int layerIdx, float phaseFraction) {
        Minecraft mc = Minecraft.getInstance();
        long gameTime = mc.level != null ? mc.level.getGameTime() : 0;
        return packAdjustedColor(glint, layerIdx, computeAnimatedColorAt(glint, layerIdx, gameTime, phaseFraction));
    }

    /** GUI variant of {@link #computeAnimatedColor}: animates off wall-clock ticks ({@code Util.getMillis()/50})
     *  so a multi-color cycle keeps moving on GUI icons shown with no level loaded (main menu, off-world
     *  inventory screens), where {@code getGameTime()} is pinned to 0 and the world variant would freeze on
     *  color 0. The world path stays on game time so it still pauses with the game. */
    public static int computeAnimatedColorGui(Data glint, int layerIdx) {
        return computeAnimatedColorAt(glint, layerIdx, Util.getMillis() / 50L, 0.0f);
    }

    private static int computeAnimatedColorAt(Data glint, int layerIdx, long gameTime, float phaseFraction) {
        Layer[] layers = glint.layers();
        // A decoded Data may legally hold zero layers ({"layers":[]} via give-NBT / datapack / crafted
        // packet, Data.CODEC sets no minimum). Call sites that pass a fixed index 0 only null-check, so
        // guard here against an AIOOBE on the render thread.
        if (layerIdx < 0 || layerIdx >= layers.length) return 0xFFFFFFFF;
        Layer layer = layers[layerIdx];
        return computeAnimatedGlowColorAt(layer.colors(), gameTime, layer.speed(), layer.interpolate(), phaseFraction);
    }

    /** Per-channel linear blend between two ARGB colours. {@code frac} in [0,1] weights {@code c2}. */
    private static int lerpArgb(int c1, int c2, float frac) {
        int a = (int)(((c1 >> 24) & 0xFF) * (1 - frac) + ((c2 >> 24) & 0xFF) * frac);
        int r = (int)(((c1 >> 16) & 0xFF) * (1 - frac) + ((c2 >> 16) & 0xFF) * frac);
        int g = (int)(((c1 >>  8) & 0xFF) * (1 - frac) + ((c2 >>  8) & 0xFF) * frac);
        int b = (int)((c1         & 0xFF) * (1 - frac) + (c2         & 0xFF) * frac);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    /** Animates through an int[] color array using game time. Default speed=1, interpolate=true. */
    public static int computeAnimatedGlowColor(int[] colors) {
        return computeAnimatedGlowColor(colors, 1.0f, true);
    }

    /** As above at a chosen {@code speed} (a higher speed cycles faster, mirroring the glint layer speed) and
     *  either blending between colors ({@code interpolate}) or stepping hard between them. */
    public static int computeAnimatedGlowColor(int[] colors, float speed, boolean interpolate) {
        return computeAnimatedGlowColor(colors, speed, interpolate, 0.0f);
    }

    /** Phase offset (fraction of a full colour loop) applied to the glow OUTLINE ring so it never shows the
     *  same colour as the item's surface/edge tint at the same instant. Half a cycle = maximum contrast:
     *  when the edge is on one colour, the ring sits half a step behind it. The surface tint
     *  (the full mod's {@code GlowTintSource}) animates at offset 0; the ring
     *  ({@code GuiRendererMixin} halo, {@code EntityGlintRender} outline) at this offset. */
    public static final float GLOW_RING_PHASE_OFFSET = 0.5f;

    /** As {@link #computeAnimatedGlowColor(int[],float,boolean)} but shifts the loop by {@code phaseFraction}
     *  of a full cycle (0.5 = half a loop), for the out-of-phase glow ring. */
    public static int computeAnimatedGlowColor(int[] colors, float speed, boolean interpolate, float phaseFraction) {
        Minecraft mc = Minecraft.getInstance();
        long gameTime = mc.level != null ? mc.level.getGameTime() : 0;
        return computeAnimatedGlowColorAt(colors, gameTime, speed, interpolate, phaseFraction);
    }

    /** GUI variant of {@link #computeAnimatedGlowColor}: wall-clock ticks so a multi-color glow halo keeps
     *  animating on off-world GUI icons (see {@link #computeAnimatedColorGui}). */
    public static int computeAnimatedGlowColorGui(int[] colors) {
        return computeAnimatedGlowColorGui(colors, 1.0f, true);
    }

    public static int computeAnimatedGlowColorGui(int[] colors, float speed, boolean interpolate) {
        return computeAnimatedGlowColorAt(colors, Util.getMillis() / 50L, speed, interpolate, 0.0f);
    }

    private static int computeAnimatedGlowColorAt(int[] colors, long gameTime, float speed, boolean interpolate, float phaseFraction) {
        if (colors.length == 0) return 0xFFFFFFFF;
        if (colors.length == 1) return colors[0];
        if (!Float.isFinite(speed) || speed <= 0) speed = 1.0f;
        float totalTicks = (20.0f * colors.length) / speed;
        float t = (gameTime % Math.max(1L, (long) totalTicks)) / totalTicks * colors.length;
        // Shift by phaseFraction of the loop and wrap back into [0, length).
        t = (((t + phaseFraction * colors.length) % colors.length) + colors.length) % colors.length;
        int idx = (int) t % colors.length;
        if (!interpolate) return colors[idx];
        float frac = t - (int) t;
        return lerpArgb(colors[idx], colors[(idx + 1) % colors.length], frac);
    }

    /** Reload hooks appended by compat modules; invoked by {@link #clearTextures()} so each
     *  compat can release its own {@code DynamicTexture}s without {@code CustomGlintRenderer}
     *  needing to know about them. */
    public static final List<Runnable> additionalReloadCleanup = new CopyOnWriteArrayList<>();

    private static String texTag(Identifier t) {
        return t.getNamespace() + "_" + t.getPath().replace('/', '_');
    }

    /**
     * Shared base for the mod's wrapping {@link VertexConsumer}s. 26.1.2 added two abstract methods to
     * the interface that every wrapper would otherwise have to implement: the single-arg
     * {@code setColor(int packedARGB)} and {@code setLineWidth(float)}. This base implements both once.
     * {@code setColor(int)} unpacks to the subclass's own {@code setColor(r,g,b,a)}, so each wrapper's
     * color policy (no-op, force-override, pass-through) is honored, and {@code setLineWidth} is a
     * no-op (these wrappers never drive line geometry).
     */
    private abstract static class WrappingConsumer implements VertexConsumer {
        @Override public VertexConsumer setColor(int argb) {
            return setColor((argb >> 16) & 0xFF, (argb >> 8) & 0xFF, argb & 0xFF, (argb >>> 24) & 0xFF);
        }
        @Override public VertexConsumer setLineWidth(float width) { return this; }
    }

    /** Wraps a VertexConsumer and overrides vertex colors with a fixed RGBA value, forwarding
     *  uv/overlay/uv2/normal to the wrapped buffer. Forwarding those is required when the underlying
     *  buffer uses a full entity vertex format (POSITION_COLOR_TEX_OVERLAY_LIGHTMAP_NORMAL); dropping
     *  them leaves the BufferBuilder with unfilled elements and crashes on endVertex. This is the color
     *  injector for the glint layers (ItemRendererMixin) and the glow-mask silhouettes. */
    public static final class FullColorOverrideConsumer extends WrappingConsumer {
        private final VertexConsumer wrapped;
        private final int r, g, b, a, argb;
        public FullColorOverrideConsumer(VertexConsumer wrapped, int r, int g, int b, int a) {
            this.wrapped = wrapped; this.r = r; this.g = g; this.b = b; this.a = a;
            this.argb = (a << 24) | (r << 16) | (g << 8) | b;
        }
        @Override public VertexConsumer addVertex(float x, float y, float z) { wrapped.addVertex(x, y, z); return this; }
        @Override public VertexConsumer addVertex(Matrix4fc m, float x, float y, float z) { wrapped.addVertex(m, x, y, z); return this; }
        // Straight to the wrapped 11-argument write, which is the one BufferBuilder does in one go; the default
        // goes element by element through this wrapper.
        @Override public void addVertex(float x, float y, float z, int color, float u, float v, int overlay, int light,
                                        float nx, float ny, float nz) {
            wrapped.addVertex(x, y, z, argb, u, v, overlay, light, nx, ny, nz);
        }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { return wrapped.setColor(this.r, this.g, this.b, this.a); }
        @Override public VertexConsumer setColor(float r, float g, float b, float a) { return wrapped.setColor(this.r, this.g, this.b, this.a); }
        @Override public VertexConsumer setUv(float u, float v) { return wrapped.setUv(u, v); }
        @Override public VertexConsumer setUv1(int u, int v) { return wrapped.setUv1(u, v); }
        @Override public VertexConsumer setUv2(int u, int v) { return wrapped.setUv2(u, v); }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return wrapped.setNormal(x, y, z); }
    }

    /** Writes each vertex to every glint layer's buffer in that layer's color. An item's glint is one of these
     *  for all its quads. Vanilla's {@code VertexMultiConsumer.Multiple} allocates a lambda per vertex, and with a
     *  {@link FullColorOverrideConsumer} per layer under it that was 29% of everything a frame of glinted items
     *  allocated (JFR, world_glint). */
    public static final class GlintLayerFan extends WrappingConsumer {
        private VertexConsumer[] layers;
        private int[] argb;
        private int count;
        private final Vector3f pos = new Vector3f(), normal = new Vector3f();
        public GlintLayerFan(VertexConsumer[] layers, int[] argb) {
            this.layers = layers; this.argb = argb; this.count = layers.length;
        }
        // An empty fan, refilled per item with clear() and add(): the item draw keeps one for every item.
        public GlintLayerFan() {
            this(new VertexConsumer[CustomGlint.MAX_LAYERS], new int[CustomGlint.MAX_LAYERS]);
            count = 0;
        }
        public void clear() {
            Arrays.fill(layers, 0, count, null);
            count = 0;
        }
        public void add(VertexConsumer layer, int color) {
            if (count == layers.length) {
                layers = Arrays.copyOf(layers, count * 2);
                argb = Arrays.copyOf(argb, count * 2);
            }
            layers[count] = layer;
            argb[count++] = color;
        }
        public boolean isEmpty() { return count == 0; }
        // VertexConsumer.putBakedQuad with its two vectors kept here: the default allocates five per quad, which
        // was 32 to 48% of a frame's allocation once the two costs above were gone (JFR, world_glint and the
        // backpack icons). Transformed once for all layers.
        @Override public void putBakedQuad(PoseStack.Pose pose, BakedQuad quad, QuadInstance instance) {
            Matrix4f matrix = pose.pose();
            pose.transformNormal(quad.direction().getUnitVec3f(), normal);
            int emission = quad.materialInfo().lightEmission();
            int overlay = instance.overlayCoords();
            for (int vertex = 0; vertex < 4; vertex++) {
                matrix.transformPosition(quad.position(vertex), pos);
                long uv = quad.packedUV(vertex);
                float u = UVPair.unpackU(uv);
                float v = UVPair.unpackV(uv);
                int light = instance.getLightCoordsWithEmission(vertex, emission);
                applyBakedNormals(normal, quad.bakedNormals(), vertex, pose.normal());
                for (int i = 0; i < count; i++) {
                    layers[i].addVertex(pos.x, pos.y, pos.z, argb[i], u, v, overlay, light, normal.x, normal.y, normal.z);
                }
            }
        }
        @Override public void addVertex(float x, float y, float z, int color, float u, float v, int overlay, int light,
                                        float nx, float ny, float nz) {
            for (int i = 0; i < count; i++) layers[i].addVertex(x, y, z, argb[i], u, v, overlay, light, nx, ny, nz);
        }
        @Override public VertexConsumer addVertex(float x, float y, float z) {
            for (int i = 0; i < count; i++) layers[i].addVertex(x, y, z);
            return this;
        }
        @Override public VertexConsumer addVertex(Matrix4fc m, float x, float y, float z) {
            for (int i = 0; i < count; i++) layers[i].addVertex(m, x, y, z);
            return this;
        }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) {
            for (int i = 0; i < count; i++) layers[i].setColor(argb[i]);
            return this;
        }
        @Override public VertexConsumer setColor(float r, float g, float b, float a) {
            for (int i = 0; i < count; i++) layers[i].setColor(argb[i]);
            return this;
        }
        @Override public VertexConsumer setUv(float u, float v) {
            for (int i = 0; i < count; i++) layers[i].setUv(u, v);
            return this;
        }
        @Override public VertexConsumer setUv1(int u, int v) {
            for (int i = 0; i < count; i++) layers[i].setUv1(u, v);
            return this;
        }
        @Override public VertexConsumer setUv2(int u, int v) {
            for (int i = 0; i < count; i++) layers[i].setUv2(u, v);
            return this;
        }
        @Override public VertexConsumer setNormal(float x, float y, float z) {
            for (int i = 0; i < count; i++) layers[i].setNormal(x, y, z);
            return this;
        }
    }

    /** A VertexConsumer that discards everything written to it. Returned by {@code ItemRendererMixin}'s
     *  foil-buffer hook under an active shader pack: the item glint is drawn by the post-Iris overlay, so
     *  nothing should draw in-phase (an in-phase glint goes SOLID under a pack), and vanilla's enchant foil
     *  (for an enchanted item) is written here and swallowed, so our glint always EATS the vanilla foil
     *  instead of the two stacking. That is the same result the in-phase buffer replacement gives off the
     *  pack. */
    public static final VertexConsumer NO_OP_CONSUMER = new WrappingConsumer() {
        @Override public VertexConsumer addVertex(float x, float y, float z) { return this; }
        @Override public VertexConsumer addVertex(Matrix4fc m, float x, float y, float z) { return this; }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { return this; }
        @Override public VertexConsumer setColor(float r, float g, float b, float a) { return this; }
        @Override public VertexConsumer setUv(float u, float v) { return this; }
        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
    };

    /** Wraps a VertexConsumer and records each vertex's eye-space position into a shared
     *  {minX,minY,minZ,maxX,maxY,maxZ} accumulator. Feeds {@code glowMaskBox}, the per-object screen-space
     *  bounds the composite pass scissors to so each glow ring only touches its own region. */
    public static final class AABBTrackingConsumer extends WrappingConsumer {
        private final VertexConsumer wrapped;
        private final float[] minMax;
        public AABBTrackingConsumer(VertexConsumer wrapped, float[] minMax) {
            this.wrapped = wrapped; this.minMax = minMax;
        }
        private void track(float x, float y, float z) {
            GlintProfiler.count(Stat.GLOW_VERTICES);
            if (x < minMax[0]) minMax[0] = x;
            if (y < minMax[1]) minMax[1] = y;
            if (z < minMax[2]) minMax[2] = z;
            if (x > minMax[3]) minMax[3] = x;
            if (y > minMax[4]) minMax[4] = y;
            if (z > minMax[5]) minMax[5] = z;
        }
        // Render thread only, like the mask draws themselves.
        private static final Vector3f QUAD_POS = new Vector3f(), QUAD_NORMAL = new Vector3f();
        // VertexConsumer.putBakedQuad with its vectors kept: under a pack the default's five per quad were 12%
        // of what a frame of glowing items allocated and 37% for dropped backpacks (JFR 010345, world_glint_glow
        // and world_sophisticatedbackpacks_glint_glow). With no pack the JIT drops them (see TRIED in
        // port-26.1.2.md, perf mods round 5).
        @Override public void putBakedQuad(PoseStack.Pose pose, BakedQuad quad, QuadInstance instance) {
            Matrix4f matrix = pose.pose();
            Vector3f pos = QUAD_POS, normal = QUAD_NORMAL;
            pose.transformNormal(quad.direction().getUnitVec3f(), normal);
            int emission = quad.materialInfo().lightEmission();
            int overlay = instance.overlayCoords();
            for (int vertex = 0; vertex < 4; vertex++) {
                matrix.transformPosition(quad.position(vertex), pos);
                long uv = quad.packedUV(vertex);
                int color = ARGB.multiply(instance.getColor(vertex), quad.bakedColors().color(vertex));
                int light = instance.getLightCoordsWithEmission(vertex, emission);
                applyBakedNormals(normal, quad.bakedNormals(), vertex, pose.normal());
                addVertex(pos.x, pos.y, pos.z, color, UVPair.unpackU(uv), UVPair.unpackV(uv), overlay, light,
                        normal.x, normal.y, normal.z);
            }
        }
        @Override public void addVertex(float x, float y, float z, int color, float u, float v, int overlay, int light,
                                        float nx, float ny, float nz) {
            track(x, y, z);
            wrapped.addVertex(x, y, z, color, u, v, overlay, light, nx, ny, nz);
        }
        @Override public VertexConsumer addVertex(float x, float y, float z) {
            track(x, y, z);
            wrapped.addVertex(x, y, z);
            return this;
        }
        @Override public VertexConsumer addVertex(Matrix4fc m, float x, float y, float z) {
            float tx = m.m00() * x + m.m10() * y + m.m20() * z + m.m30();
            float ty = m.m01() * x + m.m11() * y + m.m21() * z + m.m31();
            float tz = m.m02() * x + m.m12() * y + m.m22() * z + m.m32();
            track(tx, ty, tz);
            wrapped.addVertex(m, x, y, z);
            return this;
        }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { return wrapped.setColor(r, g, b, a); }
        @Override public VertexConsumer setColor(float r, float g, float b, float a) { return wrapped.setColor(r, g, b, a); }
        @Override public VertexConsumer setUv(float u, float v) { return wrapped.setUv(u, v); }
        @Override public VertexConsumer setUv1(int u, int v) { return wrapped.setUv1(u, v); }
        @Override public VertexConsumer setUv2(int u, int v) { return wrapped.setUv2(u, v); }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return wrapped.setNormal(x, y, z); }
    }

    // Shader-mod detection
    // Reflective (via IrisApi) so we don't need a compileOnly dep on Iris. The three Method handles are
    // resolved once and cached. Used as a timing switch: under an active pack the glow drain happens mid-framegraph
    // (where Iris hijacks our framebuffer into its gbuffer → black screen), so the drain is relocated to
    // LevelRendererMixin (renderLevel TAIL, post-Iris) and the AfterWeather drain in CustomGlintClientInit
    // skips itself here. The actual pipeline→program wiring under a pack is handled by IrisCompat, not here.
    private static volatile boolean SHADER_LOOKUP_DONE = false;
    private static volatile Method SHADER_GET_INSTANCE = null;
    private static volatile Method SHADER_IS_IN_USE = null;
    private static volatile Method SHADER_IS_SHADOW_PASS = null;

    /** Per-frame cache of {@link #computeShaderPackActive()}. A shader pack can't toggle mid-frame, and the
     *  reflective {@code isShaderPackInUse} probe is hit many times per frame (per equipment layer per wearer,
     *  every chromatic gate, every drain), so resolve it once in {@code RenderFrameEvent.Pre}. */
    private static volatile boolean frameShaderActive;

    public static void refreshFrameShaderActive() { frameShaderActive = computeShaderPackActive(); }

    // False inside a GUI picture even with a pack on: the pack's programs run for the level only, so a picture's
    // glint draws in phase, and the overlay queues a pack routes glint to are never drained for a picture.
    public static boolean isShaderPackActive() { return frameShaderActive && !guiFigure; }

    // The frame's answer alone, GUI pictures included.
    public static boolean shaderPackInUse() { return frameShaderActive; }

    // Set while a mob is drawn into a GUI picture (GuiEntityRendererMixin). Render thread only.
    private static boolean guiFigure;
    public static boolean isGuiFigure() { return guiFigure; }
    public static void setGuiFigure(boolean on) { guiFigure = on; }

    private static boolean computeShaderPackActive() {
        if (!SHADER_LOOKUP_DONE) {
            synchronized (CustomGlintRenderer.class) {
                if (!SHADER_LOOKUP_DONE) {
                    try {
                        // Iris ships the same API package on both loaders, do not change this path.
                        Class<?> api = Class.forName(IrisCompat.API_CLASS);
                        SHADER_GET_INSTANCE = api.getMethod("getInstance");
                        SHADER_IS_IN_USE = api.getMethod("isShaderPackInUse");
                        SHADER_IS_SHADOW_PASS = api.getMethod("isRenderingShadowPass");
                    } catch (Throwable ignored) {
                        SHADER_GET_INSTANCE = null;
                        SHADER_IS_IN_USE = null;
                        SHADER_IS_SHADOW_PASS = null;
                    }
                    SHADER_LOOKUP_DONE = true;
                }
            }
        }
        if (SHADER_IS_IN_USE == null) return false;
        GlintProfiler.count(Stat.IRIS_CALL);
        try {
            return (Boolean) SHADER_IS_IN_USE.invoke(irisApi());
        } catch (Throwable t) {
            return false;
        }
    }

    // IrisApi.getInstance() returns its one instance; asked for once, where each probe asked again (two
    // reflective calls per queued overlay job under a pack, 289 probes a frame in suite 225609 world_glint).
    @Nullable private static Object irisApiInstance;
    private static Object irisApi() throws ReflectiveOperationException {
        Object api = irisApiInstance;
        if (api == null) irisApiInstance = api = SHADER_GET_INSTANCE.invoke(null);
        return api;
    }

    /**
     * Whether Iris is CURRENTLY rendering its shadow map. Unlike {@link #isShaderPackActive()} this is NOT
     * frame-cached: the shadow pass is a sub-phase of a frame that toggles on and off mid-frame, so it must
     * be probed live. Under a pack Iris re-renders every entity + its worn equipment into the shadow map
     * through the same {@code ModelFeatureRenderer.renderModel} path the camera pass uses, so our in-phase
     * silhouette tee ({@link #fanBodyGlow}/{@link #fanLayerGlow}) and the armor/item outline queues would
     * capture a SECOND copy posed for the light's viewpoint. The world drain then flushes it against the
     * camera view, producing a detached duplicate outline that slides as the camera turns. Every capture /
     * queue entry point bails when this is true. Reflective (no compileOnly Iris dep); false without Iris.
     */
    public static boolean isInShadowPass() {
        // Reuse the shader-detection lookup (resolves SHADER_IS_SHADOW_PASS in the same block).
        if (!frameShaderActive) return false;   // no pack ⇒ no shadow pass; also skips the reflection cost.
        if (SHADER_IS_SHADOW_PASS == null || SHADER_GET_INSTANCE == null) return false;
        GlintProfiler.count(Stat.IRIS_CALL);
        try {
            return (Boolean) SHADER_IS_SHADOW_PASS.invoke(irisApi());
        } catch (Throwable t) {
            return false;
        }
    }

    static {
        GlintProfiler.gauge("rt.item", BY_GLINT::size);
        GlintProfiler.gauge("rt.armor", BY_ARMOR_GLINT::size);
        GlintProfiler.gauge("rt.entity", () -> BY_ENTITY_BODY_GLINT.size() + BY_ENTITY_LAYER_GLINT.size());
        GlintProfiler.gauge("rt.block", BY_BLOCK_GLINT::size);
        GlintProfiler.gauge("rt.chromatic", BY_CHROMATIC::size);
        GlintProfiler.gauge("rt.overlay", () -> BY_CHROMATIC_OVERLAY.size() + BY_GLINT_OVERLAY.size());
        GlintProfiler.gauge("rt.glowMask", () -> BY_GLOW_MASK.size() + BY_WING_DEPTH.size());
        GlintProfiler.gauge("buffer.ownTypes", OWNED_RENDER_TYPES::size);
        GlintProfiler.gauge("buffer.mainFixed", () -> fixedBufferRegistry == null ? -1 : fixedBufferRegistry.size());
        GlintProfiler.gauge("buffer.glowBodyFixed", GLOW_BODY_FIXED::size);
        GlintProfiler.gauge("buffer.adoptedSources", ADOPTED::size);
        GlintProfiler.gauge("texture.designs", textureCache::size);
        GlintProfiler.gauge("texture.palettes", paletteCache::size);
        GlintProfiler.gauge("texture.guiAtlasCells", guiDesignCell::size);
    }
}
