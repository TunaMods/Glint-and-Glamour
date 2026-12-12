package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.shaders.BlendMode;
import com.mojang.blaze3d.shaders.Uniform;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectSortedMaps;
import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.SimpleTexture;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemDisplayContext;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;
import net.neoforged.neoforge.client.model.IQuadTransformer;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import org.joml.Matrix4f;
import org.joml.Matrix4fStack;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Post-process glow outline backend (1.21.1). Captures glowing items' silhouettes into an offscreen
 * mask target, then runs one fullscreen id-aware dilation composite that paints a ring over the scene.
 * Client-only; reached from {@link CustomGlintClientInit}. The approach is ported from the 26.1 branch
 * (silhouette mask + {@code glow_outline_id} composite) onto 1.21.1 primitives: {@link ShaderInstance}
 * core shaders, a {@link TextureTarget} mask, and a manual {@link Tesselator} fullscreen blit.
 *
 * <p>Coverage: items in the world (third-person held, dropped, item frames, other players) and glowing
 * entities, drained at {@code RenderLevelStageEvent.AFTER_WEATHER} where the live world projection /
 * modelview match what they were drawn with; the first-person held item drained at the RETURN of
 * {@code ItemInHandRenderer.renderHandsWithItems} (see {@link #drainHeldFp()}) under the hand-FOV
 * projection; GUI / inventory / HUD icons drained once per GUI context (see {@link #drainGui()}); plus worn armor,
 * the elytra, and special BEWLR items (trident/shield) traced against their own textures. Under an active
 * shader pack the world drain splits into accumulate-now (see {@link #accumulateWorld()}) and
 * composite-at-{@code renderLevel}-TAIL (see {@link #compositeWorld()}).
 *
 * <p><b>Occlusion</b>: the silhouette pass occludes against the scene by binding the main depth texture to
 * sampler unit 1 (safe, because that pass writes the offscreen MASK, not the main target) and discards
 * silhouette fragments behind world geometry, so a world item behind a wall doesn't ring. The remaining
 * deferred case is composite-stage <i>through-wall</i> occlusion. The composite cannot sample the main
 * target's depth while also writing its colour (reading an attachment of the bound framebuffer is undefined
 * and returns garbage on some drivers / under Sodium, which crackled the ring), so it would need a
 * format-matched depth COPY (the main target is DEPTH+STENCIL, so a plain-DEPTH blit fails). The ring is a
 * fixed per-category thickness.
 */
public final class GlowOutlineRenderer extends RenderStateShard {

    private static final Logger LOGGER = LogUtils.getLogger();

    private GlowOutlineRenderer() { super("", () -> {}, () -> {}); }

    // key = (object << 8) | (category << 5) | id. object numbers each glowing thing of the frame from 1. The low
    // byte is what a silhouette stamps into its vertex-colour alpha, so the composite can keep each object's ring
    // separate and pick a per-category thickness (see glow_composite.fsh THICKNESS[]); its id is 1..31, the object's
    // number taken round. A world drain stamps an id of its own choosing in its place (assignMaskIds).
    public static final int CAT_ENTITY = 0, CAT_ARMOR = 1, CAT_ITEM = 2, CAT_HELD_FP = 3;

    // Per-category ring thickness in texels. MUST mirror glow_composite.fsh THICKNESS[]. Times an object's
    // distance scale it gives that object's composite kernel radius and scissor pad.
    private static final int[] CAT_THICKNESS = { 4, 4, 3, 7 };

    private static int glowIdCounter = 0;

    private static int nextGlowId() { return ++glowIdCounter; }

    private static int glowKey(int category, int object) {
        return object << 8 | category << 5 | ((object - 1) % 31 + 1);
    }

    public static int nextGlowKey(int category) { return glowKey(category, nextGlowId()); }

    private static ShaderInstance silhouetteShader;
    private static ShaderInstance compositeShader;

    // Composite uniforms, resolved ONCE per shader load instead of looked up by string ~7x per composite
    // pass. The drain runs one pass per outline id, so with many glowing entities/icons on screen this is a
    // per-frame hot path. Re-resolved whenever compositeShader is reassigned (registerShaders on reload).
    private static Uniform uSearchRadius, uThicknessScale, uProjA, uProjB,
            uTargetId, uGuiMode, uEdgeBleed, uRingDepth;
    // Silhouette shader: per-block distance scaling of the scene-occlusion bias (0 off-pack).
    private static Uniform uSilBiasScale;

    /** Mod-event-bus listener; registered from {@link CustomGlintClientInit#run}.
     *  NOTE: the {@code "vertex"}/{@code "fragment"} program names INSIDE each core-shader JSON must be
     *  namespaced (e.g. {@code "customglint:glow_silhouette"}). They are parsed with
     *  {@code ResourceLocation.parse}, which defaults a bare name to the {@code minecraft} namespace and
     *  then fails to find {@code minecraft:shaders/core/glow_silhouette.vsh}. */
    public static void registerShaders(RegisterShadersEvent event) {
        try {
            event.registerShader(
                    new ShaderInstance(event.getResourceProvider(), CustomGlint.res("glow_silhouette"),
                            DefaultVertexFormat.NEW_ENTITY),
                    shader -> {
                        silhouetteShader = shader;
                        uSilBiasScale = shader.getUniform("OcclusionBiasScale");
                    });
            event.registerShader(
                    new ShaderInstance(event.getResourceProvider(), CustomGlint.res("glow_composite"),
                            DefaultVertexFormat.POSITION_TEX),
                    shader -> {
                        compositeShader = shader;
                        uSearchRadius   = shader.getUniform("SearchRadius");
                        uThicknessScale = shader.getUniform("ThicknessScale");
                        uProjA          = shader.getUniform("ProjA");
                        uProjB          = shader.getUniform("ProjB");
                        uTargetId       = shader.getUniform("TargetId");
                        uGuiMode        = shader.getUniform("GuiMode");
                        uEdgeBleed      = shader.getUniform("EdgeBleed");
                        uUseRowScan     = shader.getUniform("UseRowScan");
                        uRingDepth      = shader.getUniform("RingDepth");
                    });
        } catch (Exception e) {
            LOGGER.error("[customglint] failed to register glow-outline shaders", e);
        }
        // Its own try, since the composite runs without it, scanning its full kernel everywhere.
        rowScanShader = null;
        try {
            event.registerShader(
                    new ShaderInstance(event.getResourceProvider(), CustomGlint.res("glow_rowscan"),
                            DefaultVertexFormat.POSITION_TEX),
                    shader -> {
                        rowScanShader = shader;
                        uRowSearchRadius = shader.getUniform("SearchRadius");
                        uRowTargetId     = shader.getUniform("TargetId");
                    });
        } catch (Exception e) {
            LOGGER.error("[customglint] failed to register the glow row-scan shader", e);
        }
    }

    private static ShaderInstance rowScanShader;
    private static Uniform uUseRowScan, uRowSearchRadius, uRowTargetId;

    private static TextureTarget maskTarget;
    // Dedicated mask for the deferred under-shader-pack world drain. The world silhouettes are accumulated at
    // AFTER_WEATHER but composited at renderLevel TAIL; in between, the first-person hand drain clears + rewrites
    // the SHARED maskTarget, so the deferred world composite needs its own untouched mask (else it would
    // composite the hand's silhouette at the world's box positions, a doubled, floating ring).
    private static TextureTarget worldDeferredMask;

    private static void ensureTarget(int width, int height) {
        maskTarget = ensureTarget(maskTarget, width, height);
    }

    /** Create or resize a NEAREST RGBA+depth mask target. useDepth=true: the silhouette pass depth-tests
     *  (LEQUAL) against the mask's OWN depth so only the front-most fragment per pixel writes; without it the
     *  model's NO_CULL back faces (always "behind" the front face that's in the scene depth) would overwrite
     *  the front face's occlusion verdict and punch holes. The OCCLUSION test itself samples the MAIN depth
     *  texture (Sampler1, bound at drain), safe because the silhouette writes the MASK, not the main target.
     *  Fully recreate on size change rather than resize(): a window resize otherwise left the depth
     *  attachment in a state where the silhouette's LEQUAL test silently dropped every fragment. */
    private static TextureTarget ensureTarget(TextureTarget t, int width, int height) {
        if (t != null && (t.width != width || t.height != height)) {
            t.destroyBuffers();
            t = null;
        }
        if (t == null) {
            t = new TextureTarget(width, height, true, Minecraft.ON_OSX);
            t.setClearColor(0.0f, 0.0f, 0.0f, 0.0f);
            t.setFilterMode(GL11.GL_NEAREST);
        }
        return t;
    }

    // glow_rowscan's output, read by the composite's early-out. Same size as the mask, so a texel offset means
    // the same pixel in both.
    private static TextureTarget rowTarget;

    private static void ensureRowTarget(int width, int height) {
        if (rowTarget != null && (rowTarget.width != width || rowTarget.height != height)) {
            rowTarget.destroyBuffers();
            rowTarget = null;
        }
        if (rowTarget == null) {
            rowTarget = new TextureTarget(width, height, false, Minecraft.ON_OSX);
            rowTarget.setClearColor(1.0f, 0.0f, 0.0f, 1.0f);
            rowTarget.setFilterMode(GL11.GL_NEAREST);
        }
    }

    public static void release() {
        if (maskTarget != null) { maskTarget.destroyBuffers(); maskTarget = null; }
        if (rowTarget != null) { rowTarget.destroyBuffers(); rowTarget = null; }
        if (worldDeferredMask != null) { worldDeferredMask.destroyBuffers(); worldDeferredMask = null; }
        if (chromaticTarget != null) { chromaticTarget.destroyBuffers(); chromaticTarget = null; }
        texSilhouetteRTs.clear();
        texSilhouetteTriRTs.clear();
        rtTextureCache.clear();
        ALPHA_TABLES.clear();
        lastOpaqueTex = null;
        lastOpaqueTable = null;
    }

    // NEW_ENTITY so VertexConsumer.putBulkData writes naturally; the silhouette shader reads only
    // Position/Color/UV0. Sampler0 = the block atlas (item shape via alpha). No depth test/write and no
    // blend: the alpha channel is a packed classifier, occlusion is done in-shader against the scene
    // depth (Sampler1, bound by the drain just before the flush).

    /** Builds a silhouette RenderType bound to {@code tex}: NO_CULL solid union, LEQUAL depth (front-most
     *  fragment wins), no blend; the shader alpha-discards against {@code tex} so the mask traces the real
     *  shape. The name must be unique per texture (RenderType identity includes it). */
    private static RenderType buildSilhouetteRT(String name, ResourceLocation tex) {
        return buildSilhouetteRT(name, tex, VertexFormat.Mode.QUADS);
    }

    // {@code mode} lets a caller build a TRIANGLES-mode silhouette RT for a silhouette captured from a
    // triangle-list draw (Epic Fight patched-entity meshes). A QUADS RT fed triangle-list vertices
    // reassembles them wrong and the mask shatters.
    private static RenderType buildSilhouetteRT(String name, ResourceLocation tex, VertexFormat.Mode mode) {
        return RenderType.create(
                name,
                DefaultVertexFormat.NEW_ENTITY,
                mode,
                1024,
                false,
                false,
                RenderType.CompositeState.builder()
                        .setShaderState(new RenderStateShard.ShaderStateShard(() -> silhouetteShader))
                        .setTextureState(new RenderStateShard.TextureStateShard(tex, false, false))
                        // NO_CULL keeps the silhouette a solid union of faces (no winding-dependent
                        // holes/seam crackle).
                        .setCullState(NO_CULL)
                        // LEQUAL + depth write against the mask's own depth: front-most fragment wins,
                        // so back faces can't overwrite the front face's occlusion verdict.
                        .setDepthTestState(LEQUAL_DEPTH_TEST)
                        .setTransparencyState(NO_TRANSPARENCY)
                        .setWriteMaskState(COLOR_DEPTH_WRITE)
                        .createCompositeState(false));
    }

    // Item sprites live in the block atlas, so flat/3D baked items trace their shape against it.
    private static RenderType silhouetteRT;

    private static RenderType silhouetteRT() {
        if (silhouetteRT == null) {
            silhouetteRT = buildSilhouetteRT("customglint:glow_silhouette", TextureAtlas.LOCATION_BLOCKS);
        }
        return silhouetteRT;
    }

    // Fallback texture for a special-item RenderType whose own texture couldn't be resolved: fully-opaque
    // white (alpha test always passes) → the whole model hull fills, the pre-texture-aware behaviour. Traced
    // via silhouetteTexRT(WHITE_TEXTURE) like any other texture bucket.
    private static final ResourceLocation WHITE_TEXTURE =
            ResourceLocation.fromNamespaceAndPath("neoforge", "textures/white.png");

    // Per-texture silhouette RTs for armor / entity bodies, whose ring must follow the REAL shape via the
    // texture's alpha (an armor box full-filled would just re-trace the body). Cached by texture; cleared
    // on resource reload (the textures themselves may change).
    private static final Map<ResourceLocation, RenderType> texSilhouetteRTs = new HashMap<>();
    // Every player skin is a texture of its own, so a long session on a busy server would grow these without end.
    // The types hold no buffers, so dropping them all only costs a rebuild.
    private static final int SILHOUETTE_RT_CAP = 256;

    private static RenderType silhouetteTexRT(ResourceLocation tex) {
        if (texSilhouetteRTs.size() >= SILHOUETTE_RT_CAP && !texSilhouetteRTs.containsKey(tex)) texSilhouetteRTs.clear();
        return texSilhouetteRTs.computeIfAbsent(tex,
                t -> buildSilhouetteRT("customglint:glow_silhouette_tex_" + t, t));
    }

    // TRIANGLES-mode counterpart of silhouetteTexRT, for triangle-list silhouette captures (Epic Fight
    // patched-entity meshes). Cached separately; cleared on resource reload.
    private static final Map<ResourceLocation, RenderType> texSilhouetteTriRTs = new HashMap<>();

    private static RenderType silhouetteTexTriangleRT(ResourceLocation tex) {
        if (texSilhouetteTriRTs.size() >= SILHOUETTE_RT_CAP && !texSilhouetteTriRTs.containsKey(tex)) {
            texSilhouetteTriRTs.clear();
        }
        return texSilhouetteTriRTs.computeIfAbsent(tex,
                t -> buildSilhouetteRT("customglint:glow_silhouette_tri_" + t, t, VertexFormat.Mode.TRIANGLES));
    }

    // A BEWLR (trident, shield, IaF/EK custom renderers) draws its model through RenderTypes bound to the
    // item's OWN texture, whose alpha is the real shape. To trace that shape (instead of white-filling the
    // whole model hull → a square/over-cover), the special capture groups vertices by the texture of each
    // RenderType it draws through. RenderType doesn't expose its texture, so it's read reflectively from the
    // composite state (state().textureState.texture): best-effort, cached per RenderType, with WHITE_TEXTURE
    // (full fill) as the fallback for non-composite / textureless RTs so behaviour degrades to the old hull.
    // Weak (RenderType has identity equality): an evicted glint RenderType seen here doesn't stay pinned until reload.
    private static final Map<RenderType, ResourceLocation> rtTextureCache = new WeakHashMap<>();
    private static Method stateMethod;
    private static Field textureStateField;
    private static Field textureField;

    public static ResourceLocation resolveRenderTypeTexture(RenderType rt) {
        ResourceLocation r = rtTextureCache.get(rt);
        if (r != null) return r;
        r = reflectRenderTypeTexture(rt);
        rtTextureCache.put(rt, r);
        return r;
    }

    @SuppressWarnings("unchecked")
    private static ResourceLocation reflectRenderTypeTexture(RenderType rt) {
        try {
            Method sm = stateMethod;
            if (sm == null || !sm.getDeclaringClass().isInstance(rt)) {
                sm = rt.getClass().getDeclaredMethod("state");
                sm.setAccessible(true);
                stateMethod = sm;
            }
            Object state = sm.invoke(rt); // RenderType.CompositeState
            Field tsf = textureStateField;
            if (tsf == null || !tsf.getDeclaringClass().isInstance(state)) {
                tsf = state.getClass().getDeclaredField("textureState");
                tsf.setAccessible(true);
                textureStateField = tsf;
            }
            Object texState = tsf.get(state); // RenderStateShard.EmptyTextureStateShard / TextureStateShard
            Field tf = textureField;
            if (tf == null || !tf.getDeclaringClass().isInstance(texState)) {
                Field found = null;
                for (Class<?> c = texState.getClass(); c != null && found == null; c = c.getSuperclass()) {
                    try { found = c.getDeclaredField("texture"); } catch (NoSuchFieldException ignored) {}
                }
                if (found == null) return WHITE_TEXTURE; // EmptyTextureStateShard has no texture
                found.setAccessible(true);
                tf = found;
                textureField = tf;
            }
            Object opt = tf.get(texState);
            if (opt instanceof Optional<?> o && o.isPresent() && o.get() instanceof ResourceLocation loc)
                return loc;
        } catch (Throwable ignored) {
            // Non-composite RT, sealed access, or renamed field → fall back to the white-fill hull.
        }
        return WHITE_TEXTURE;
    }

    // One id per logical figure (an entity instance), SHARED by its body and all its worn armor. The
    // composite compares only the low-5-bit id (key & 31) for "same object → no internal seam", and reads
    // the per-category thickness from the high bits, so body (CAT_ENTITY) and armor (CAT_ARMOR) of one
    // figure compose as ONE unified ring while staying distinct from other figures. Reset each frame.
    private static final Map<Object, Integer> glowIdByIdentity = new IdentityHashMap<>();

    public static int glowKeyFor(Object identity, int category) {
        return glowKey(category, glowIdByIdentity.computeIfAbsent(identity, k -> nextGlowId()));
    }

    // 4096 bytes is only the starting allocation; ByteBufferBuilder grows itself as a drain fills it.
    private static final ByteBufferBuilder MASK_BUFFER = new ByteBufferBuilder(4096);
    // Built as MultiBufferSource.immediate builds one, not through it: ImmediatelyFast overwrites that factory to hand
    // back its batching source, which reorders these draws and allocates a set per RenderType per batch.
    private static final MultiBufferSource.BufferSource MASK_BUFFERS =
            new MultiBufferSource.BufferSource(MASK_BUFFER, Object2ObjectSortedMaps.emptyMap()) {};

    // The composite is a fullscreen kernel pass: unbounded, it runs the ~15x15 source search over EVERY
    // screen pixel every frame and pegs the GPU even for one small item (~700->400 fps on a single
    // third-person sword). Fix: track the silhouette's camera-relative AABB while accumulating it,
    // project that to a screen box, and scissor the composite to it so the kernel only runs near the
    // item(s). Pad must cover this pass's ring reach (searchRadius) + the opening guard's 1px read + a
    // small margin; SCISSOR_MARGIN supplies that fixed slack on top of searchRadius.
    private static final int SCISSOR_MARGIN = 3;
    private static final float[] camBox = new float[6]; // minX,minY,minZ, maxX,maxY,maxZ (camera-relative)

    // Per-drain projection (ProjMat*ModelViewMat) + viewport, set by beginAccumulation, used by
    // SilhouetteConsumer to project each vertex to screen. Render-thread only.
    private static final Matrix4f ACC_MVP = new Matrix4f();
    private static final Vector4f SCRATCH_V = new Vector4f();
    private static int ACC_W, ACC_H;

    // Exact on-screen bounds (GL bottom-left px) of the silhouette currently being accumulated, tracked
    // per-vertex in SilhouetteConsumer. Replaces projecting the camera-space AABB CORNERS: a close /
    // first-person item's synthetic AABB corners can fall behind the near plane and force the scissor to
    // fullscreen (the radius-7 held-FP kernel over the whole screen, the GPU spike on a held glowing item).
    // The item's DRAWN vertices are all in front of the camera, so projecting them gives a stable tight box.
    private static final float[] screenBox = new float[4]; // minX,minY,maxX,maxY

    // Per-object screen box + its distance-thinning scale, outline id, and camera distance. The composite
    // runs once per id (grouped), far→near, so a nearer object's whole outline layers cleanly OVER a
    // farther one's (elytra over helmet) instead of a per-pixel nearest-source pick that swaps colours
    // where they meet. {@code scale} is the distance thinning; {@code dist} drives the far→near order.
    // {@code snap} = framebuffer texels per ring step. 1.0 = world (per-pixel, smooth dilation); for GUI
    // icons it is the item-pixel size (guiScale * preview zoom) so the composite dilates in item-pixel steps
    // and the ring is BLOCKY, matching the pixel-art icon instead of a screen-pixel-smooth edge.
    // {@code thickness} = the widest category thickness among the box's silhouettes (world only, 0 in the
    // GUI, which derives its reach from snap). Times scale it bounds the ring, so it sets the pass radius.
    // {@code depth} is the GUI icon's NDC z, which the GUI composite depth-tests at (see compositeBegin);
    // GUI_NEAREST_DEPTH for an icon with no anchor, 0 in the world (no depth test there, the quad's old z).
    private record Box(int x, int y, int w, int h, float scale, int id, float dist, int prio, float snap,
                       int thickness, float depth) {}
    // Just inside the near plane: never occluded, and not on the clip boundary itself.
    private static final float GUI_NEAREST_DEPTH = -0.999f;
    private static final List<Box> itemBoxes = new ArrayList<>();

    // Distance-proportional thinning (ported from 26.1.2's glow_outline_id.fsh, computed CPU-side here from
    // each object's camera-relative AABB instead of sampling scene depth; 1.21.1 can't sample the main
    // depth in the composite without the feedback-loop crackle). At/under REF_DIST the ring keeps full
    // thickness; beyond it narrows ∝ 1/distance so the ring tracks the object's apparent size, floored at
    // MIN_SCALE so far rings stay a hairline.
    private static final float REF_DIST = 4.0f;   // blocks
    private static final float MIN_SCALE = 0.40f;

    // GUI ring thickness as a FRACTION of an icon (1/16) pixel. Matches the 26.1 GUI outline's THICKNESS.
    // The composite reach is this * the icon's on-screen pixel size, in framebuffer texels, so the ring
    // reads as a thin ~1px line rather than a full blocky icon-pixel (which is ~2 screen px at common GUI
    // scales). Sub-icon-pixel but still crisp (square Chebyshev reach, no anti-aliasing).
    private static final float GUI_RING_ITEM_PIXELS = 0.6f;

    private static void resetCamBox() {
        camBox[0] = camBox[1] = camBox[2] = Float.POSITIVE_INFINITY;
        camBox[3] = camBox[4] = camBox[5] = Float.NEGATIVE_INFINITY;
        screenBox[0] = screenBox[1] = Float.POSITIVE_INFINITY;
        screenBox[2] = screenBox[3] = Float.NEGATIVE_INFINITY;
    }

    /** Snapshot the live projection + viewport for per-vertex screen tracking; call once per drain before
     *  accumulating, while the matrices the objects were drawn under are the live RenderSystem matrices. */
    private static void beginAccumulation(int width, int height) {
        Matrix4f m = ACC_MVP.set(RenderSystem.getProjectionMatrix()).mul(RenderSystem.getModelViewMatrix());
        MX0 = m.m00(); MX1 = m.m10(); MX2 = m.m20(); MX3 = m.m30();
        MY0 = m.m01(); MY1 = m.m11(); MY2 = m.m21(); MY3 = m.m31();
        MW0 = m.m03(); MW1 = m.m13(); MW2 = m.m23(); MW3 = m.m33();
        ACC_W = width;
        ACC_H = height;
    }

    // ACC_MVP's x, y and w rows, for track's per-vertex projection. It ran Matrix4f.transform(Vector4f), JOML's
    // generic multiply through the Matrix4fc interface, all four rows: 676 of 1565 render-thread CPU samples across
    // nine world glow recordings, and a world drain that read 0.41 ms in two suites and 0.95 in the next with the same
    // work, as round 3 saw. Plain arithmetic on these is the same projection without the generic path or the z row.
    private static float MX0, MX1, MX2, MX3, MY0, MY1, MY2, MY3, MW0, MW1, MW2, MW3;

    /** Camera distance of whatever was just accumulated into camBox (AABB centre), or +inf if empty. */
    private static float computeDist() {
        if (camBox[0] > camBox[3]) return Float.POSITIVE_INFINITY;
        float cx = (camBox[0] + camBox[3]) * 0.5f;
        float cy = (camBox[1] + camBox[4]) * 0.5f;
        float cz = (camBox[2] + camBox[5]) * 0.5f;
        return (float) Math.sqrt(cx * cx + cy * cy + cz * cz);
    }

    private static float computeScale(float dist) {
        return Math.max(MIN_SCALE, Math.min(1.0f, REF_DIST / Math.max(dist, 0.001f)));
    }

    // {@code anchor} = the item's GUI-space slot centre ({@code [x,y,z]}, the pose translation at
    // ItemRenderer.render), used by the GUI drain to clamp the ring to the nominal 16-GUI-px slot. null for
    // world / first-person jobs (they scissor by silhouette bounds, not a slot). {@code scissor} is the GL scissor
    // live when a GUI icon drew (see captureScissor), null when none was or outside the GUI.
    private record ItemJob(List<BakedQuad> quads, PoseStack.Pose pose, int light, int color, int category,
                           float[] anchor, int[] scissor) {}

    // Armor pieces and entity bodies: a posed model re-rendered into a record-only buffer at draw time,
    // capturing camera-relative [x,y,z,u,v] per vertex (QUADS order) so the silhouette traces the real
    // shape against {@code tex}. Each job carries an explicit {@code key} from {@link #glowKeyFor} so a
    // figure's body + all its armor share one id and compose as ONE ring. The vertices' bounds follow them in data
    // (jobCopyWithBounds).
    private record ModelJob(float[] data, int len, ResourceLocation tex, int color, int key, int category,
                            int priority, float[] anchor, int[] scissor, boolean triangles) {}

    private static final List<ItemJob> worldJobs = new ArrayList<>();
    private static final List<ItemJob> heldFpJobs = new ArrayList<>();
    private static final List<ItemJob> guiJobs = new ArrayList<>();
    private static final List<ModelJob> modelWorldJobs = new ArrayList<>();
    private static final List<ModelJob> modelFpJobs = new ArrayList<>();
    private static final List<ModelJob> modelGuiJobs = new ArrayList<>();

    // Snapshot the live GL scissor (lower-left, framebuffer pixels) at queue time so a GUI icon's ring can be
    // clipped to whatever clip was active when the icon drew (wand-preview recess, scroll viewport). The GUI
    // drain runs once per context, after the screen's scissor has been popped, so it can't read the icon's
    // clip live. Returns null when no scissor is active (normal slots).
    private static int[] captureScissor() {
        // Timed, not just counted: a GL read can stall on the driver.
        long started = GlintProfiler.begin();
        try {
            if (!GL11.glIsEnabled(GL11.GL_SCISSOR_TEST)) return null;
            int[] box = new int[4];
            GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, box);
            return box;
        } finally {
            GlintProfiler.end(GlintProfiler.Stat.GL_QUERY, started);
        }
    }

    /** Queue a world-space glowing item (third-person held / dropped / frame / other player). The pose
     *  must be a copy ({@code pose.last().copy()}); it is camera-relative and is replayed at drain. */
    public static void queueWorldItem(List<BakedQuad> quads, PoseStack.Pose pose, int light, int color) {
        if (!pose.pose().isFinite()) return;
        if (CustomGlintRenderer.isInShadowPass()) return;
        GlintProfiler.count(GlintProfiler.Stat.GLOW_JOB);
        // an item a figure in a screen holds: with the figure, in the GUI drain
        if (figureInGui()) guiJobs.add(new ItemJob(quads, pose, light, color, CAT_ENTITY, null, captureScissor()));
        else worldJobs.add(new ItemJob(quads, pose, light, color, CAT_ITEM, null, null));
    }

    // A capture outside the level render and the hand pass: a figure drawn in a screen (the inventory's player, a
    // mob in the guide or the profiler). Its vertices are in GUI space under the pose the screen drew it with, like a
    // GUI icon's, so it goes to the GUI drain, which composites under the live GUI matrices. Its category stays
    // CAT_ENTITY or CAT_ARMOR, which tells the drain to size the ring as a figure's (computeGuiBox). Queued as a world
    // job it would wait for a drain already past and be dropped at the next frame start.
    static boolean figureInGui() {
        return !CustomGlintRenderer.isRenderingWorld() && !isFpHand();
    }

    /** Queue a first-person held item. The pose must be a copy ({@code pose.last().copy()}) taken at the
     *  item's {@code ItemRenderer.render} RETURN during the hand pass; it bakes in the inverse camera
     *  rotation, so at {@link #drainHeldFp()} (where the live ProjMat is the hand-FOV proj and the live
     *  ModelView is the camera rotation) the rotation cancels and the silhouette lands exactly on the
     *  drawn hand item. */
    public static void queueHeldFpItem(List<BakedQuad> quads, PoseStack.Pose pose, int light, int color) {
        if (!pose.pose().isFinite()) return;
        if (CustomGlintRenderer.isInShadowPass()) return;
        snapshotHeldFpMatrices();
        GlintProfiler.count(GlintProfiler.Stat.GLOW_JOB);
        heldFpJobs.add(new ItemJob(quads, pose, light, color, CAT_HELD_FP, null, null));
    }

    /** Queue a glowing item rendered into a GUI / inventory / HUD slot ({@code ItemDisplayContext.GUI}).
     *  {@code pose} is the reproduced GUI transform (GuiGraphics pose * display transform * centering), so
     *  the silhouette vertices are in GUI screen space; it is drained with the rest of its GUI context
     *  ({@link #drainGui()}) while the GUI ortho ProjMat / ModelView are still the live RenderSystem matrices,
     *  projecting the silhouette exactly onto the drawn icon. {@code anchor} is the item's GUI-space slot centre
     *  (the render pose translation) so the drain can clamp the ring to the nominal slot; the live scissor is
     *  captured so the ring clips as the icon did. */
    public static void queueGuiItem(List<BakedQuad> quads, PoseStack.Pose pose, int light, int color,
                                    float[] anchor) {
        if (!pose.pose().isFinite()) return;
        GlintProfiler.count(GlintProfiler.Stat.GLOW_JOB);
        guiJobs.add(new ItemJob(quads, pose, light, color, CAT_ITEM, anchor, captureScissor()));
    }

    /** Queue a posed model silhouette (worn armor piece, or an entity body) traced against {@code tex}.
     *  {@code data} is camera-relative {@code [x,y,z,u,v]} per vertex (QUADS order) captured by
     *  re-rendering the freshly-posed model into a record-only buffer; {@code key} comes from
     *  {@link #glowKeyFor} so a figure's body + all its armor share one id → ONE unified ring. Drained
     *  with the world items at {@code AFTER_WEATHER}, or with its GUI context for a figure in a screen. */
    public static void queueModelOutline(float[] data, int len, ResourceLocation tex, int color, int key,
                                         int category, int priority) {
        if (CustomGlintRenderer.isInShadowPass()) return;
        if (len < 20 || tex == null) return; // need at least one quad (4 verts * 5 floats)
        if (!allFinite(data, len)) return;
        int kept = cullTransparent(data, len, tex, 4);
        if (kept >= 0) { data = cullScratch[0]; len = kept; }
        if (len < 20) return;
        addModelOutline(data, len, tex, color, key, category, priority, false);
    }

    /** {@link #queueModelOutline} for one capture traced against each of {@code texes}, a job a texture in their
     *  order: a model drawn once per texture with the same vertices (Ice and Fire CE's dragon armor parts). The
     *  capture is checked and its primitives' UV boxes are read once for all of them. */
    public static void queueModelOutlines(float[] data, int len, List<ResourceLocation> texes, int color, int key,
                                          int category, int priority) {
        int count = texes.size();
        if (count == 0 || CustomGlintRenderer.isInShadowPass() || len < 20 || !allFinite(data, len)) return;
        cullRoom(count);
        int tabled = 0;
        for (int i = 0; i < count; i++) {
            AlphaTable table = alphaTable(texes.get(i));
            cullSlot[i] = table == null ? -1 : tabled;
            if (table != null) cullTables[tabled++] = table;
        }
        if (tabled > 0) cullTransparent(data, len, tabled, 4);
        for (int i = 0; i < count; i++) {
            int slot = cullSlot[i];
            if (slot < 0) addModelOutline(data, len, texes.get(i), color, key, category, priority, false);
            else if (cullKept[slot] >= 20) {
                addModelOutline(cullScratch[slot], cullKept[slot], texes.get(i), color, key, category, priority, false);
            }
        }
    }

    // A model silhouette into the world queue, or the GUI one for a figure in a screen (figureInGui). Dropped in the hand
    // pass outside the level render (First Person Model's body), which no drain replays under the matrices it was
    // drawn with.
    private static void addModelOutline(float[] data, int len, ResourceLocation tex, int color, int key, int category,
                                        int priority, boolean triangles) {
        boolean world = CustomGlintRenderer.isRenderingWorld();
        if (!world && isFpHand()) return;
        GlintProfiler.count(GlintProfiler.Stat.GLOW_JOB);
        (world ? modelWorldJobs : modelGuiJobs).add(new ModelJob(jobCopyWithBounds(data, len), len, tex, color, key, category,
                priority, null, world ? null : captureScissor(), triangles));
    }

    /** TRIANGLES-mode counterpart of {@link #queueModelOutline}, for a silhouette captured from a
     *  triangle-list draw (Epic Fight patched-entity meshes route through a TRIANGLES-mode RenderType).
     *  {@code data} is camera-relative {@code [x,y,z,u,v]} per vertex in triangle-list order; the vertex
     *  count is trimmed to a multiple of 3 so the deferred TRIANGLES draw never leaves a partial primitive.
     *  Same {@code key} scheme as {@link #queueModelOutline}: the body mesh + every worn/patched layer of
     *  one figure share a key and compose as ONE ring. Drained as {@link #queueModelOutline}'s. */
    public static void queueModelOutlineTriangles(float[] data, int len, ResourceLocation tex, int color, int key,
                                                  int category, int priority) {
        if (CustomGlintRenderer.isInShadowPass() || tex == null || !allFinite(data, len)) return;
        int usable = wholePrimitives(len, true);
        int kept = cullTransparent(data, usable, tex, 3);
        if (kept >= 0) { data = cullScratch[0]; usable = kept; }
        if (usable == 0) return;
        addModelOutline(data, usable, tex, color, key, category, priority, true);
    }

    /** The first {@code len} floats trimmed to WHOLE primitives (3 verts per triangle, 4 per quad, 5 floats per
     *  vert) so a deferred draw never gets a partial primitive. 0 when fewer than one whole primitive was captured. */
    private static int wholePrimitives(int len, boolean triangles) {
        int vertsPerPrim = triangles ? 3 : 4;
        int verts = len / VERTEX_FLOATS;
        verts -= verts % vertsPerPrim;
        return verts < vertsPerPrim ? 0 : verts * VERTEX_FLOATS;
    }

    // Every queued job keeps a copy of its vertices (the caller reuses its buffer at once), and a glowing figure is
    // tens of KB of them a frame. The copies come from arrays reused frame to frame, handed out in order and all taken
    // back in beginFrame. A job reads its vertex count, never its array's length.
    private static final List<float[]> JOB_ARRAYS = new ArrayList<>();
    private static int jobArraysUsed;

    // A model silhouette is a whole posed model traced against one texture, and every primitive whose texture area is
    // transparent is discarded by the silhouette shader after being projected, pushed and rasterized. Ice and Fire CE
    // draws the whole dragon model once per armor part, each part texture opaque only on its own region, so a dragon
    // replayed four full models (24 jobs for six dragons, against 1.20.1's seven). Dropping those primitives when the
    // job is queued leaves each part about its own quarter. Same for any model texture with unused areas.
    //
    // The opaque texels of a resource-backed texture, per tile, as a summed-area table, so a primitive's UV box is
    // four reads. Opaque means what glow_silhouette.fsh keeps: alpha >= 0.05.
    private static final class AlphaTable {
        private static final int MAX_CELLS = 256;  // per axis: big textures go to tiles of several texels
        private static final int MIN_ALPHA = 13;   // ceil(0.05 * 255)
        // a tile is 1 << shift texels a side, so anyOpaque, which runs per primitive, shifts where it would divide
        final int width, height, shift, cols, rows;
        final int[] sums; // (cols + 1) * (rows + 1)
        // the culls that had this table first, the oldest replaced
        final CullMemo[] memos = new CullMemo[4];
        int memoNext;

        AlphaTable(NativeImage image) {
            width = image.getWidth();
            height = image.getHeight();
            int texels = (Math.max(width, height) + MAX_CELLS - 1) / MAX_CELLS;
            shift = texels <= 1 ? 0 : 32 - Integer.numberOfLeadingZeros(texels - 1);
            int tile = 1 << shift;
            cols = (width + tile - 1) >> shift;
            rows = (height + tile - 1) >> shift;
            boolean[] opaque = new boolean[cols * rows];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    if ((image.getPixelRGBA(x, y) >>> 24) >= MIN_ALPHA) opaque[(y >> shift) * cols + (x >> shift)] = true;
                }
            }
            sums = new int[(cols + 1) * (rows + 1)];
            for (int r = 0; r < rows; r++) {
                int run = 0;
                for (int c = 0; c < cols; c++) {
                    if (opaque[r * cols + c]) run++;
                    sums[(r + 1) * (cols + 1) + c + 1] = sums[r * (cols + 1) + c + 1] + run;
                }
            }
        }

        // Any opaque texel in [u0,u1] x [v0,v1], widened a texel each way for a linear-filtered texture. UVs outside
        // 0..1 wrap or clamp, so those always count as opaque.
        // Past the range check every product is above -1, where the int cast is the floor except in (-1, 0), which it
        // takes to 0 for floor's -1: at most a texel wider, never narrower, so a kept primitive stays kept. Called per
        // primitive per job, so no double floor.
        boolean anyOpaque(float u0, float v0, float u1, float v1) {
            if (u0 < -1.0e-4f || v0 < -1.0e-4f || u1 > 1.0001f || v1 > 1.0001f) return true;
            int x0 = clampTexel((int) (u0 * width) - 1, width) >> shift;
            int x1 = clampTexel((int) (u1 * width) + 1, width) >> shift;
            int y0 = clampTexel((int) (v0 * height) - 1, height) >> shift;
            int y1 = clampTexel((int) (v1 * height) + 1, height) >> shift;
            int stride = cols + 1;
            int count = sums[(y1 + 1) * stride + x1 + 1] - sums[y0 * stride + x1 + 1]
                    - sums[(y1 + 1) * stride + x0] + sums[y0 * stride + x0];
            return count > 0;
        }

        private static int clampTexel(int t, int size) { return Math.max(0, Math.min(size - 1, t)); }
    }

    // Per texture; empty for one with no image to read (dynamic, an atlas, a texture composed at run time), whose
    // primitives are all kept. Cleared on resource reload (release), bounded for mods that make textures as they go.
    private static final int ALPHA_TABLE_CAP = 128;
    private static final Map<ResourceLocation, Optional<AlphaTable>> ALPHA_TABLES = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<ResourceLocation, Optional<AlphaTable>> e) {
            return size() > ALPHA_TABLE_CAP;
        }
    };

    @Nullable
    private static AlphaTable alphaTable(ResourceLocation tex) {
        Optional<AlphaTable> known = ALPHA_TABLES.get(tex);
        if (known == null) {
            // The TextureManager loads a texture when its first draw flushes, after the frame's captures asked: a
            // miss kept from then would keep every primitive of that texture for good. Ask again until it is loaded.
            if (Minecraft.getInstance().getTextureManager().getTexture(tex, null) == null) return null;
            known = Optional.ofNullable(readAlphaTable(tex));
            ALPHA_TABLES.put(tex, known);
        }
        return known.orElse(null);
    }

    // Only a texture the TextureManager loaded from this very resource, so the image read is the one bound.
    @Nullable
    private static AlphaTable readAlphaTable(ResourceLocation tex) {
        Minecraft mc = Minecraft.getInstance();
        if (!(mc.getTextureManager().getTexture(tex, null) instanceof SimpleTexture)) return null;
        Optional<Resource> resource = mc.getResourceManager().getResource(tex);
        if (resource.isEmpty()) return null;
        try (InputStream in = resource.get().open(); NativeImage image = NativeImage.read(in)) {
            return new AlphaTable(image);
        } catch (Exception e) {
            return null;
        }
    }

    /** Whether a primitive with this UV box shows anything of {@code tex}: false only when the texture's image
     *  was read and every texel under the box is below the silhouette shader's cutoff. For a model drawn with a
     *  texture that leaves parts of it out (see cullTransparent, OpaqueQuadFilter). */
    public static boolean anyOpaqueTexel(ResourceLocation tex, float u0, float v0, float u1, float v1) {
        // asked per quad of one model walk: the table of the last texture is kept (a miss is asked again)
        AlphaTable table = lastOpaqueTable;
        if (tex != lastOpaqueTex || table == null) {
            lastOpaqueTable = table = alphaTable(tex);
            lastOpaqueTex = tex;
        }
        return table == null || table.anyOpaque(u0, v0, u1, v1);
    }

    @Nullable private static ResourceLocation lastOpaqueTex;
    @Nullable private static AlphaTable lastOpaqueTable;

    // One cull's tables, and per table the primitives it kept and how many floats of them. cullSlot is
    // queueModelOutlines' table index per texture.
    private static AlphaTable[] cullTables = new AlphaTable[1];
    private static float[][] cullScratch = {new float[4096]};
    private static int[] cullKept = new int[1];
    private static int[] cullSlot = new int[1];

    // A capture culled against several tables comes back each frame with the same UVs, only its positions move, so
    // the table lookups, a bit per table for every primitive, are kept with the UV box they answered. A primitive
    // whose box differs is looked up again.
    private static final class CullMemo {
        final AlphaTable[] tables;
        final int prims;
        final float[] boxes;
        final int[] keeps;

        CullMemo(AlphaTable[] tables, int prims) {
            this.tables = tables;
            this.prims = prims;
            boxes = new float[prims * 4];
            Arrays.fill(boxes, Float.NaN);
            keeps = new int[prims];
        }

        boolean covers(int count, int prims) {
            if (this.prims != prims || tables.length != count) return false;
            for (int t = 0; t < count; t++) if (tables[t] != cullTables[t]) return false;
            return true;
        }

        boolean holds(int prim, float u0, float v0, float u1, float v1) {
            int b = prim * 4;
            return boxes[b] == u0 && boxes[b + 1] == v0 && boxes[b + 2] == u1 && boxes[b + 3] == v1;
        }

        void put(int prim, float u0, float v0, float u1, float v1, int keeps) {
            int b = prim * 4;
            boxes[b] = u0;
            boxes[b + 1] = v0;
            boxes[b + 2] = u1;
            boxes[b + 3] = v1;
            this.keeps[prim] = keeps;
        }
    }

    private static CullMemo cullMemo(int tables, int prims) {
        AlphaTable first = cullTables[0];
        for (CullMemo memo : first.memos) if (memo != null && memo.covers(tables, prims)) return memo;
        CullMemo memo = new CullMemo(Arrays.copyOf(cullTables, tables), prims);
        first.memos[first.memoNext] = memo;
        first.memoNext = (first.memoNext + 1) % first.memos.length;
        return memo;
    }

    private static void cullRoom(int tables) {
        int had = cullTables.length;
        if (had >= tables) return;
        cullTables = Arrays.copyOf(cullTables, tables);
        cullScratch = Arrays.copyOf(cullScratch, tables);
        for (int t = had; t < tables; t++) cullScratch[t] = new float[4096];
        cullKept = new int[tables];
        cullSlot = new int[tables];
    }

    // data's whole primitives (vertsPerPrim vertices of [x,y,z,u,v]) that can put a pixel in the mask, copied into
    // cullScratch[0]; returns how many floats that is. Returns -1, copying nothing, when tex has no table.
    private static int cullTransparent(float[] data, int len, ResourceLocation tex, int vertsPerPrim) {
        AlphaTable table = alphaTable(tex);
        if (table == null) return -1;
        cullTables[0] = table;
        cullTransparent(data, len, 1, vertsPerPrim);
        return cullKept[0];
    }

    // The same against cullTables' first `tables`, each primitive's UV box read once: what table t keeps goes to
    // cullScratch[t], cullKept[t] floats of it.
    private static void cullTransparent(float[] data, int len, int tables, int vertsPerPrim) {
        int primFloats = vertsPerPrim * VERTEX_FLOATS;
        for (int t = 0; t < tables; t++) {
            if (cullScratch[t].length < len) cullScratch[t] = new float[Math.max(len, cullScratch[t].length * 2)];
            cullKept[t] = 0;
        }
        CullMemo memo = tables > 1 && tables <= Integer.SIZE ? cullMemo(tables, len / primFloats) : null;
        for (int p = 0, prim = 0; p + primFloats <= len; p += primFloats, prim++) {
            float u0 = Float.POSITIVE_INFINITY, v0 = Float.POSITIVE_INFINITY;
            float u1 = Float.NEGATIVE_INFINITY, v1 = Float.NEGATIVE_INFINITY;
            for (int i = p + 3; i < p + primFloats; i += VERTEX_FLOATS) {
                float u = data[i], v = data[i + 1];
                if (u < u0) u0 = u;
                if (u > u1) u1 = u;
                if (v < v0) v0 = v;
                if (v > v1) v1 = v;
            }
            boolean known = memo != null && memo.holds(prim, u0, v0, u1, v1);
            int keeps = known ? memo.keeps[prim] : 0;
            for (int t = 0; t < tables; t++) {
                boolean keep = known ? (keeps >>> t & 1) != 0 : cullTables[t].anyOpaque(u0, v0, u1, v1);
                if (!keep) continue;
                if (!known) keeps |= 1 << t;
                System.arraycopy(data, p, cullScratch[t], cullKept[t], primFloats);
                cullKept[t] += primFloats;
            }
            if (memo != null && !known) memo.put(prim, u0, v0, u1, v1, keeps);
        }
        for (int t = 0; t < tables; t++) {
            GlintProfiler.add(GlintProfiler.Stat.GLOW_CULLED, (len - cullKept[t]) / primFloats);
            cullTables[t] = null;
        }
    }

    private static float[] jobCopy(float[] data, int len) {
        return jobCopy(data, len, len);
    }

    // room floats long at least, data's first len copied in
    private static float[] jobCopy(float[] data, int len, int room) {
        float[] a = jobArraysUsed < JOB_ARRAYS.size() ? JOB_ARRAYS.get(jobArraysUsed) : null;
        if (a == null || a.length < room) {
            a = new float[Math.max(room, a == null ? 0 : a.length * 2)];
            if (jobArraysUsed < JOB_ARRAYS.size()) JOB_ARRAYS.set(jobArraysUsed, a); else JOB_ARRAYS.add(a);
        }
        jobArraysUsed++;
        System.arraycopy(data, 0, a, 0, len);
        return a;
    }

    // min x, y, z, then max
    private static final int BOUNDS_FLOATS = 6;

    // A model job's copy of its vertices, with their bounds in the BOUNDS_FLOATS after them (see trackBounds).
    private static float[] jobCopyWithBounds(float[] data, int len) {
        float[] a = jobCopy(data, len, len + BOUNDS_FLOATS);
        float minX = Float.POSITIVE_INFINITY, minY = minX, minZ = minX;
        float maxX = Float.NEGATIVE_INFINITY, maxY = maxX, maxZ = maxX;
        for (int i = 0; i + VERTEX_FLOATS <= len; i += VERTEX_FLOATS) {
            float x = a[i], y = a[i + 1], z = a[i + 2];
            if (x < minX) minX = x;
            if (y < minY) minY = y;
            if (z < minZ) minZ = z;
            if (x > maxX) maxX = x;
            if (y > maxY) maxY = y;
            if (z > maxZ) maxZ = z;
        }
        a[len] = minX; a[len + 1] = minY; a[len + 2] = minZ;
        a[len + 3] = maxX; a[len + 4] = maxY; a[len + 5] = maxZ;
        return a;
    }

    // The object's boxes from a model job's bounds (the six floats at `at` in d), for a drain under the matrices
    // beginAccumulation set: true when all eight corners are in front of the camera, where the corners' screen box
    // holds every vertex's (always, in the GUI). The drain then projects eight points a job where it projected every
    // vertex: on 1.20.1 a screen of 90 glowing backpacks spent 131 of 208 drain samples doing that (JFR, 2026-12-10).
    // False for a box that crosses the camera plane, whose corners say nothing about where its visible vertices land;
    // that job is tracked per vertex.
    private static boolean trackBounds(float[] d, int at) {
        for (int c = 0; c < 8; c++) {
            float x = d[at + ((c & 1) == 0 ? 0 : 3)], y = d[at + ((c & 2) == 0 ? 1 : 4)], z = d[at + ((c & 4) == 0 ? 2 : 5)];
            if (MW0 * x + MW1 * y + MW2 * z + MW3 <= 1.0e-4f) return false;
        }
        for (int c = 0; c < 8; c++) {
            SilhouetteConsumer.track(d[at + ((c & 1) == 0 ? 0 : 3)], d[at + ((c & 2) == 0 ? 1 : 4)],
                    d[at + ((c & 4) == 0 ? 2 : 5)]);
        }
        return true;
    }

    // Set for the duration of the first-person hand pass (armed at the HEAD of
    // ItemInHandRenderer.renderHandsWithItems / GameRenderer.renderItemInHand). FP-replacing mods (Punchy,
    // First-Person Model) draw the held item with a THIRD_PERSON display context during that pass; this flag
    // lets the capture route it to the FP held queue (drained under the hand-FOV matrices) instead of the
    // world queue, and the drain point clears it.
    private static boolean fpHandPass = false;

    public static void setFpHandPass(boolean active) { fpHandPass = active; }

    /** True when the item currently being drawn belongs to the first-person hand: either our own hand-pass
     *  flag is armed (vanilla / Punchy / FPM off-pack), or Iris is in its HAND phase (under a shader pack the
     *  hand is drawn there (inside the gbuffer pass, outside renderItemInHand/renderHandsWithItems), so the
     *  flag never arms). Used to treat a THIRD_PERSON-context held item (Punchy / FPM / Iris draw it that way)
     *  as first-person so it routes to the FP queue. */
    public static boolean isFpHand() { return fpHandPass || CustomGlintRenderer.isShaderHandPass(); }

    /** True for a native first-person hand context, or any item captured inside the hand pass. */
    static boolean isFpContext(ItemDisplayContext ctx) {
        return ctx == ItemDisplayContext.FIRST_PERSON_LEFT_HAND
                || ctx == ItemDisplayContext.FIRST_PERSON_RIGHT_HAND
                || isFpHand();
    }

    static int itemCategory(ItemDisplayContext ctx) {
        return isFpContext(ctx) ? CAT_HELD_FP : CAT_ITEM;
    }

    // Modelview a first-person held item is DRAWN under, snapshotted when it is queued (inside the hand pass).
    // Under a shader pack the drain runs at renderItemInHand RETURN, where vanilla has already popped the
    // hand modelview back to the world one; replaying under that detaches the ring and free-floats it near
    // the player. The PROJECTION is deliberately NOT snapshotted: at renderItemInHand RETURN the live
    // RenderSystem projection is still the fixed hand-FOV projection (vanilla set it at the method HEAD and
    // never restores it), which is exactly what the hand was drawn under. Overriding it with Iris's gbuffer
    // (world) projection instead made the ring drift on sprint, when the world FOV diverges from the hand's.
    private static final Matrix4f HELD_FP_MV = new Matrix4f();
    private static boolean heldFpMatricesValid = false;

    /** Capture the live RenderSystem modelview the first-person hand item is drawn under (the hand pass sets
     *  it once and every hand item shares it). */
    private static void snapshotHeldFpMatrices() {
        HELD_FP_MV.set(RenderSystem.getModelViewMatrix());
        heldFpMatricesValid = true;
    }

    /** Queue one textured item silhouette bucket under an explicit outline {@code key}. A multi-texture item
     *  (e.g. a shield base + banner-pattern textures) passes the SAME key for every bucket so they compose as
     *  one ring with no internal seam where the textures overlap. */
    static void addItemModelJob(float[] data, int len, ResourceLocation tex, int color,
                                ItemDisplayContext ctx, int key, float[] anchor) {
        if (CustomGlintRenderer.isInShadowPass()) return;
        if (len < 20 || tex == null) return; // need at least one quad (4 verts * 5 floats)
        int kept = cullTransparent(data, len, tex, 4);
        if (kept >= 0) { data = cullScratch[0]; len = kept; }
        if (len < 20) return;
        GlintProfiler.count(GlintProfiler.Stat.GLOW_JOB);
        boolean gui = ctx == ItemDisplayContext.GUI;
        boolean fp = !gui && isFpContext(ctx);
        // an item a figure in a screen holds: with the figure, in the GUI drain
        boolean figure = !gui && !fp && figureInGui();
        ModelJob job = new ModelJob(jobCopyWithBounds(data, len), len, tex, color, key, figure ? CAT_ENTITY : itemCategory(ctx),
                0, gui ? anchor : null, gui || figure ? captureScissor() : null, false);
        if (gui || figure) modelGuiJobs.add(job);
        else if (fp) { snapshotHeldFpMatrices(); modelFpJobs.add(job); }
        else modelWorldJobs.add(job);
    }

    public static void beginFrame() {
        worldJobs.clear();
        heldFpJobs.clear();
        guiJobs.clear();
        modelWorldJobs.clear();
        modelFpJobs.clear();
        modelGuiJobs.clear();
        glowIdByIdentity.clear();
        glowIdCounter = 0;
        worldDeferredPending = false;
        heldFpMatricesValid = false;
        chromaticWorldJobs.clear();
        chromaticFpJobs.clear();
        chromaticGuiJobs.clear();
        chromaticPending = false;
        // Past a crowd, drop the spares so their grown arrays don't stay for the session.
        int keep = Math.max(64, jobArraysUsed);
        while (JOB_ARRAYS.size() > keep) JOB_ARRAYS.remove(JOB_ARRAYS.size() - 1);
        jobArraysUsed = 0;
    }

    // A broken pose from another mod (a NaN arm swing from extreme haste, a zero-scale render) or any other
    // failure inside one of our passes must cost that frame's rings, never the game. Every public pass runs
    // through here: the first failure per pass is logged with its stack, the frame's queued jobs are dropped,
    // and the GL state our passes change is put back for whatever renders next.
    private static final Set<String> loggedFailures = new HashSet<>();

    private static void guarded(String pass, GlintProfiler.Stat stat, Runnable body) {
        guarded(pass, stat, false, body);
    }

    // guiPhase: a pass inside the GUI/HUD (drainGui, drainChromaticGui), see handBackState.
    private static void guarded(String pass, GlintProfiler.Stat stat, boolean guiPhase, Runnable body) {
        long started = GlintProfiler.begin();
        int gpu = GlintGpuTimer.begin();
        long queried = GlintProfiler.begin();
        boolean blend = GL11.glIsEnabled(GL11.GL_BLEND), depthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        GlintProfiler.end(GlintProfiler.Stat.GL_QUERY, queried);
        BlendMode blendMode = BlendMode.lastApplied;
        try {
            body.run();
        } catch (RuntimeException e) {
            if (loggedFailures.add(pass)) {
                LOGGER.error("[customglint] {} failed; skipping glow and chromatic rings this frame", pass, e);
            }
            beginFrame();
            restoreRenderState();
        } finally {
            handBackState(guiPhase, blend, depthTest, blendMode);
            GlintGpuTimer.end(gpu, gpuStat(stat));
            GlintProfiler.end(stat, started);
        }
    }

    // Every pass hands back the GL state the surrounding phase expects, failed or not (1.20.1's
    // bindMainAndResetState). The GUI/HUD phase always runs blend on, depth test off, so a GUI pass restores that
    // outright rather than what it found, which can be a transient mid-HUD state: on 1.20.1, handing Enhanced
    // Visuals' post-HUD overlay pass blend off made it paint the whole screen black. A world pass restores what it
    // found.
    //
    // BlendMode.lastApplied is not GL state, but later code depends on it: BlendMode.apply() skips re-setting a
    // blend when lastApplied already equals it, and the glow programs parse as OPAQUE and leave it opaque. On
    // 1.20.1, Citadel's post-effect blit (Alex's Caves) set an additive blend and then applied vanilla's
    // blit_screen, which re-set srcalpha/1-srcalpha over it, and the effect target's opaque black covered the screen.
    private static void handBackState(boolean guiPhase, boolean blend, boolean depthTest, BlendMode blendMode) {
        RenderSystem.colorMask(true, true, true, true);
        RenderSystem.depthMask(true);
        if (!guiPhase && depthTest) RenderSystem.enableDepthTest(); else RenderSystem.disableDepthTest();
        if (guiPhase || blend) RenderSystem.enableBlend(); else RenderSystem.disableBlend();
        RenderSystem.defaultBlendFunc();
        BlendMode.lastApplied = blendMode;
    }

    private static GlintProfiler.Stat gpuStat(GlintProfiler.Stat cpu) {
        return switch (cpu) {
            case GLOW_DRAIN_GUI -> GlintProfiler.Stat.GPU_GLOW_DRAIN_GUI;
            case GLOW_DRAIN_FP -> GlintProfiler.Stat.GPU_GLOW_DRAIN_FP;
            case CHROMA_DRAIN -> GlintProfiler.Stat.GPU_CHROMA_DRAIN;
            default -> GlintProfiler.Stat.GPU_GLOW_DRAIN_WORLD;
        };
    }

    private static void restoreRenderState() {
        try {
            MASK_BUFFERS.endBatch();
        } catch (RuntimeException ignored) {
            // A half-built batch can't be flushed; the next frame starts a fresh one.
        }
        RenderSystem.setShaderTexture(1, 0);
        if (compositeMain != null) { // a composite threw before compositeEnd handed unit 2 back
            RenderSystem.setShaderTexture(2, savedUnit2);
            compositeMain = null;
        }
        RenderSystem.disableScissor();
        RenderSystem.colorMask(true, true, true, true);
        RenderSystem.depthMask(true);
        RenderSystem.enableDepthTest();
        RenderSystem.disableBlend();
        RenderSystem.defaultBlendFunc();
        Minecraft.getInstance().getMainRenderTarget().bindWrite(true);
    }

    // Captured vertices are replayed and projected later; a non-finite one would poison the screen box.
    private static boolean allFinite(float[] data, int len) {
        for (int i = 0; i < len; i++) {
            if (!Float.isFinite(data[i])) return false;
        }
        return true;
    }

    /** Drain world-space outlines (items + glowing entities). Called at
     *  {@code RenderLevelStageEvent.AFTER_WEATHER}, where the live projection / modelview are the world
     *  ones the items and entities were drawn with. */
    // Every public pass returns before guarded when it has nothing queued, so /glintprofile times and counts only the
    // passes that drew (the GUI ones run from several GUI events a frame, most of them with nothing to do).
    public static void drainWorld() {
        if (worldJobs.isEmpty() && modelWorldJobs.isEmpty()) return;
        guarded("drainWorld", GlintProfiler.Stat.GLOW_DRAIN_WORLD, GlowOutlineRenderer::drainWorldUnguarded);
    }

    private static void drainWorldUnguarded() {
        drain(worldJobs, modelWorldJobs, true);
    }

    /** Drain first-person held item outlines. Called at the RETURN of
     *  {@code ItemInHandRenderer.renderHandsWithItems} (via {@code ItemInHandRendererMixin}), where the
     *  live ProjMat is the hand-FOV projection and the live ModelView is the camera rotation, exactly the
     *  matrices the hand items were drawn under, so the captured camera-relative pose replays in place. The
     *  hand items have already been flushed ({@code endBatch}) by that point, so the ring composites over
     *  them. */
    public static void drainHeldFp() {
        if (heldFpJobs.isEmpty() && modelFpJobs.isEmpty()) { heldFpMatricesValid = false; return; }
        guarded("drainHeldFp", GlintProfiler.Stat.GLOW_DRAIN_FP, GlowOutlineRenderer::drainHeldFpUnguarded);
    }

    private static void drainHeldFpUnguarded() {
        underHeldFpModelView(() -> drain(heldFpJobs, modelFpJobs, false));
        heldFpMatricesValid = false;
    }

    // Under a shader pack the drain runs at renderItemInHand RETURN, where the live modelview has been popped back to
    // the world one; replaying the captured hand modelview puts the silhouette back on the hand item. The live
    // projection there is still the fixed hand-FOV one the hand drew under, so it is left untouched (overriding it
    // drifted the ring on sprint). Off-pack the drain point already has the correct live matrices, so keep that
    // proven path untouched.
    private static void underHeldFpModelView(Runnable draw) {
        if (!heldFpMatricesValid || !CustomGlintRenderer.isShaderPackActive()) {
            draw.run();
            return;
        }
        Matrix4fStack mv = RenderSystem.getModelViewStack();
        mv.pushMatrix();
        mv.set(HELD_FP_MV);
        RenderSystem.applyModelViewMatrix();
        try {
            draw.run();
        } finally {
            mv.popMatrix();
            RenderSystem.applyModelViewMatrix();
        }
    }

    /** Drain GUI / inventory / HUD item outlines, once per GUI context (container foreground, screen post, HUD
     *  post, tooltip pre; see {@code CustomGlintClientInit}), so a frame's glowing icons share one mask pass. By
     *  then the icons have flushed, and the GUI ortho matrices they drew under are still live (the slot position
     *  lives in the captured pose), so each silhouette projects exactly onto its icon.
     *
     *  <p>Differs from {@link #drain}: (1) the scene-depth occlusion sampler is left UNBOUND, since the main
     *  depth here holds stale world depth and would wrongly occlude every flat icon; (2) ring thickness is
     *  driven by the icon's on-screen size (GUI_RING_ITEM_PIXELS) rather than camera distance; (3) each ring
     *  box is clipped to the scissor captured when its icon drew (wand-preview box, scroll viewport), since the
     *  screen's own is popped by now. */
    public static void drainGui() { drainGui(Minecraft.getInstance().getMainRenderTarget()); }

    public static boolean hasGuiJobs() { return !guiJobs.isEmpty() || !modelGuiJobs.isEmpty(); }

    // Into target, for GUI drawn to a target of its own (the guide's page export); it is left bound.
    public static void drainGui(RenderTarget target) {
        if (guiJobs.isEmpty() && modelGuiJobs.isEmpty()) return;
        guarded("drainGui", GlintProfiler.Stat.GLOW_DRAIN_GUI, true, () -> drainGuiUnguarded(target));
    }

    private static final int[] GUI_PREV_SCISSOR = new int[4];

    private static void drainGuiUnguarded(RenderTarget main) {
        if (silhouetteShader == null || compositeShader == null) {
            guiJobs.clear(); modelGuiJobs.clear(); return;
        }

        Minecraft mc = Minecraft.getInstance();
        ensureTarget(main.width, main.height);
        beginAccumulation(main.width, main.height);

        // Save/restore the live GL scissor for hygiene only: the composite toggles it per box and would otherwise
        // leave it disabled. Per-icon clipping uses each job's own scissor (captured when the icon drew); the live
        // scissor here is no longer the icon's clip, since this drain runs once per GUI context after the screen
        // popped its scissor.
        long queried = GlintProfiler.begin();
        boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        int[] prevBox = GUI_PREV_SCISSOR;
        if (prevScissor) GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, prevBox);
        GlintProfiler.end(GlintProfiler.Stat.GL_QUERY, queried);

        // Cleared per drain, so a later context (dragged item, tooltip) can't pick up a silhouette the slot pass
        // already composited. A few drains a frame, one per GUI context.
        RenderSystem.depthMask(true);
        RenderSystem.colorMask(true, true, true, true);
        maskTarget.clear(Minecraft.ON_OSX);
        maskTarget.bindWrite(true);
        // GUI: leave the scene-depth sampler UNBOUND (unit 1 = 0). The silhouette shader then treats every
        // fragment as visible; binding the main depth (which still holds the world's depth in the GUI phase)
        // would occlude the whole icon and erase the ring.
        RenderSystem.setShaderTexture(1, 0);
        itemBoxes.clear();

        VertexConsumer base = MASK_BUFFERS.getBuffer(silhouetteRT());
        for (ItemJob job : guiJobs) {
            int key = emitItem(base, job);
            Box box = computeGuiBox(main.width, main.height, key & 31, false, job.anchor, job.category != CAT_ITEM);
            if (box != null && job.scissor != null) box = intersectBox(box, job.scissor);
            if (box != null) itemBoxes.add(box);
        }
        // Textured item models: flat compat BEWLRs whose shape is texture-carved (IaF troll weapons) AND
        // special / 3D BEWLR items (trident, shield) captured per-texture by the special path. Each traces
        // its real shape against its own texture, not a square model hull.
        sortForBatching(modelGuiJobs);
        for (ModelJob job : modelGuiJobs) {
            emitModel(job);
            Box box = computeGuiBox(main.width, main.height, job.key & 31, true, job.anchor, job.category != CAT_ITEM);
            if (box != null && job.scissor != null) box = intersectBox(box, job.scissor);
            if (box != null) itemBoxes.add(box);
        }
        MASK_BUFFERS.endBatch();
        RenderSystem.setShaderTexture(1, 0);

        if (!itemBoxes.isEmpty()) {
            // Each icon carries its OWN ring reach in framebuffer texels (box.snap = GUI_RING_ITEM_PIXELS *
            // icon-pixel size, thinned for 3D items). Each pass scans only that reach: SearchRadius =
            // ceil(reach), ThicknessScale = reach / SearchRadius, so a small slot icon doesn't pay for the
            // wand preview's much wider kernel.
            // One scissored pass per item id; the TargetId filter keeps each icon's ring inside its own box.
            // ringOcclusion=false: the GUI is orthographic, the depth-based occlusion test is invalid there
            // and icons never overlap, so it would only (wrongly) erase the ring. guiMode=true: square reach
            // = ThicknessScale * SearchRadius texels, no opening guard.
            compositeBegin(main, false, true, 0.0f, 0.0f, maskTarget, 0);
            int[] radii = passRadii(itemBoxes.size());
            float[] thickness = passThickness(itemBoxes.size());
            for (int i = 0; i < itemBoxes.size(); i++) {
                Box box = itemBoxes.get(i);
                radii[i] = Math.max(1, (int) Math.ceil(box.snap));
                thickness[i] = box.snap / radii[i];
            }
            compositeAll(itemBoxes, radii, thickness);
            compositeEnd();
        } else {
            // No on-screen box → composite skipped → maskTarget still bound from accumulation. Rebind the
            // main target so the rest of the GUI renders to the screen, not into the offscreen mask.
            main.bindWrite(true);
        }

        // Restore the GUI scissor (composite leaves GL scissor disabled).
        if (prevScissor) RenderSystem.enableScissor(prevBox[0], prevBox[1], prevBox[2], prevBox[3]);
        else RenderSystem.disableScissor();

        guiJobs.clear();
        modelGuiJobs.clear();
    }

    /** Shared drain: accumulate each queued silhouette into the mask under the live matrices, then run the
     *  id-aware dilation composite once per cluster of overlapping objects. Quad items trace the block
     *  atlas through {@link #silhouetteRT()}; model items (special / 3D BEWLR items, armor, entities) trace
     *  their own texture through {@link #silhouetteTexRT}. Each job carries its own {@code category}; the
     *  per-job key drives the shader's per-category {@code THICKNESS[]}, and each id's pass scans only as far
     *  as that id's own distance-scaled ring reaches ({@link #ringRadius}). */
    private static void drain(List<ItemJob> jobs, List<ModelJob> models, boolean sceneOcclusion) {
        if (jobs.isEmpty() && models.isEmpty()) return;
        if (silhouetteShader == null || compositeShader == null) {
            jobs.clear(); models.clear(); return;
        }
        RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
        Matrix4f proj = RenderSystem.getProjectionMatrix();
        ensureTarget(main.width, main.height);
        accumulate(jobs, models, main, itemBoxes, maskTarget, sceneOcclusion);
        composite(main, itemBoxes, proj.m22(), proj.m32(), maskTarget, 0);
        jobs.clear();
        models.clear();
    }

    // Under an Iris/Oculus shader pack the AFTER_WEATHER composite was being overwritten by the pack's own
    // scene composite (which runs later), so no world outline ever showed. Split the drain: ACCUMULATE the
    // mask at AFTER_WEATHER (the silhouette draw + screen-box projection need the live world matrices) but
    // hold the COMPOSITE until renderLevel TAIL (LevelRendererMixin), after the pack has finished compositing
    // to the main target, so the ring lands on the final image. The composite is a matrix-independent
    // fullscreen blit; only the ring-occlusion depth linearisation needs the world projection, snapshotted
    // here as projA/projB. Off-pack, AFTER_WEATHER still does the whole drain immediately (drainWorld).
    private static final List<Box> worldDeferredBoxes = new ArrayList<>();
    private static float worldDeferredProjA, worldDeferredProjB;
    private static boolean worldDeferredPending = false;

    /** Accumulate the world silhouettes into the mask now (matrices live) but defer the composite. */
    public static void accumulateWorld() {
        worldDeferredPending = false;
        if (worldJobs.isEmpty() && modelWorldJobs.isEmpty()) return;
        guarded("accumulateWorld", GlintProfiler.Stat.GLOW_DRAIN_WORLD, GlowOutlineRenderer::accumulateWorldUnguarded);
    }

    private static void accumulateWorldUnguarded() {
        if (silhouetteShader == null || compositeShader == null) {
            worldJobs.clear(); modelWorldJobs.clear(); return;
        }
        RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
        Matrix4f proj = RenderSystem.getProjectionMatrix();
        worldDeferredMask = ensureTarget(worldDeferredMask, main.width, main.height);
        accumulate(worldJobs, modelWorldJobs, main, worldDeferredBoxes, worldDeferredMask, true);
        worldDeferredProjA = proj.m22();
        worldDeferredProjB = proj.m32();
        worldDeferredPending = true;
        worldJobs.clear();
        modelWorldJobs.clear();
        // accumulate() left the mask bound for writing; rebind the main target so the rest of the world pass
        // (translucent, hand, the pack's composite) renders to the scene, not into our offscreen mask.
        main.bindWrite(true);
    }

    /** Composite the deferred world outlines onto the (now pack-composited) main target. Called at
     *  {@code LevelRenderer.renderLevel} TAIL. No-op when nothing was deferred this frame. */
    public static void compositeWorld() {
        if (!worldDeferredPending) return;
        guarded("compositeWorld", GlintProfiler.Stat.GLOW_DRAIN_WORLD, GlowOutlineRenderer::compositeWorldUnguarded);
    }

    private static void compositeWorldUnguarded() {
        worldDeferredPending = false;
        if (worldDeferredMask == null) return;
        RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
        // EdgeBleed=1: the pack's final image insets the item ~1px inside our silhouette, so bleed the ring
        // one texel inward over the border to close the hairline gap.
        composite(main, worldDeferredBoxes, worldDeferredProjA, worldDeferredProjB,
                worldDeferredMask, 1);
    }

    // Under an Iris/Oculus pack the in-phase chromatic program is hijacked (the procedural slick goes flat
    // white / never appears, no pack program can recreate the oil-slick). Mirror the glow deferred split:
    // ACCUMULATE the slick into an isolated target at AFTER_WEATHER (the world matrices are live and the scene
    // depth is committed for the overlay's in-shader occlusion), then COMPOSITE-blit it over the pack's final
    // image at renderLevel TAIL. Off-pack nothing is queued (chromatic draws in-phase), so this is inert.
    private static TextureTarget chromaticTarget;
    private static final List<ChromaJob> chromaticWorldJobs = new ArrayList<>();
    private static boolean chromaticPending = false;

    private static final class ChromaJob {
        final float[] data; final int len; final ResourceLocation tex;
        final CustomGlint.Data glint; final int layerIdx; final boolean triangles; final boolean isItem;
        final boolean special; // special 3D item (trident/shield): own texture + the denser special-item scale
        final float[] color; final int colorIdx; // non-null color => TEXTURED (non-chromatic) glint overlay
        final float brightness; // sub-1 dims the slick (slime shell); opaque surfaces stay at 1.0
        ChromaJob(float[] data, int len, ResourceLocation tex, CustomGlint.Data glint, int layerIdx,
                  boolean triangles, boolean isItem, boolean special, float brightness) {
            this(data, len, tex, glint, layerIdx, triangles, isItem, special, null, 0, brightness);
        }
        ChromaJob(float[] data, int len, ResourceLocation tex, CustomGlint.Data glint, int layerIdx,
                  boolean triangles, boolean isItem, boolean special, float[] color, int colorIdx, float brightness) {
            this.data = data; this.len = len; this.tex = tex;
            this.glint = glint; this.layerIdx = layerIdx; this.triangles = triangles; this.isItem = isItem;
            this.special = special; this.color = color; this.colorIdx = colorIdx; this.brightness = brightness;
        }
    }

    // Chromatic drain destination: WORLD (renderLevel TAIL), FP hand (renderItemInHand RETURN), GUI (flush).
    private static final int DEST_WORLD = 0, DEST_FP = 1, DEST_GUI = 2;

    /** Queue a captured chromatic model (camera-relative {@code [x,y,z,u,v]} per vertex, QUADS or TRIANGLES
     *  order) for the post-Iris overlay drain. Called from the armor chromatic chokepoints ONLY when a shader
     *  pack is active; off-pack the layer draws in-phase and never reaches here. Trims to whole primitives so
     *  the deferred draw never leaves a partial quad/triangle. */
    public static void queueChromaticModel(float[] data, int len, ResourceLocation tex,
                                           CustomGlint.Data glint, int layerIdx, boolean triangles) {
        queueChromaticModel(data, len, tex, glint, layerIdx, triangles, 1.0f);
    }

    /** As {@link #queueChromaticModel} with a {@code brightness} the overlay applies to the slick (sub-1 dims
     *  it). The slime shell passes < 1 so its chromatic doesn't read as a solid glowing block over the
     *  translucent jelly; opaque surfaces stay at 1.0. */
    public static void queueChromaticModel(float[] data, int len, ResourceLocation tex,
                                           CustomGlint.Data glint, int layerIdx, boolean triangles, float brightness) {
        queueChroma(data, len, tex, glint, layerIdx, triangles, false, false, DEST_WORLD, brightness);
    }

    /** Queue a captured horse-armor model for the post-Iris TEXTURED (non-chromatic) glint overlay: same world
     *  drain as {@link #queueChromaticModel}, but the overlay samples the scrolled design × {@code color} and
     *  cuts itself against {@code tex} (armor alpha). Called ONLY under a shader pack (off-pack the glint draws
     *  in-phase and never reaches here). Trims to whole primitives so no partial quad/triangle is left. */
    public static void queueGlintModel(float[] data, int len, ResourceLocation tex, CustomGlint.Data glint,
                                       int layerIdx, float[] color, int colorIdx, boolean triangles) {
        if (CustomGlintRenderer.isInShadowPass()) return;
        if (tex == null || glint == null || color == null || !allFinite(data, len)) return;
        int usable = wholePrimitives(len, triangles);
        if (usable == 0) return;
        float[] col = { color[0], color[1], color[2], color[3] };
        GlintProfiler.count(GlintProfiler.Stat.CHROMA_JOB);
        chromaticWorldJobs.add(new ChromaJob(jobCopy(data, usable), usable, tex, glint, layerIdx, triangles, false, false, col, colorIdx, 1.0f));
    }

    /** Special 3D item (trident/shield) tracing its own {@code tex} at the denser special-item noise scale.
     *  {@code dest}: world (dropped/3rd-person), FP hand, or GUI icon, matching the world/hand item. */
    public static void queueChromaticSpecial(float[] data, int len, ResourceLocation tex,
                                             CustomGlint.Data glint, int layerIdx, int dest) {
        queueChroma(data, len, tex, glint, layerIdx, false, false, true, dest, 1.0f);
    }

    /** As {@link #queueChromaticModel} but for a flat/quad ITEM (held third-person, dropped, item frame): the
     *  captured verts are baked item quads and the overlay traces the block atlas (the item overlay RT binds
     *  the atlas itself). QUADS. */
    public static void queueChromaticItem(float[] data, int len, CustomGlint.Data glint, int layerIdx) {
        queueChroma(data, len, TextureAtlas.LOCATION_BLOCKS, glint, layerIdx, false, true, false, DEST_WORLD, 1.0f);
    }

    /** First-person-hand variant of {@link #queueChromaticModel} (worn-armor-style model in the hand). */
    public static void queueChromaticModelFp(float[] data, int len, ResourceLocation tex,
                                             CustomGlint.Data glint, int layerIdx, boolean triangles) {
        queueChroma(data, len, tex, glint, layerIdx, triangles, false, false, DEST_FP, 1.0f);
    }

    /** GUI variant for a flat/quad item icon (inventory, hotbar, wand-menu preview). Item scale (atlas). */
    public static void queueChromaticItemGui(float[] data, int len, CustomGlint.Data glint, int layerIdx) {
        queueChroma(data, len, TextureAtlas.LOCATION_BLOCKS, glint, layerIdx, false, true, false, DEST_GUI, 1.0f);
    }

    private static void queueChroma(float[] data, int len, ResourceLocation tex,
                                    CustomGlint.Data glint, int layerIdx, boolean triangles, boolean isItem,
                                    boolean special, int dest, float brightness) {
        if (CustomGlintRenderer.isInShadowPass()) return;
        if (tex == null || glint == null || !allFinite(data, len)) return;
        int usable = wholePrimitives(len, triangles);
        if (usable == 0) return;
        GlintProfiler.count(GlintProfiler.Stat.CHROMA_JOB);
        ChromaJob job = new ChromaJob(jobCopy(data, usable), usable, tex, glint, layerIdx, triangles, isItem, special, brightness);
        switch (dest) {
            case DEST_FP -> { chromaticFpJobs.add(job); snapshotHeldFpMatrices(); }
            case DEST_GUI -> chromaticGuiJobs.add(job);
            default -> chromaticWorldJobs.add(job);
        }
    }

    /** Render {@code jobs} into the isolated chromatic target. {@code sceneOcclusion} binds the main depth on
     *  unit 2 for the overlay's in-shader wall/self occlusion, read through {@code depthScale} (world surfaces 1,
     *  the first-person hand under a pack Iris's 0.125). TRIED: the hand item with scene occlusion at scale 1, its
     *  squashed depth read as the world's: the slick flickered, so the hand passed false until the scale. Leaves the
     *  main target bound. */
    private static void accumulateChromaJobs(List<ChromaJob> jobs, boolean sceneOcclusion, float depthScale) {
        CustomGlintRenderer.setOverlayDepthScale(depthScale);
        RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
        chromaticTarget = ensureTarget(chromaticTarget, main.width, main.height);
        // glClear honours the live write masks; the world phase leaves depthMask=false, so force them on.
        RenderSystem.depthMask(true);
        RenderSystem.colorMask(true, true, true, true);
        chromaticTarget.clear(Minecraft.ON_OSX);
        chromaticTarget.bindWrite(true);
        // Scene depth -> unit 2 for the overlay's in-shader occlusion. Safe: we write the isolated target, not
        // the main colour, so there is no read/write feedback. The overlay RT setup only touches units 0/1.
        RenderSystem.setShaderTexture(2, sceneOcclusion ? main.getDepthTextureId() : 0);
        // Two passes so the straight-write chromatic slicks (NO_TRANSPARENCY) land BEFORE the additive textured
        // glints: a chromatic job overwrites the target, so a textured job drawn first would be clobbered.
        // Drawing chromatic first, then adding the textured glint over it, keeps both in a mixed glint. Textured
        // jobs (color != null) additively sum, so their own order between each other doesn't matter.
        for (int pass = 0; pass < 2; pass++) {
            boolean texturedPass = pass == 1;
            for (ChromaJob job : jobs) {
                if ((job.color != null) != texturedPass) continue;
                RenderType rt;
                if (job.color != null) rt = CustomGlintRenderer.forGlintEntityOverlay(job.glint, job.layerIdx,
                        job.color, job.colorIdx, job.tex, job.triangles ? VertexFormat.Mode.TRIANGLES : VertexFormat.Mode.QUADS);
                else if (job.isItem) rt = CustomGlintRenderer.forChromaticItemGlintOverlay(job.glint, job.layerIdx);
                else if (job.special) rt = CustomGlintRenderer.forChromaticSpecialGlintOverlay(job.glint, job.layerIdx, job.tex);
                else rt = CustomGlintRenderer.forChromaticArmorGlintOverlay(job.glint, job.layerIdx, job.tex,
                        job.triangles ? VertexFormat.Mode.TRIANGLES : VertexFormat.Mode.QUADS, job.brightness);
                if (rt == null) continue;
                replay(MASK_BUFFERS.getBuffer(rt), job.data, job.len);
                MASK_BUFFERS.endBatch(); // flush per job so each overlay RT's texture + texture-matrix apply to its own verts
            }
        }
        RenderSystem.setShaderTexture(2, 0);
        main.bindWrite(true);
    }

    /** Screen-blit the chromatic target over the main target: result.rgb = src + dst - src*dst (brightens like
     *  a foil, can't exceed 1.0 so a bright slick over lit geometry never clips to white). Shared by the world
     *  composite + the first-person drain. */
    private static void blitChromaticTarget() {
        ShaderInstance shader = CustomGlintRenderer.chromaticCompositeShader();
        if (shader == null || chromaticTarget == null) return;
        RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
        main.bindWrite(true);
        RenderSystem.disableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.enableBlend();
        RenderSystem.blendFuncSeparate(
                GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_COLOR,
                GlStateManager.SourceFactor.ZERO, GlStateManager.DestFactor.ONE);
        RenderSystem.setShader(() -> shader);
        RenderSystem.setShaderTexture(0, chromaticTarget.getColorTextureId());
        drawFullscreenQuad();
        RenderSystem.depthMask(true);
        RenderSystem.enableDepthTest();
        RenderSystem.disableBlend();
        RenderSystem.defaultBlendFunc();
    }

    /** Render the queued world chromatic slicks into the isolated target NOW (world matrices live, scene depth
     *  bound); the composite blit is deferred to renderLevel TAIL. Called at {@code AFTER_WEATHER} under a pack. */
    public static void accumulateChromaticWorld() {
        chromaticPending = false;
        if (chromaticWorldJobs.isEmpty()) return;
        guarded("accumulateChromaticWorld", GlintProfiler.Stat.CHROMA_DRAIN, GlowOutlineRenderer::accumulateChromaticWorldUnguarded);
    }

    private static void accumulateChromaticWorldUnguarded() {
        accumulateChromaJobs(chromaticWorldJobs, true, 1.0f);
        chromaticWorldJobs.clear();
        chromaticPending = true;
    }

    /** Composite the deferred world chromatic slick onto the (pack-composited) main target. renderLevel TAIL. */
    public static void compositeChromaticWorld() {
        if (!chromaticPending) return;
        guarded("compositeChromaticWorld", GlintProfiler.Stat.CHROMA_DRAIN, GlowOutlineRenderer::compositeChromaticWorldUnguarded);
    }

    private static void compositeChromaticWorldUnguarded() {
        chromaticPending = false;
        blitChromaticTarget();
    }

    // First-person hand chromatic items: captured during the hand pass, drained at renderItemInHand RETURN
    // (post-Iris-safe) under the same captured hand modelview (HELD_FP_MV) as the glow FP ring.
    private static final List<ChromaJob> chromaticFpJobs = new ArrayList<>();
    // GUI / inventory / HUD icon chromatic items: captured at ItemRenderer.render RETURN, drained at
    // GuiGraphics.flush() RETURN (GuiGraphicsMixin) while the GUI ortho matrices are still live.
    private static final List<ChromaJob> chromaticGuiJobs = new ArrayList<>();

    /** Drain the GUI chromatic icons: render into the target under the live GUI ortho matrices (no scene
     *  occlusion, the GUI is 2D and icons don't overlap) and blit. Called at {@code GuiGraphics.flush} RETURN,
     *  so the ortho projection / modelview match what the icons drew under. */
    public static void drainChromaticGui() {
        if (chromaticGuiJobs.isEmpty()) return;
        guarded("drainChromaticGui", GlintProfiler.Stat.CHROMA_DRAIN, true, GlowOutlineRenderer::drainChromaticGuiUnguarded);
    }

    private static void drainChromaticGuiUnguarded() {
        accumulateChromaJobs(chromaticGuiJobs, false, 1.0f);
        blitChromaticTarget();
        chromaticGuiJobs.clear();
    }

    /** Queue a first-person hand chromatic ITEM (captured baked quads). Snapshots the hand modelview like the
     *  glow FP path so the drain can re-establish it under a shader pack. */
    public static void queueChromaticItemFp(float[] data, int len, CustomGlint.Data glint, int layerIdx) {
        queueChroma(data, len, TextureAtlas.LOCATION_BLOCKS, glint, layerIdx, false, true, false, DEST_FP, 1.0f);
    }

    /** Drain the first-person hand chromatic items. Called at {@code GameRenderer.renderItemInHand} RETURN
     *  (post-Iris-safe), BEFORE {@link #drainHeldFp} clears the shared FP matrix snapshot. Occluded by the hand
     *  pass's own depth under a pack; re-establish the captured hand modelview under a pack exactly like
     *  drainHeldFp. Reuses the (already world-composited) chromatic target, re-cleared for the hand items. */
    public static void drainChromaticFp() {
        if (chromaticFpJobs.isEmpty()) return;
        guarded("drainChromaticFp", GlintProfiler.Stat.CHROMA_DRAIN, GlowOutlineRenderer::drainChromaticFpUnguarded);
    }

    private static void drainChromaticFpUnguarded() {
        underHeldFpModelView(() -> {
            // Against the hand pass's own depth, so the slick stays behind the arm and fingers in front of it and
            // off the item's far side. Unoccluded, it drew through the hand. The main depth holds the hand a pack
            // drew, squashed (IRIS_HAND_DEPTH_SCALE); the live projection is vanilla's hand one, unscaled.
            boolean pack = CustomGlintRenderer.isShaderPackActive();
            accumulateChromaJobs(chromaticFpJobs, pack, pack ? CustomGlintRenderer.IRIS_HAND_DEPTH_SCALE : 1.0f);
            blitChromaticTarget();
        });
        chromaticFpJobs.clear();
    }

    /** Accumulate the silhouettes of {@code jobs}+{@code models} into the mask and compute each object's
     *  screen box into {@code outBoxes}. Must run while the world matrices are live (the silhouette RT draws
     *  through {@code ProjMat*ModelViewMat} and {@link SilhouetteConsumer} projects each vertex). Leaves the
     *  mask bound for writing. */
    private static void accumulate(List<ItemJob> jobs, List<ModelJob> models, RenderTarget main, List<Box> outBoxes,
                                   TextureTarget mask, boolean sceneOcclusion) {
        beginAccumulation(main.width, main.height);

        // Force the depth/colour write masks on before clearing: glClear honours the live GL write masks,
        // and the world render phase (AFTER_WEATHER, after weather/translucent) leaves depthMask=false.
        // With it false the mask's depth clear is a silent no-op, so a freshly recreated target (e.g. right
        // after a window resize) keeps its undefined ~0 depth, the silhouette's LEQUAL test then drops every
        // fragment, and the outline never appears in third person until another phase (the first-person hand
        // pass, where depthMask is true) clears it for us.
        RenderSystem.depthMask(true);
        RenderSystem.colorMask(true, true, true, true);
        mask.clear(Minecraft.ON_OSX);
        mask.bindWrite(true);
        // Bind the main depth texture to sampler unit 1 so the silhouette shader can occlude fragments
        // that are behind the scene. Safe to read here: we're writing the MASK, not the main target.
        // (shaderTextures[1] persists across both silhouette RTs' draws; the RT setup only touches unit 0.)
        // sceneOcclusion=false leaves it unbound (unit 1 = 0) for the always-foreground first-person held
        // item: under a shader pack the hand item's own imprecise depth would otherwise occlude its own ring,
        // flipping in/out per frame (flicker) and shifting as the scene depth changes while you run.
        RenderSystem.setShaderTexture(1, sceneOcclusion ? main.getDepthTextureId() : 0);
        // Under a shader pack the reconstructed scene distance is imprecise at grazing edges and the error
        // grows with distance, so the per-fragment occlusion flips in/out each frame (the dragon "inner-scale"
        // flicker). Give the occlusion a distance-scaled tolerance under a pack so grazing edges stay visible
        // (no flickering holes) while a real wall (a large depth gap) still occludes. 0 off-pack (unchanged).
        if (uSilBiasScale != null) uSilBiasScale.set(CustomGlintRenderer.isShaderPackActive() ? 0.03f : 0.0f);
        outBoxes.clear();

        // the mask is drawn by our own program, so its builders stay plain under a pack (push writes them in blocks)
        boolean wasLevel = CustomGlintRenderer.beginPlainBuilders();
        try {
            accumulateJobs(jobs, models, main, outBoxes);
        } finally {
            CustomGlintRenderer.endPlainBuilders(wasLevel);
        }
        // Don't leave the (per-frame, resize-volatile) main depth texture bound to unit 1.
        RenderSystem.setShaderTexture(1, 0);
    }

    private static void accumulateJobs(List<ItemJob> jobs, List<ModelJob> models, RenderTarget main, List<Box> outBoxes) {
        assignMaskIds(jobs, models, main);
        VertexConsumer base = MASK_BUFFERS.getBuffer(silhouetteRT());
        for (int i = 0; i < jobs.size(); i++) {
            ItemJob job = jobs.get(i);
            int id = itemMaskId[i];
            emitItem(base, job, job.category << 5 | id, !boxesMeasured);
            if (!boxesMeasured) addWorldBox(outBoxes, main, job.category, id, 0);
            else if (measuredItemBoxes[i] != null) outBoxes.add(withId(measuredItemBoxes[i], id));
        }

        // Model silhouettes (special / 3D BEWLR items, armor pieces, entity bodies): each traces its real
        // shape against its own texture, so switch the bound silhouette RT per texture (the immediate buffer
        // flushes the prior batch on each switch). The per-job key (from glowKeyFor / the item capture) makes
        // a figure's body + armor (or a multi-texture item's buckets) share one id → one unified ring.
        sortForBatching(models);
        for (ModelJob job : models) {
            int id = maskIdOf(job.key);
            emitModel(job, job.category << 5 | id);
            addWorldBox(outBoxes, main, job.category, id, job.priority);
        }
        MASK_BUFFERS.endBatch();
    }

    // Orders model jobs so the ones that draw through the same silhouette RenderType (mode, then texture) sit together.
    // The mask source ends its batch whenever the type changes, and jobs arrive figure by figure (a knight's four
    // armor textures, then the next knight's), so twelve knights in one armor set drew 48 batches, each its own
    // vertex upload and draw call, where four would do; the drain's GPU time followed the job count (12 jobs 0.48
    // ms, 48 jobs about 1.15, 144 about 1.9). Each job keeps its own key, colour and screen box, the mask is
    // depth-tested LEQUAL so the order doesn't pick which silhouette wins, and the composite orders its passes from
    // the boxes. Only neighbours count, so jobs are counted into groups in the order each texture first shows up and
    // placed in one pass, stable within a group. The insertion sort this replaces compared ResourceLocations about
    // n*n/4 times for jobs that arrive interleaved: 7 of 123 render-thread samples in a scene of 144 jobs (JFR).
    private static final Object2IntOpenHashMap<ResourceLocation> BATCH_GROUPS = new Object2IntOpenHashMap<>();
    private static int[] batchGroupOf = new int[64], batchStart = new int[32];
    private static ModelJob[] batchScratch = new ModelJob[64];

    static { BATCH_GROUPS.defaultReturnValue(-1); }

    private static void sortForBatching(List<ModelJob> models) {
        int n = models.size();
        if (n < 3) return;
        if (batchGroupOf.length < n) {
            batchGroupOf = new int[Math.max(n, batchGroupOf.length * 2)];
            batchScratch = new ModelJob[batchGroupOf.length];
        }
        // two slots a texture: its quad jobs, then its triangle jobs
        int slots = 0;
        for (int i = 0; i < n; i++) {
            ModelJob job = models.get(i);
            int group = BATCH_GROUPS.getInt(job.tex());
            if (group < 0) {
                group = slots;
                slots += 2;
                BATCH_GROUPS.put(job.tex(), group);
            }
            batchGroupOf[i] = job.triangles() ? group + 1 : group;
        }
        BATCH_GROUPS.clear();
        if (batchStart.length < slots + 1) batchStart = new int[Math.max(slots + 1, batchStart.length * 2)];
        Arrays.fill(batchStart, 0, slots + 1, 0);
        for (int i = 0; i < n; i++) batchStart[batchGroupOf[i] + 1]++;
        for (int g = 0; g < slots; g++) batchStart[g + 1] += batchStart[g];
        for (int i = 0; i < n; i++) batchScratch[batchStart[batchGroupOf[i]]++] = models.get(i);
        for (int i = 0; i < n; i++) {
            models.set(i, batchScratch[i]);
            batchScratch[i] = null;
        }
    }

    // The ring box of whatever was just tracked, padded for the ring its own category can draw (ringRadius); null
    // when none of it is in front of the camera.
    @Nullable
    private static Box worldBox(RenderTarget main, int category, int id, int prio) {
        float d = computeDist();
        float scale = computeScale(d);
        int[] box = computeScissor(main.width, main.height, ringRadius(CAT_THICKNESS[category], scale));
        return box == null ? null
                : new Box(box[0], box[1], box[2], box[3], scale, id, d, prio, 1.0f, CAT_THICKNESS[category], 0.0f);
    }

    private static void addWorldBox(List<Box> outBoxes, RenderTarget main, int category, int id, int prio) {
        Box box = worldBox(main, category, id, prio);
        if (box != null) outBoxes.add(box);
    }

    // The composite rings a source out to r = THICKNESS * ThicknessScale, so ceil(r) texels covers every tap.
    private static int ringRadius(int thickness, float scale) {
        return Math.max(1, (int) Math.ceil(thickness * scale));
    }

    /** Composite once per OUTLINE ID, FAR→NEAR. Each pass rings only its own id's silhouette and is occluded
     *  where a nearer silhouette covers it; drawing near LAST makes a nearer object's whole outline layer
     *  cleanly over a farther one's (elytra over helmet). Matrix-independent (fullscreen blit), safe to run
     *  at a later phase than {@link #accumulate} (the deferred under-pack path). Rebinds the main target even
     *  when there are no on-screen boxes so the offscreen mask doesn't stay bound for whatever renders next. */
    private static void composite(RenderTarget main, List<Box> boxes, float projA, float projB,
                                  TextureTarget mask, int edgeBleed) {
        if (!boxes.isEmpty()) {
            groupById(boxes);                       // merge same-id boxes that touch; distinct ids stay separate
            // Lower priority first, then far→near, so the nearer object is drawn on top within a priority
            // and a high-priority worn layer (the elytra) always draws LAST over the body/armor it covers,
            // regardless of which is technically nearer at the seam.
            boxes.sort((a, b) -> a.prio != b.prio ? Integer.compare(a.prio, b.prio)
                                                  : Float.compare(b.dist, a.dist));
            compositeBegin(main, true, false, projA, projB, mask, edgeBleed);
            int[] radii = passRadii(boxes.size());
            float[] thickness = passThickness(boxes.size());
            for (int i = 0; i < boxes.size(); i++) {
                Box box = boxes.get(i);
                radii[i] = ringRadius(box.thickness, box.scale);
                thickness[i] = box.scale;
            }
            compositeAll(boxes, radii, thickness);
            compositeEnd();
        } else {
            main.bindWrite(true);
        }
    }

    // A captured or replayed vertex: x, y, z, u, v.
    static final int VERTEX_FLOATS = 5;

    // A flat item's quads as [x,y,z,u,v] under its pose, for the bulk write. Render thread only.
    private static float[] itemScratch = new float[64 * 4 * VERTEX_FLOATS];

    // A baked-quad item's silhouette into the block-atlas mask buffer, under a fresh outline key, which it returns.
    // Starts a new screen box.
    private static int emitItem(VertexConsumer base, ItemJob job) {
        int key = nextGlowKey(job.category);
        emitItem(base, job, key, true);
        return key;
    }

    // The same under a key the caller chose; track off when the caller has the job's box already.
    private static void emitItem(VertexConsumer base, ItemJob job, int key, boolean track) {
        resetCamBox();
        SilhouetteConsumer sc = SILHOUETTE.set(base, job.color, key).tracking(track);
        writeVertices(sc, itemScratch, 0, recordItem(job) / VERTEX_FLOATS);
    }

    // job's quads as [x,y,z,u,v] under its pose, into itemScratch; returns how many floats that is.
    private static int recordItem(ItemJob job) {
        int floats = 0;
        for (BakedQuad quad : job.quads) floats += quadFloats(quad);
        if (itemScratch.length < floats) itemScratch = new float[Math.max(floats, itemScratch.length * 2)];
        int at = 0;
        for (BakedQuad quad : job.quads) {
            recordQuad(job.pose, quad, itemScratch, at);
            at += quadFloats(quad);
        }
        return at;
    }

    /** Replay a captured model's [x,y,z,u,v] vertices (camera-relative) into the silhouette buffer bound to its own
     *  texture. The real UVs drive the shader's alpha-discard against the model texture, so the silhouette follows
     *  the real armor / body shape (not a box). Starts a new screen box. */
    private static void emitModel(ModelJob job) {
        emitModel(job, job.key);
    }

    // The same with key stamped into the mask in place of the job's own.
    private static void emitModel(ModelJob job, int key) {
        resetCamBox();

        VertexConsumer texBuf = MASK_BUFFERS.getBuffer(
                job.triangles ? silhouetteTexTriangleRT(job.tex) : silhouetteTexRT(job.tex));
        // the colour each vertex gives is replaced by the glow colour + key
        boolean tracked = trackBounds(job.data, job.len);
        writeVertices(SILHOUETTE.set(texBuf, job.color, key).tracking(!tracked), job.data, 0,
                job.len / VERTEX_FLOATS);
    }

    // [x,y,z,u,v] vertices into the silhouette, in bulk where the buffer takes it, the rest a vertex at a time.
    private static void writeVertices(SilhouetteConsumer sc, float[] d, int offset, int count) {
        for (int v = sc.push(d, offset, count); v < count; v++) {
            int i = offset + v * VERTEX_FLOATS;
            sc.vertex(d[i], d[i + 1], d[i + 2], d[i + 3], d[i + 4]);
        }
    }

    // [x,y,z,u,v] vertices into a NEW_ENTITY consumer, white, with no overlay or light (no shader here reads them).
    private static void replay(VertexConsumer vc, float[] d, int len) {
        for (int i = 0; i + VERTEX_FLOATS <= len; i += VERTEX_FLOATS) {
            vc.addVertex(d[i], d[i + 1], d[i + 2], 0xFFFFFFFF, d[i + 3], d[i + 4], 0, 0, 0.0f, 1.0f, 0.0f);
        }
    }

    // The composite is split into begin / per-pass / end so the GL state + per-drain-constant uniforms
    // (blend, shader, mask textures, ProjA/ProjB, GuiMode) are issued ONCE per drain rather
    // than re-issued for every id pass. Nothing between passes resets that state, so this is pixel-identical;
    // it just removes ~15 GL/uniform calls per pass, which adds up with many glowing objects on screen.

    /** Set up render state + per-drain-constant uniforms for a run of {@link #compositePass} calls.
     *  {@code projA}/{@code projB} are the perspective depth-linearisation terms ({@code ProjMat.m22/m32}) of
     *  the projection the silhouettes were accumulated under, passed in (not read live) so the deferred
     *  under-Iris composite, which runs at {@code renderLevel} TAIL with a different live projection, still
     *  linearises ring-occlusion depth with the world projection. Ignored when {@code ringOcclusion} is off. */
    private static void compositeBegin(RenderTarget main, boolean ringOcclusion, boolean guiMode,
                                       float projA, float projB, TextureTarget mask, int edgeBleed) {
        // Before main is bound, because creating a target ends by binding framebuffer 0.
        if (rowScanShader != null) ensureRowTarget(main.width, main.height);
        compositeMain = main;
        savedUnit2 = RenderSystem.getShaderTexture(2);
        main.bindWrite(true);
        // The GUI ring depth-tests at its icon's z (Box.depth), so anything the GUI drew in front of the icon keeps
        // it off: the stack count (200 nearer) whether it drew before this drain or not. ImmediatelyFast's HUD
        // batching and Gnetum's passes move when GuiGraphics.flush draws, so draw order alone put the ring over
        // the count. Vanilla clears depth before the HUD and again before the screen.
        if (guiMode) {
            RenderSystem.enableDepthTest();
            RenderSystem.depthFunc(GL11.GL_LEQUAL);
        } else {
            RenderSystem.disableDepthTest();
        }
        RenderSystem.depthMask(false);
        RenderSystem.enableBlend();
        RenderSystem.blendFuncSeparate(
                GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE,       GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        RenderSystem.setShader(() -> compositeShader);
        RenderSystem.setShaderTexture(0, mask.getColorTextureId());
        // Mask depth -> unit 1 for ring occlusion (mask is a separate target from the main colour we write,
        // so no feedback). ProjA/ProjB linearise it the same way the silhouette pass projected depth. Under
        // the GUI's ORTHOGRAPHIC projection that perspective-style linearisation is meaningless and would
        // make the occlusion test reject every ring pixel, so the GUI drain passes ringOcclusion=false:
        // unit 1 reads texture 0 (depth 0 everywhere) -> ringDist==srcDist -> nothing is occluded.
        RenderSystem.setShaderTexture(1, ringOcclusion ? mask.getDepthTextureId() : 0);
        if (uProjA != null) uProjA.set(projA);
        if (uProjB != null) uProjB.set(projB);
        // GUI mode: square (Chebyshev) reach = SearchRadius texels (a sub-icon-pixel thickness), no
        // morphological-opening guard. World mode (0): round per-category ring + opening guard.
        if (uGuiMode != null) uGuiMode.set(guiMode ? 1 : 0);
        compositeEdgeBleed = edgeBleed; // applied per-pass, scaled by the pass's distance factor
    }

    private static int compositeEdgeBleed;

    /** One scissored composite pass ringing a single outline id ({@code targetId}), scanning
     *  {@code searchRadius} texels; {@code rowScan} when rowScanAll scanned its box. */
    private static void compositePass(Box box, float thicknessScale, int targetId, int searchRadius, boolean rowScan) {
        GlintProfiler.count(GlintProfiler.Stat.GLOW_COMPOSITE_PASS);
        if (rowScan) GlintProfiler.count(GlintProfiler.Stat.GLOW_ROW_SCAN);
        if (box != null) RenderSystem.enableScissor(box.x, box.y, box.w, box.h);
        if (uSearchRadius != null) uSearchRadius.set(searchRadius);
        if (uThicknessScale != null) uThicknessScale.set(thicknessScale);
        if (uTargetId != null) uTargetId.set(targetId);
        if (uUseRowScan != null) uUseRowScan.set(rowScan ? 1 : 0);
        if (uRingDepth != null) uRingDepth.set(box != null ? box.depth : 0.0f);
        // Scale the inward edge-bleed by the SAME per-object distance factor as the rest of the ring, so the
        // gap-closing bleed thins out with distance instead of staying a fixed texel and reading as a fatter
        // ring on a small far object. (The hairline gap it closes is invisible at distance anyway.)
        if (uEdgeBleed != null) uEdgeBleed.set(Math.round(compositeEdgeBleed * thicknessScale));

        drawFullscreenQuad();

        if (box != null) RenderSystem.disableScissor();
    }

    /** Unit-square quad in clip space, the geometry every fullscreen blit here draws through (the composite
     *  pass and the chromatic screen blit). The bound shader supplies the transform. */
    // Uploaded once and drawn as BufferUploader.drawWithShader draws: building it through the Tesselator for every
    // pass cost a BufferBuilder and a MeshData each, around 100 KB a frame for a screen of glowing icons (JFR).
    @Nullable private static VertexBuffer fullscreenQuad;

    private static void drawFullscreenQuad() {
        if (fullscreenQuad == null) {
            BufferBuilder bb = Tesselator.getInstance().begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX);
            bb.addVertex(0.0f, 0.0f, 0.0f).setUv(0.0f, 0.0f);
            bb.addVertex(1.0f, 0.0f, 0.0f).setUv(1.0f, 0.0f);
            bb.addVertex(1.0f, 1.0f, 0.0f).setUv(1.0f, 1.0f);
            bb.addVertex(0.0f, 1.0f, 0.0f).setUv(0.0f, 1.0f);
            fullscreenQuad = new VertexBuffer(VertexBuffer.Usage.STATIC);
            fullscreenQuad.bind();
            fullscreenQuad.upload(bb.buildOrThrow());
        } else {
            fullscreenQuad.bind();
        }
        fullscreenQuad.drawWithShader(RenderSystem.getModelViewMatrix(), RenderSystem.getProjectionMatrix(),
                RenderSystem.getShader());
        VertexBuffer.unbind();
        // BufferUploader skips binding the immediate buffer it bound last; this one replaced it
        BufferUploader.invalidate();
    }

    // Estimates, not measured. Below this radius an empty pixel's full kernel is about as cheap as the row scan,
    // and below this area the scan's two framebuffer switches likely cost more than its saved taps.
    private static final int ROW_SCAN_MIN_RADIUS = 3;
    private static final int ROW_SCAN_MIN_AREA = 64 * 64;

    // The composite pass's main target, and the texture unit 2 binding it found, handed back in compositeEnd.
    private static RenderTarget compositeMain;
    private static int savedUnit2;

    // Every composite pass of a drain, boxes in their draw order (far to near), radii[i] and thickness[i] each pass's
    // search radius and ThicknessScale. Between compositeBegin and compositeEnd.
    //
    // Scanned pass by pass, the row target was written by a pass's scan, read by its composite, then written again
    // by the next pass's scan: each scan had to finish before its composite and each composite before the next
    // scan, so the passes ran one at a time, about 20-50 us each whatever their area (24 dropped backpacks 0.54 ms of
    // GPU, 12 elytra 0.50). One shared any-id scan for the whole drain removed that (backpacks 0.19, elytra 0.34) but
    // lost the per-id early-out wherever boxes crowd: a pixel next to another object's silhouette ran the full kernel
    // for nothing (24 mobs and 48 items 1.60 to 1.73 ms, six dragons 1.64 to 2.23).
    //
    // So the passes go in groups whose scan areas (box columns, box rows widened by the radius the column taps reach)
    // don't touch: a group writes every scan, each exact for its own id and radius, then runs its composites, one
    // write-to-read switch a group. Disjoint areas mean no scan overwrites another and each pass reads exactly what
    // its own scan wrote. A pass goes in the group after the latest earlier pass whose area it touches, so passes
    // that overlap keep their far-to-near order; ones that don't touch draw disjoint pixels, in any order.
    private static void compositeAll(List<Box> boxes, int[] radii, float[] thickness) {
        int n = boxes.size();
        boolean[] scan = passScan(n);
        int[] group = passGroup(n);
        boolean ready = rowScanShader != null && rowTarget != null && compositeMain != null;
        int groups = 0;
        for (int i = 0; i < n; i++) {
            Box box = boxes.get(i);
            scan[i] = ready && radii[i] >= ROW_SCAN_MIN_RADIUS && box.w * box.h >= ROW_SCAN_MIN_AREA
                    && scanY0(box, radii[i]) < scanY1(box, radii[i]);
            int g = 0;
            for (int j = 0; j < i; j++) {
                if (group[j] >= g && areasTouch(boxes.get(j), radii[j], box, radii[i])) g = group[j] + 1;
            }
            group[i] = g;
            groups = Math.max(groups, g + 1);
        }
        for (int g = 0; g < groups; g++) {
            boolean scanned = false;
            for (int i = 0; i < n; i++) {
                if (group[i] != g || !scan[i]) continue;
                if (!scanned) {
                    rowTarget.bindWrite(false);
                    RenderSystem.setShader(() -> rowScanShader);
                    scanned = true;
                }
                Box box = boxes.get(i);
                if (uRowSearchRadius != null) uRowSearchRadius.set(radii[i]);
                if (uRowTargetId != null) uRowTargetId.set(box.id);
                int y0 = scanY0(box, radii[i]);
                RenderSystem.enableScissor(box.x, y0, box.w, scanY1(box, radii[i]) - y0);
                drawFullscreenQuad();
            }
            if (scanned) {
                RenderSystem.disableScissor();
                compositeMain.bindWrite(false);
                RenderSystem.setShader(() -> compositeShader);
                RenderSystem.setShaderTexture(2, rowTarget.getColorTextureId());
            }
            for (int i = 0; i < n; i++) {
                if (group[i] != g) continue;
                Box box = boxes.get(i);
                compositePass(box, thickness[i], box.id, radii[i], scan[i]);
            }
        }
    }

    // A pass's scan area: its box's columns, and its rows widened by the rows its column taps reach.
    private static int scanY0(Box box, int radius) { return Math.max(0, box.y - radius); }

    private static int scanY1(Box box, int radius) {
        return Math.min(rowTarget != null ? rowTarget.height : Integer.MAX_VALUE, box.y + box.h + radius);
    }

    private static boolean areasTouch(Box a, int ra, Box b, int rb) {
        return a.x < b.x + b.w && b.x < a.x + a.w
                && a.y - ra < b.y + b.h + rb && b.y - rb < a.y + a.h + ra;
    }

    // Per-pass scratch for compositeAll and its callers, grown as needed. Render thread only.
    private static boolean[] passScan = new boolean[32];
    private static int[] passGroup = new int[32], passRadii = new int[32];
    private static float[] passThickness = new float[32];

    private static boolean[] passScan(int n) {
        if (passScan.length < n) passScan = new boolean[Math.max(n, passScan.length * 2)];
        return passScan;
    }

    private static int[] passGroup(int n) {
        if (passGroup.length < n) passGroup = new int[Math.max(n, passGroup.length * 2)];
        return passGroup;
    }

    private static int[] passRadii(int n) {
        if (passRadii.length < n) passRadii = new int[Math.max(n, passRadii.length * 2)];
        return passRadii;
    }

    private static float[] passThickness(int n) {
        if (passThickness.length < n) passThickness = new float[Math.max(n, passThickness.length * 2)];
        return passThickness;
    }

    private static void compositeEnd() {
        RenderSystem.setShaderTexture(2, savedUnit2);
        if (uUseRowScan != null) uUseRowScan.set(0);
        compositeMain = null;
        RenderSystem.setShaderTexture(1, 0); // don't leak the mask depth binding to later rendering
        RenderSystem.depthMask(true);
        RenderSystem.enableDepthTest();
        RenderSystem.disableBlend();
        RenderSystem.defaultBlendFunc();
    }

    /** Padded screen-space scissor box (GL bottom-left origin, pixels) from the per-vertex {@code screenBox}
     *  tracked during accumulation. Returns null when nothing projected in front of the camera. No near-plane
     *  fullscreen fallback: the drawn vertices are all in front, so the box is always tight; a close /
     *  first-person item no longer blows the radius-7 kernel up to the whole screen. */
    private static int[] computeScissor(int width, int height, int searchRadius) {
        if (screenBox[0] > screenBox[2]) return null; // nothing projected in front of the camera
        int pad = searchRadius + SCISSOR_MARGIN;
        int x0 = Math.max(0,      (int) Math.floor(screenBox[0]) - pad);
        int y0 = Math.max(0,      (int) Math.floor(screenBox[1]) - pad);
        int x1 = Math.min(width,  (int) Math.ceil(screenBox[2])  + pad);
        int y1 = Math.min(height, (int) Math.ceil(screenBox[3])  + pad);
        if (x1 <= x0 || y1 <= y0) return null;
        return new int[]{ x0, y0, x1 - x0, y1 - y0 };
    }

    /** GUI variant of {@link #computeScissor}. {@code anchor} (from {@code ItemRendererMixin#cg_guiAnchor})
     *  carries the icon's GUI-space slot centre {@code [x,y,z]} and its nominal half-size in GUI px
     *  {@code [3]} = ½ the render-pose x-axis scale (8 for a 16-px inventory slot, 40 for the 5x wand
     *  preview). Both the ring thickness and the slot clamp are sized off that REAL on-screen icon, not the
     *  silhouette footprint (which a 3D BEWLR overflows) and not a render-order flag (the preview's
     *  GuiGraphics.renderItem self-flushes before any opt-in could be set). Returns null when nothing
     *  accumulated / off-screen. dist/prio are unused in the GUI. */
    // figure: an entity drawn in a screen (see figureInGui), with no slot to size or clamp its ring by.
    private static Box computeGuiBox(int width, int height, int id, boolean is3d, float[] anchor, boolean figure) {
        if (screenBox[0] > screenBox[2]) return null; // nothing accumulated
        float minX = screenBox[0], minY = screenBox[1], maxX = screenBox[2], maxY = screenBox[3];
        float guiScale = (float) Minecraft.getInstance().getWindow().getGuiScale();

        // Icon centre (framebuffer px) + nominal half-size (framebuffer px), from the projected anchor.
        // Fall back to the silhouette box if the anchor is missing or projects behind the near plane.
        float cx = (minX + maxX) * 0.5f, cy = (minY + maxY) * 0.5f;
        float halfFb = Math.max((maxX - minX), (maxY - minY)) * 0.5f;
        float depth = GUI_NEAREST_DEPTH;
        if (anchor != null) {
            halfFb = anchor[3] * guiScale; // GUI px → framebuffer px (GUI ortho scales by guiScale)
            Vector4f p = SCRATCH_V.set(anchor[0], anchor[1], anchor[2], 1.0f);
            ACC_MVP.transform(p);
            if (p.w > 1.0e-4f) {
                cx = (p.x / p.w * 0.5f + 0.5f) * ACC_W;
                cy = (p.y / p.w * 0.5f + 0.5f) * ACC_H;
                depth = Math.max(GUI_NEAREST_DEPTH, Math.min(1.0f, p.z / p.w));
            }
        }

        // Ring thickness scales with one TEXTURE pixel of the item, not a fixed 1/16: the icon is
        // (2*halfFb) framebuffer texels wide spanning texRes texture pixels, so a texture pixel is
        // (2*halfFb / texRes) texels. This keeps the ring the same relative width on a 16x16 icon AND a
        // 32x32 / 64x64 high-res item (which otherwise rings 2x / 4x too thick). texRes defaults to 16, so
        // a normal item is unchanged (2*halfFb/16 == halfFb/8). Floored at 1 texel so a high-res ring at a
        // small gui scale stays visible rather than rounding away.
        // A figure has no item texture to measure: its ring is the width a slot icon's is at this GUI scale (a 16 px
        // icon spans 16 GUI px, so one of its pixels is guiScale framebuffer texels).
        float texRes = anchor != null && anchor.length > 4 ? anchor[4] : 16.0f;
        float pxPerTexPx = figure ? guiScale : Math.max(2.0f * halfFb / texRes, 1.0f);
        float reach = Math.max(1.0f, Math.round(GUI_RING_ITEM_PIXELS * pxPerTexPx));

        // 3D BEWLR icons and figures get a small OUTWARD pad so the ring wraps them; flat sprites trace their own
        // edge (pad 0, unchanged). The slot clamp below keeps the padded ring inside the icon.
        int pad = is3d || figure ? (int) Math.ceil(reach) : 0;
        int x0 = Math.max(0,      (int) Math.floor(minX) - pad);
        int y0 = Math.max(0,      (int) Math.floor(minY) - pad);
        int x1 = Math.min(width,  (int) Math.ceil(maxX)  + pad);
        int y1 = Math.min(height, (int) Math.ceil(maxY)  + pad);
        if (figure) {
            if (x1 <= x0 || y1 <= y0) return null;
            return new Box(x0, y0, x1 - x0, y1 - y0, 1.0f, id, 0.0f, 0, reach, 0, depth);
        }

        // Clamp the ring to the icon's nominal square (centred on the true anchor). A 3D BEWLR whose model
        // projects past its slot can't ring outside the icon; in the big wand preview the nominal square is
        // the 5x recess, so the ring still wraps the whole item. A no-op for a flat sprite that already
        // fills its slot.
        x0 = Math.max(x0, (int) Math.floor(cx - halfFb));
        y0 = Math.max(y0, (int) Math.floor(cy - halfFb));
        x1 = Math.min(x1, (int) Math.ceil(cx + halfFb));
        y1 = Math.min(y1, (int) Math.ceil(cy + halfFb));
        if (x1 <= x0 || y1 <= y0) return null;
        // snap carries the per-icon ring reach (texels); drainGui sets the pass's ThicknessScale = reach /
        // SearchRadius so each icon rings to its OWN reach (the shader limits the GUI kernel per pass).
        return new Box(x0, y0, x1 - x0, y1 - y0, 1.0f, id, 0.0f, 0, reach, 0, depth);
    }

    /** Intersects a ring box with a saved GL scissor box ({@code [x,y,w,h]}, bottom-left); null if empty.
     *  Used to also honour the GUI's own active scissor (e.g. the wand-editor preview's box, a scroll panel)
     *  so the ring can't draw past it onto the surrounding GUI. */
    private static Box intersectBox(Box b, int[] s) {
        int x0 = Math.max(b.x, s[0]);
        int y0 = Math.max(b.y, s[1]);
        int x1 = Math.min(b.x + b.w, s[0] + s[2]);
        int y1 = Math.min(b.y + b.h, s[1] + s[3]);
        if (x1 <= x0 || y1 <= y0) return null;
        return new Box(x0, y0, x1 - x0, y1 - y0, b.scale, b.id, b.dist, b.prio, b.snap, b.thickness, b.depth);
    }

    // The mask carries 5 bits of id, so a drain with more than 31 glowing objects has to reuse ids, and two objects
    // that share one read as the same object to the composite: no ring where they meet. A world drain with 31
    // objects or fewer numbers them in order, and past that each object takes the lowest id no object touching its
    // ring box already has. Only that case measures the boxes before anything is written. As 1.20.1 does it.

    // This drain's id for each item job, by its place in the list, and for each model job's object, by its number.
    private static int[] itemMaskId = new int[32];
    private static int[] maskIdByObject = new int[64];
    // The drain an object number was last seen in, and its place among this drain's objects (the items come first).
    private static int[] objectSeen = new int[64];
    private static int[] objectIndex = new int[64];
    private static int drainStamp;
    private static Box[] objectBoxes = new Box[32];
    private static int[] idOfIndex = new int[32];
    // Past 31 objects, the item boxes assignMaskIds measured, by the job's place in its list: the write that follows
    // takes them and doesn't track every vertex a second time. Good for the drain that set boxesMeasured.
    private static boolean boxesMeasured;
    private static Box[] measuredItemBoxes = new Box[32];

    // A key with no object number (made by something else) keeps the id it carries.
    private static int maskIdOf(int key) {
        int object = key >>> 8;
        return object > 0 && object < objectSeen.length && objectSeen[object] == drainStamp
                ? maskIdByObject[object] : key & 31;
    }

    private static Box withId(Box b, int id) {
        return new Box(b.x, b.y, b.w, b.h, b.scale, id, b.dist, b.prio, b.snap, b.thickness, b.depth);
    }

    // Under the matrices beginAccumulation set.
    private static void assignMaskIds(List<ItemJob> jobs, List<ModelJob> models, RenderTarget main) {
        int objects = glowIdCounter + 1;
        if (maskIdByObject.length < objects) {
            maskIdByObject = new int[objects * 2];
            objectSeen = new int[objects * 2];
            objectIndex = new int[objects * 2];
        }
        drainStamp++;
        int items = jobs.size();
        if (itemMaskId.length < items) itemMaskId = new int[items * 2];
        int count = items;
        for (int i = 0; i < models.size(); i++) {
            int object = models.get(i).key >>> 8;
            if (object == 0 || object >= objects || objectSeen[object] == drainStamp) continue;
            objectSeen[object] = drainStamp;
            objectIndex[object] = count++;
        }
        boxesMeasured = false;
        if (count <= 31) {
            for (int i = 0; i < items; i++) itemMaskId[i] = i + 1;
            for (int i = 0; i < models.size(); i++) {
                int object = models.get(i).key >>> 8;
                if (object > 0 && object < objects) maskIdByObject[object] = objectIndex[object] + 1;
            }
            return;
        }

        if (objectBoxes.length < count) {
            objectBoxes = new Box[count * 2];
            idOfIndex = new int[count * 2];
        }
        Arrays.fill(objectBoxes, 0, count, null);
        if (measuredItemBoxes.length < items) measuredItemBoxes = new Box[items * 2];
        for (int i = 0; i < items; i++) {
            ItemJob job = jobs.get(i);
            resetCamBox();
            int floats = recordItem(job);
            for (int v = 0; v < floats; v += VERTEX_FLOATS) {
                SilhouetteConsumer.track(itemScratch[v], itemScratch[v + 1], itemScratch[v + 2]);
            }
            objectBoxes[i] = measuredItemBoxes[i] = worldBox(main, job.category, 0, 0);
        }
        for (int i = 0; i < models.size(); i++) {
            ModelJob job = models.get(i);
            int object = job.key >>> 8;
            if (object == 0 || object >= objects) continue;
            resetCamBox();
            if (!trackBounds(job.data, job.len)) {
                for (int v = 0; v + VERTEX_FLOATS <= job.len; v += VERTEX_FLOATS) {
                    SilhouetteConsumer.track(job.data[v], job.data[v + 1], job.data[v + 2]);
                }
            }
            Box box = worldBox(main, job.category, 0, job.priority);
            if (box == null) continue;
            int at = objectIndex[object];
            objectBoxes[at] = objectBoxes[at] == null ? box : unionBox(objectBoxes[at], box);
        }
        boxesMeasured = true;

        for (int i = 0; i < count; i++) {
            Box mine = objectBoxes[i];
            int taken = 0;
            if (mine != null) {
                for (int k = 0; k < i; k++) {
                    Box other = objectBoxes[k];
                    if (other != null && touches(mine, other)) taken |= 1 << idOfIndex[k];
                }
            }
            int free = ~taken & 0xFFFFFFFE; // ids 1..31
            // Only an object touching 31 others finds none free; it gets one in turn.
            idOfIndex[i] = free != 0 ? Integer.numberOfTrailingZeros(free) : i % 31 + 1;
        }
        for (int i = 0; i < items; i++) itemMaskId[i] = idOfIndex[i];
        for (int i = 0; i < models.size(); i++) {
            int object = models.get(i).key >>> 8;
            if (object > 0 && object < objects) maskIdByObject[object] = idOfIndex[objectIndex[object]];
        }
    }

    // Boxes of one outline id, linked through nextInId from the head in ID_HEAD. Ids are 1..31.
    private static final int[] ID_HEAD = new int[32];
    private static int[] nextInId = new int[64];
    private static final List<Box> GROUPED = new ArrayList<>();

    /** Groups boxes by outline id in-place: same-id boxes that touch union into one (union geometry, MAX scale =
     *  nearest thickness, MIN dist = nearest so it draws on top); distinct ids stay separate so the per-id
     *  far→near passes can layer them.
     *
     *  <p>Same-id boxes that do not touch stay separate too, each a pass of its own. The parts of one figure
     *  (body, layers, armor) overlap, so they still merge. Past 31 glowing objects two that are far apart can
     *  share an id (assignMaskIds never gives one to two that touch), and merging those gave one scissor rect
     *  spanning both with the composite kernel run over everything in between: 24 mobs and 48 items drew 31 passes
     *  whose boxes each covered two or three objects, where 1.20.1 draws 72 of one object each. */
    private static void groupById(List<Box> boxes) {
        int count = boxes.size();
        if (count < 2) return;
        if (nextInId.length < count) nextInId = new int[count * 2];
        Arrays.fill(ID_HEAD, -1);
        for (int i = count - 1; i >= 0; i--) {
            int id = boxes.get(i).id & 31;
            nextInId[i] = ID_HEAD[id];
            ID_HEAD[id] = i;
        }
        List<Box> out = GROUPED;
        out.clear();
        for (int id = 0; id < ID_HEAD.length; id++) {
            int first = out.size();
            for (int i = ID_HEAD[id]; i >= 0; i = nextInId[i]) {
                Box box = boxes.get(i);
                // Fold in every group this box touches. A union can reach a group the box alone did not, so
                // go round again until none is left.
                for (int g = first; g < out.size(); ) {
                    if (touches(out.get(g), box)) {
                        box = unionBox(out.get(g), box);
                        out.remove(g);
                        g = first;
                    } else {
                        g++;
                    }
                }
                out.add(box);
            }
        }
        boxes.clear();
        boxes.addAll(out);
        out.clear();
    }

    private static boolean touches(Box a, Box b) {
        return a.x <= b.x + b.w && b.x <= a.x + a.w && a.y <= b.y + b.h && b.y <= a.y + a.h;
    }

    private static Box unionBox(Box a, Box b) {
        int x0 = Math.min(a.x, b.x), y0 = Math.min(a.y, b.y);
        int x1 = Math.max(a.x + a.w, b.x + b.w), y1 = Math.max(a.y + a.h, b.y + b.h);
        return new Box(x0, y0, x1 - x0, y1 - y0, Math.max(a.scale, b.scale), a.id, Math.min(a.dist, b.dist),
                Math.max(a.prio, b.prio), a.snap, Math.max(a.thickness, b.thickness), Math.min(a.depth, b.depth));
    }

    // Wraps the mask buffer and forces every vertex colour to (glow rgb, key) so the silhouette shader
    // receives the glow colour in rgb and the key's low byte (category and id) in alpha. Position / uv / overlay /
    // light / normal pass through unchanged (the shader uses only Position, UV0 and the forced Color).
    //
    // One instance, re-aimed per silhouette: the drains run on the render thread one at a time.
    private static final SilhouetteConsumer SILHOUETTE = new SilhouetteConsumer();

    // Every putBulkData overload ends in vanilla's float[] one, which Sodium boxes the arguments of on anything but
    // a builder it encodes itself, and which allocates two arrays, a Vector3f and buffer views per quad. A glow
    // capture or silhouette keeps only [x,y,z,u,v], so the recorders read the quad themselves. Render thread only.
    private static final Vector3f QUAD_POS = new Vector3f();
    private static float[] QUAD_SCRATCH = new float[4 * VERTEX_FLOATS];

    static int quadFloats(BakedQuad quad) {
        return quad.getVertices().length / IQuadTransformer.STRIDE * VERTEX_FLOATS;
    }

    // dst needs quadFloats(quad) of room from at.
    static void recordQuad(PoseStack.Pose pose, BakedQuad quad, float[] dst, int at) {
        int[] v = quad.getVertices();
        int stride = IQuadTransformer.STRIDE, posAt = IQuadTransformer.POSITION, uvAt = IQuadTransformer.UV0;
        Matrix4f m = pose.pose();
        for (int base = 0; base + stride <= v.length; base += stride) {
            m.transformPosition(Float.intBitsToFloat(v[base + posAt]), Float.intBitsToFloat(v[base + posAt + 1]),
                    Float.intBitsToFloat(v[base + posAt + 2]), QUAD_POS);
            dst[at++] = QUAD_POS.x;
            dst[at++] = QUAD_POS.y;
            dst[at++] = QUAD_POS.z;
            dst[at++] = Float.intBitsToFloat(v[base + uvAt]);
            dst[at++] = Float.intBitsToFloat(v[base + uvAt + 1]);
        }
    }

    private static final class SilhouetteConsumer implements VertexConsumer {
        private VertexConsumer delegate;
        private int r, g, b, key, argb;
        // false for a job whose boxes come from its bounds (trackBounds)
        private boolean tracking = true;

        /** {@code color} is the packed 0xRRGGBB glow colour; alpha carries the outline {@code key} instead. */
        SilhouetteConsumer set(VertexConsumer delegate, int color, int key) {
            this.delegate = delegate;
            this.r = (color >> 16) & 0xFF;
            this.g = (color >> 8) & 0xFF;
            this.b = color & 0xFF;
            this.key = key;
            this.argb = (key & 255) << 24 | r << 16 | g << 8 | b;
            this.tracking = true;
            return this;
        }

        SilhouetteConsumer tracking(boolean on) {
            tracking = on;
            return this;
        }

        @Override public VertexConsumer addVertex(float x, float y, float z) {
            if (tracking) track(x, y, z);
            delegate.addVertex(x, y, z);
            return this;
        }

        // The whole vertex in one call, which a NEW_ENTITY BufferBuilder writes straight to memory. Element by
        // element it was six calls a vertex, each with the builder's missing-element bookkeeping: without Sodium
        // (push writes nothing) 915 of the mod's 3995 render-thread samples over a no-perf-mods suite (JFR).
        @Override public void addVertex(float x, float y, float z, int color, float u, float v, int overlay, int light,
                                        float nx, float ny, float nz) {
            if (tracking) track(x, y, z);
            delegate.addVertex(x, y, z, argb, u, v, overlay, light, nx, ny, nz);
        }

        // One replayed [x,y,z,u,v] vertex, with the overlay, light and normal the element calls wrote.
        void vertex(float x, float y, float z, float u, float v) {
            if (tracking) track(x, y, z);
            delegate.addVertex(x, y, z, argb, u, v, 0, 0, 0.0f, 1.0f, 0.0f);
        }

        // Grows the object's camera-space and screen-space boxes by one vertex (the drain's scissor and ring size).
        private static void track(float x, float y, float z) {
            // Camera-relative AABB (drives distance thinning via computeDist).
            if (x < camBox[0]) camBox[0] = x;
            if (y < camBox[1]) camBox[1] = y;
            if (z < camBox[2]) camBox[2] = z;
            if (x > camBox[3]) camBox[3] = x;
            if (y > camBox[4]) camBox[4] = y;
            if (z > camBox[5]) camBox[5] = z;
            // Exact screen bounds (drives the composite scissor). Projecting the ACTUAL drawn vertex is stable
            // across the near plane, unlike projecting the synthetic AABB corners.
            float w = MW0 * x + MW1 * y + MW2 * z + MW3;
            if (w > 1.0e-4f) {
                float inv = 1.0f / w;
                float sx = ((MX0 * x + MX1 * y + MX2 * z + MX3) * inv * 0.5f + 0.5f) * ACC_W;
                float sy = ((MY0 * x + MY1 * y + MY2 * z + MY3) * inv * 0.5f + 0.5f) * ACC_H;
                if (sx < screenBox[0]) screenBox[0] = sx;
                if (sy < screenBox[1]) screenBox[1] = sy;
                if (sx > screenBox[2]) screenBox[2] = sx;
                if (sy > screenBox[3]) screenBox[3] = sy;
            }
        }

        // NEW_ENTITY, the silhouette RenderTypes' format: position, color, uv, overlay, light, normal (padded)
        private static final int ENTITY_STRIDE = 36, PUSH_VERTICES = 1024;
        // NO_OVERLAY as the overlay element's two shorts, and an up normal as the normal element's bytes
        private static final int OVERLAY_BITS = OverlayTexture.NO_OVERLAY, NORMAL_BITS = 127 << 8;

        /** Writes {@code count} [x,y,z,u,v] vertices of {@code d} from {@code offset} in blocks: through Sodium's
         *  bulk writer, or without Sodium as a copy into a plain NEW_ENTITY builder (the mask builder). Each still
         *  grows the boxes unless the job's bounds did, and takes the forced color and key. Returns how many went in;
         *  the caller writes the rest a vertex at a time. The silhouette shader reads position, uv and color only, so
         *  overlay, light and normal are the constants the per-vertex path writes too. */
        int push(float[] d, int offset, int count) {
            // the ints below are laid out as vanilla's byte writes land on a little-endian machine
            if (ByteOrder.nativeOrder() != ByteOrder.LITTLE_ENDIAN) return 0;
            Object writer = SodiumBridge.writer(delegate, DefaultVertexFormat.NEW_ENTITY);
            if (writer == null && !GlintQuads.plainBuilder(delegate, DefaultVertexFormat.NEW_ENTITY)) return 0;
            int color = (key & 255) << 24 | (b & 255) << 16 | (g & 255) << 8 | (r & 255);
            boolean measure = tracking;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                long ptr = stack.nmalloc(PUSH_VERTICES * ENTITY_STRIDE);
                for (int first = 0; first < count; first += PUSH_VERTICES) {
                    int n = Math.min(PUSH_VERTICES, count - first);
                    for (int i = 0; i < n; i++) {
                        int k = offset + (first + i) * VERTEX_FLOATS;
                        long p = ptr + (long) i * ENTITY_STRIDE;
                        if (measure) track(d[k], d[k + 1], d[k + 2]);
                        MemoryUtil.memPutFloat(p, d[k]);
                        MemoryUtil.memPutFloat(p + 4, d[k + 1]);
                        MemoryUtil.memPutFloat(p + 8, d[k + 2]);
                        MemoryUtil.memPutInt(p + 12, color);
                        MemoryUtil.memPutFloat(p + 16, d[k + 3]);
                        MemoryUtil.memPutFloat(p + 20, d[k + 4]);
                        MemoryUtil.memPutInt(p + 24, OVERLAY_BITS);
                        MemoryUtil.memPutInt(p + 28, 0);
                        MemoryUtil.memPutInt(p + 32, NORMAL_BITS);
                    }
                    if (writer == null) GlintQuads.copyIn((BufferBuilder) delegate, ptr, n, ENTITY_STRIDE);
                    else if (!SodiumBridge.push(writer, stack, ptr, n, DefaultVertexFormat.NEW_ENTITY)) return first;
                }
            }
            return count;
        }

        // A quad drawn straight into the silhouette (a mod's model drawn through it) would otherwise take the
        // interface default, which Sodium boxes and vanilla allocates in, per quad. Position and uv are all the
        // silhouette shader reads.
        private void putQuad(PoseStack.Pose pose, BakedQuad quad) {
            int n = quadFloats(quad);
            if (QUAD_SCRATCH.length < n) QUAD_SCRATCH = new float[n];
            recordQuad(pose, quad, QUAD_SCRATCH, 0);
            writeVertices(this, QUAD_SCRATCH, 0, n / VERTEX_FLOATS);
        }

        @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float red, float green, float blue, float alpha, int light, int overlay) { putQuad(pose, quad); }
        @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float red, float green, float blue, float alpha, int light, int overlay, boolean readExistingColor) { putQuad(pose, quad); }
        @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float[] brightness, float red, float green, float blue, float alpha, int[] lights, int overlay, boolean readAlpha) { putQuad(pose, quad); }
        // Arguments deliberately discarded: the mask carries the glow colour + outline key, never the
        // model's own vertex colour.
        @Override public VertexConsumer setColor(int red, int green, int blue, int alpha) { delegate.setColor(r, g, b, key); return this; }
        @Override public VertexConsumer setUv(float u, float v) { delegate.setUv(u, v); return this; }
        @Override public VertexConsumer setUv1(int u, int v) { delegate.setUv1(u, v); return this; }
        @Override public VertexConsumer setUv2(int u, int v) { delegate.setUv2(u, v); return this; }
        @Override public VertexConsumer setNormal(float nx, float ny, float nz) { delegate.setNormal(nx, ny, nz); return this; }
    }

    // Wraps the MultiBufferSource handed to a BEWLR's renderByItem (trident, shield, IaF/EK custom renderers)
    // so a glowing item's animated geometry is recorded as it draws. Each vertex's already-transformed
    // (camera-relative) [x,y,z,u,v] is recorded into a bucket keyed by the texture of the RenderType it drew
    // through (resolved reflectively), so the silhouette can alpha-discard against that texture and trace the
    // REAL item shape instead of white-filling the whole model hull (which read as a square / outlined
    // no-texture model parts). Textureless RTs fall back to WHITE_TEXTURE = full fill. Drawing the same shape
    // through several glint-layer buffers records it more than once, which is harmless: the mask write is
    // keyed, not additive. Buckets are queued (via queueGroups → addItemModelJob) and replayed at drain: no
    // re-pose, the animation already lives in the positions.

    public static final class CapturingBufferSource implements MultiBufferSource {
        private MultiBufferSource delegate; // null = record-only (the item already drew elsewhere)
        // Per-texture vertex buckets ([x,y,z,u,v] each), so each is traced against its own texture's alpha. A
        // bucket carries its own count, so recording a vertex is no map lookup and no boxed Integer.
        private final Map<ResourceLocation, Bucket> data = new LinkedHashMap<>();

        private static final class Bucket {
            // 1024 floats = ~204 vertices to start; record() doubles the bucket when a model overruns it.
            float[] verts = new float[1024];
            int count;
            // handed out for every record-only getBuffer of this texture
            final RecordingConsumer recorder = new RecordingConsumer(this);
        }

        public CapturingBufferSource(MultiBufferSource delegate) { this.delegate = delegate; }

        // For reuse across captures: drop the recorded vertices (every queue path copies them) and take a new
        // delegate. Buckets keep their grown arrays.
        public CapturingBufferSource reset(@Nullable MultiBufferSource delegate) {
            this.delegate = delegate;
            // A capture that met many textures doesn't keep all their arrays for every later one.
            if (data.size() > 16) data.clear();
            for (Bucket b : data.values()) b.count = 0;
            return this;
        }

        /** Queue every captured bucket as a textured item silhouette (alpha-discard against its texture),
         *  routed to the world / FP / GUI drain by {@code ctx}. {@code anchor} is the GUI-space slot centre
         *  (used only for the GUI drain's slot clamp; null/ignored otherwise). */
        public void queueGroups(int color, ItemDisplayContext ctx, float[] anchor) {
            int key = nextGlowKey(itemCategory(ctx)); // one id for the whole item → no seam between textures
            for (Map.Entry<ResourceLocation, Bucket> e : data.entrySet()) {
                if (e.getValue().count > 0) addItemModelJob(e.getValue().verts, e.getValue().count, e.getKey(), color, ctx, key, anchor);
            }
        }

        /** Queue every captured bucket as a CHROMATIC overlay job (special / 3D BEWLR item, shader-pack path):
         *  each texture bucket traces its own texture's alpha as the cutout, per chromatic layer. World items
         *  drain at renderLevel TAIL, a first-person-hand item at the hand pass, a GUI icon at the GUI flush. */
        public void queueChromaticGroups(CustomGlint.Data glint, ItemDisplayContext ctx) {
            boolean gui = ctx == ItemDisplayContext.GUI;
            boolean fp = isFpContext(ctx);
            CustomGlint.Layer[] layers = glint.layers();
            for (int li = 0; li < layers.length; li++) {
                if (!CustomGlint.isChromatic(layers[li])) continue;
                for (Map.Entry<ResourceLocation, Bucket> e : data.entrySet()) {
                    if (e.getValue().count == 0) continue;
                    // Special 3D items trace their OWN texture at the denser special-item scale, in whichever
                    // context (world / hand / GUI) so the icon matches the world/hand item.
                    int dest = gui ? DEST_GUI : (fp ? DEST_FP : DEST_WORLD);
                    queueChromaticSpecial(e.getValue().verts, e.getValue().count, e.getKey(), glint, li, dest);
                }
            }
        }

        /** Queue every captured bucket as a world entity-surface silhouette under {@code identity}'s shared
         *  CAT_ENTITY id, so a block-rendered surface (a mooshroom's mushrooms) merges into the entity's body
         *  ring. Drained with the world outlines at AFTER_WEATHER. */
        public void queueEntitySurface(int color, Object identity) {
            int key = glowKeyFor(identity, CAT_ENTITY);
            for (Map.Entry<ResourceLocation, Bucket> e : data.entrySet()) {
                if (e.getValue().count > 0) queueModelOutline(e.getValue().verts, e.getValue().count, e.getKey(), color, key, CAT_ENTITY, 0);
            }
        }

        @Override public VertexConsumer getBuffer(RenderType renderType) {
            ResourceLocation tex = resolveRenderTypeTexture(renderType);
            Bucket bucket = data.get(tex);
            if (bucket == null) { bucket = new Bucket(); data.put(tex, bucket); }
            // Record-only (every capture here) shares the bucket's recorder. With a delegate, two types on one
            // texture can be written at once, each to its own buffer, so each request gets a recorder of its own.
            if (delegate == null) return bucket.recorder;
            RecordingConsumer teed = new RecordingConsumer(bucket);
            teed.d = delegate.getBuffer(renderType);
            return teed;
        }

        private static void record(Bucket b, float x, float y, float z, float u, float v) {
            float[] buf = b.verts;
            int c = b.count;
            if (c + 5 > buf.length) { buf = Arrays.copyOf(buf, buf.length * 2); b.verts = buf; }
            buf[c++] = x; buf[c++] = y; buf[c++] = z; buf[c++] = u; buf[c++] = v;
            b.count = c;
        }

        private static final class RecordingConsumer implements VertexConsumer {
            private final Bucket bucket;
            private VertexConsumer d; // null = no real draw, record only
            private float px, py, pz; // stash position until setUv flushes the 5-tuple
            RecordingConsumer(Bucket bucket) { this.bucket = bucket; }
            // A bulk push from Sodium (common/sodium/mixin): position and uv floats at their offsets in each vertex.
            void recordPushed(long ptr, int count, int stride, int posOffset, int uvOffset) {
                for (int i = 0; i < count; i++) {
                    long v = ptr + (long) i * stride;
                    record(bucket, MemoryUtil.memGetFloat(v + posOffset), MemoryUtil.memGetFloat(v + posOffset + 4),
                            MemoryUtil.memGetFloat(v + posOffset + 8), MemoryUtil.memGetFloat(v + uvOffset),
                            MemoryUtil.memGetFloat(v + uvOffset + 4));
                }
            }
            // Every putBulkData overload, so none falls through to the boxed, allocating default (see recordQuad).
            private void put(PoseStack.Pose pose, BakedQuad quad) {
                int n = quadFloats(quad);
                if (bucket.count + n > bucket.verts.length) {
                    bucket.verts = Arrays.copyOf(bucket.verts, Math.max(bucket.verts.length * 2, bucket.count + n));
                }
                recordQuad(pose, quad, bucket.verts, bucket.count);
                bucket.count += n;
            }
            @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float r, float g, float b, float a, int light, int overlay) {
                put(pose, quad);
                if (d != null) d.putBulkData(pose, quad, r, g, b, a, light, overlay);
            }
            @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float r, float g, float b, float a, int light, int overlay, boolean readExistingColor) {
                put(pose, quad);
                if (d != null) d.putBulkData(pose, quad, r, g, b, a, light, overlay, readExistingColor);
            }
            @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float[] brightness, float r, float g, float b, float a, int[] lights, int overlay, boolean readAlpha) {
                put(pose, quad);
                if (d != null) d.putBulkData(pose, quad, brightness, r, g, b, a, lights, overlay, readAlpha);
            }
            // Model parts write each vertex through this one call; the interface default splits it into six (see
            // EntityGlintRender.CapturingModelConsumer).
            @Override public void addVertex(float x, float y, float z, int color, float u, float v, int overlay,
                                            int light, float nx, float ny, float nz) {
                record(bucket, x, y, z, u, v);
                if (d != null) d.addVertex(x, y, z, color, u, v, overlay, light, nx, ny, nz);
            }
            @Override public VertexConsumer addVertex(float x, float y, float z) { px = x; py = y; pz = z; if (d != null) d.addVertex(x, y, z); return this; }
            @Override public VertexConsumer setUv(float u, float v) { record(bucket, px, py, pz, u, v); if (d != null) d.setUv(u, v); return this; }
            @Override public VertexConsumer setColor(int red, int green, int blue, int alpha) { if (d != null) d.setColor(red, green, blue, alpha); return this; }
            @Override public VertexConsumer setUv1(int u, int v) { if (d != null) d.setUv1(u, v); return this; }
            @Override public VertexConsumer setUv2(int u, int v) { if (d != null) d.setUv2(u, v); return this; }
            @Override public VertexConsumer setNormal(float nx, float ny, float nz) { if (d != null) d.setNormal(nx, ny, nz); return this; }
        }
    }

    // What /glintprofile reports at the end of each scenario.
    static {
        GlintProfiler.gauge("glow.maskTargetPixels", () -> maskTarget == null ? 0 : (long) maskTarget.width * maskTarget.height);
        GlintProfiler.gauge("glow.offscreenTargets", () -> (maskTarget != null ? 1 : 0) + (rowTarget != null ? 1 : 0)
                + (worldDeferredMask != null ? 1 : 0) + (chromaticTarget != null ? 1 : 0));
        GlintProfiler.gauge("glow.silhouetteTypes", () -> texSilhouetteRTs.size() + texSilhouetteTriRTs.size());
        GlintProfiler.gauge("glow.jobArrays", JOB_ARRAYS::size);
        GlintProfiler.gauge("glow.jobArraysKB", () -> {
            long floats = 0;
            for (float[] a : JOB_ARRAYS) floats += a.length;
            return floats * 4 >> 10;
        });
    }
}
