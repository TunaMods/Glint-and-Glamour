package net.tunamods.customglint.common.client;

import static net.tunamods.customglint.CustomGlintMod.MOD_ID;

import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.mixin.CompositeRenderTypeAccessor;
import net.tunamods.customglint.common.mixin.CompositeStateAccessor;
import net.tunamods.customglint.common.mixin.TextureStateShardAccessor;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.shaders.BlendMode;
import com.mojang.blaze3d.shaders.Uniform;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.core.Vec3i;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraftforge.client.event.RegisterShadersEvent;
import net.minecraftforge.client.model.IQuadTransformer;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;

import com.google.common.collect.MapMaker;

import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.annotation.Nullable;

/**
 * Glowing objects' silhouettes go into an offscreen mask, then a composite draws a ring per object over the scene.
 * The silhouette pass discards fragments behind the scene's depth, so nothing rings through a wall.
 */
public final class GlowOutlineRenderer extends RenderStateShard {

    private static final Logger LOGGER = LogUtils.getLogger();

    private GlowOutlineRenderer() { super("", () -> {}, () -> {}); }

    // Outline categories + per-object id keys
    // key = (category << 5) | id : top 2 bits = category, low 5 = a running 1..31 id. Stamped into the
    // silhouette vertex-colour alpha so the composite keeps each object's ring separate and picks a
    // per-category thickness (see glow_composite.fsh THICKNESS[]).
    public static final int CAT_ENTITY = 0, CAT_ARMOR = 1, CAT_ITEM = 2, CAT_HELD_FP = 3;

    // Per-category ring thickness in texels. MUST mirror glow_composite.fsh THICKNESS[]. Times an object's
    // distance scale it gives that object's composite kernel radius and scissor pad.
    private static final int[] CAT_THICKNESS = { 4, 4, 3, 7 };

    // Every glowing object gets a key for the frame, 1 and up: one per item job, and one per figure (an entity
    // instance) shared by its body, surface layers and worn armor so they compose as one ring. The key never
    // reaches the mask. The mask holds 5 bits of id, so each drain maps its objects onto ids 1..31
    // (assignMaskIds), and the category rides the job, not the key. Reset each frame in beginFrame().
    private static int glowKeyCounter = 0;

    private static int nextObjectKey() { return ++glowKeyCounter; }

    // category is unused here: it travels with the job the key is queued with.
    public static int nextGlowKey(int category) { return nextObjectKey(); }

    private static final Map<Object, Integer> glowKeyByIdentity = new IdentityHashMap<>();

    public static int glowKeyFor(Object identity, int category) {
        return glowKeyByIdentity.computeIfAbsent(identity, k -> nextObjectKey());
    }

    // A key nextGlowKey or glowKeyFor did not hand out this frame (another mod building its own) is an object of
    // its own, so it still gets an id and stays inside the drain's tables.
    private static int ownKey(int key) {
        return key >= 1 && key <= glowKeyCounter ? key : nextObjectKey();
    }

    private static ShaderInstance silhouetteShader;
    private static ShaderInstance compositeShader;

    private static ShaderInstance rowScanShader;

    private static Uniform uSearchRadius, uThicknessScale, uProjA, uProjB,
            uTargetId, uGuiMode, uUseRowScan;
    private static Uniform uSilBiasScale;
    private static Uniform uRowSearchRadius, uRowTargetId;

    // The "vertex" and "fragment" names inside each core-shader JSON must be namespaced
    // ("customglint:glow_silhouette"); a bare name defaults to minecraft.
    public static void registerShaders(RegisterShadersEvent event) {
        // Cleared first, so a program that fails to load on a reload doesn't leave the closed one in use. The
        // drains skip without the first two. The row scan is registered on its own, since the composite runs
        // without it, scanning its full kernel everywhere.
        silhouetteShader = null;
        compositeShader = null;
        rowScanShader = null;
        CustomGlintRenderer.registerShader(event, "glow_silhouette", DefaultVertexFormat.NEW_ENTITY, shader -> {
            silhouetteShader = shader;
            uSilBiasScale = shader.getUniform("OcclusionBiasScale");
        });
        CustomGlintRenderer.registerShader(event, "glow_composite", DefaultVertexFormat.POSITION_TEX, shader -> {
            compositeShader = shader;
            uSearchRadius   = shader.getUniform("SearchRadius");
            uThicknessScale = shader.getUniform("ThicknessScale");
            uProjA          = shader.getUniform("ProjA");
            uProjB          = shader.getUniform("ProjB");
            uTargetId       = shader.getUniform("TargetId");
            uGuiMode        = shader.getUniform("GuiMode");
            uUseRowScan     = shader.getUniform("UseRowScan");
        });
        CustomGlintRenderer.registerShader(event, "glow_rowscan", DefaultVertexFormat.POSITION_TEX, shader -> {
            rowScanShader = shader;
            uRowSearchRadius = shader.getUniform("SearchRadius");
            uRowTargetId     = shader.getUniform("TargetId");
        });
    }

    private static TextureTarget maskTarget;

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

    private static void ensureTarget(int width, int height) {
        if (maskTarget != null && (maskTarget.width != width || maskTarget.height != height)) {
            maskTarget.destroyBuffers();
            maskTarget = null;
        }
        if (maskTarget == null) {
            maskTarget = new TextureTarget(width, height, true, Minecraft.ON_OSX);
            maskTarget.setClearColor(0.0f, 0.0f, 0.0f, 0.0f);
            maskTarget.setFilterMode(GL11.GL_NEAREST);
        }
    }

    // EnhancedVisuals' blood splatters (VisualTypeParticle, position_tex_col_smooth) blend srcalpha/1-srcalpha into
    // the alpha channel too, so on an alpha-composited window each one shows as a black box (the RGB is right; an
    // F2 screenshot looks clean). A masked clear sets alpha to 1 without touching colour. Once, at the end of the
    // HUD frame.
    public static void forceMainAlphaOpaque() {
        GlintProfiler.count(GlintProfiler.Stat.ALPHA_CLEAR);
        RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
        main.bindWrite(true);
        RenderSystem.colorMask(false, false, false, true);
        RenderSystem.clearColor(0.0f, 0.0f, 0.0f, 1.0f);
        RenderSystem.clear(GL11.GL_COLOR_BUFFER_BIT, Minecraft.ON_OSX);
        RenderSystem.colorMask(true, true, true, true);
    }

    static void registerGauges() {
        GlintProfiler.gauge("glow.silhouetteTypes", () -> texSilhouetteRTs.size() + texSilhouetteTriRTs.size());
        GlintProfiler.gauge("glow.vertexArenaKB", () -> arena.length * 4L >> 10);
        GlintProfiler.gauge("glow.maskTarget", () -> maskTarget == null ? 0 : (long) maskTarget.width * maskTarget.height);
    }

    public static void release() {
        if (maskTarget != null) { maskTarget.destroyBuffers(); maskTarget = null; }
        if (rowTarget != null) { rowTarget.destroyBuffers(); rowTarget = null; }
        texSilhouetteRTs.clear();
        texSilhouetteTriRTs.clear();
        rtTextureCache.clear();
    }

    // Silhouette RenderType
    // NEW_ENTITY so putBulkData writes naturally; the silhouette shader reads only Position/Color/UV0.
    // NO_CULL solid union, LEQUAL depth (front-most fragment wins), no blend; occlusion is done in-shader
    // against the scene depth (Sampler1, bound by the drain just before the flush). The shader
    // alpha-discards against the bound texture so the mask traces the real shape.
    private static RenderType buildSilhouetteRT(String name, ResourceLocation tex) {
        return buildSilhouetteRT(name, tex, VertexFormat.Mode.QUADS);
    }

    // Mode-parameterised variant. Epic Fight (and any renderer that draws through a TRIANGLES-mode
    // RenderType) pushes a triangle-list vertex stream; replaying that stream through a QUADS buffer
    // scrambles the topology, so its silhouette is traced through a TRIANGLES-mode RT instead. The
    // silhouette shader reads only Position/Color/UV0, so the primitive mode is the only thing that
    // has to match the captured stream.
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
                        .setCullState(NO_CULL)
                        .setDepthTestState(LEQUAL_DEPTH_TEST)
                        .setTransparencyState(NO_TRANSPARENCY)
                        .setWriteMaskState(COLOR_DEPTH_WRITE)
                        .createCompositeState(false));
    }

    // Item sprites live in the block atlas, so flat/3D baked items trace their shape against it.
    private static RenderType silhouetteRT;

    private static RenderType silhouetteRT() {
        if (silhouetteRT == null) silhouetteRT = buildSilhouetteRT("customglint:glow_silhouette", TextureAtlas.LOCATION_BLOCKS);
        return silhouetteRT;
    }

    // Fallback for a special-item RenderType whose own texture couldn't be resolved: opaque vanilla white, so the
    // alpha test always passes and the whole model hull fills.
    private static final ResourceLocation WHITE_TEXTURE = new ResourceLocation("minecraft", "textures/misc/white.png");

    // Mods that mint a texture per entity (skins, generated armor textures) would otherwise grow the two maps
    // below for the whole session.
    private static final int SILHOUETTE_CACHE_CAP = 256;

    // A special item's ring follows its own texture's alpha, so its silhouette type is per texture.
    private static final Map<ResourceLocation, RenderType> texSilhouetteRTs =
            CustomGlintRenderer.boundedTypeCache(SILHOUETTE_CACHE_CAP);

    private static RenderType silhouetteTexRT(ResourceLocation tex) {
        return texSilhouetteRTs.computeIfAbsent(tex,
                t -> buildSilhouetteRT("customglint:glow_silhouette_tex_" + t, t));
    }

    private static final Map<ResourceLocation, RenderType> texSilhouetteTriRTs =
            CustomGlintRenderer.boundedTypeCache(SILHOUETTE_CACHE_CAP);

    private static RenderType silhouetteTexTriangleRT(ResourceLocation tex) {
        return texSilhouetteTriRTs.computeIfAbsent(tex,
                t -> buildSilhouetteRT("customglint:glow_silhouette_tri_" + t, t, VertexFormat.Mode.TRIANGLES));
    }

    // A BEWLR (trident, shield, modded custom renderers) draws its model through RenderTypes bound to the
    // item's own texture, whose alpha is the real shape. Read that texture off the composite state via the
    // accessor mixins; WHITE_TEXTURE (full fill) for non-composite / textureless RTs. Cached per RenderType.
    // Weak (identity) keys: a mod that makes a RenderType per draw would otherwise pin every one it ever made here
    // until the next resource reload.
    private static final Map<RenderType, ResourceLocation> rtTextureCache = new MapMaker().weakKeys().makeMap();

    public static ResourceLocation resolveRenderTypeTexture(RenderType rt) {
        ResourceLocation r = rtTextureCache.get(rt);
        if (r != null) return r;
        r = reflectRenderTypeTexture(rt);
        rtTextureCache.put(rt, r);
        return r;
    }

    private static ResourceLocation reflectRenderTypeTexture(RenderType rt) {
        try {
            if (rt instanceof CompositeRenderTypeAccessor crt) {
                RenderType.CompositeState state = crt.customglint$state();
                RenderStateShard.EmptyTextureStateShard texState =
                        ((CompositeStateAccessor) (Object) state)
                                .customglint$textureState();
                if (texState instanceof TextureStateShardAccessor tsa) {
                    return tsa.customglint$cutoutTexture().orElse(WHITE_TEXTURE);
                }
            }
        } catch (Throwable ignored) {
            // Non-composite RT or renamed field → fall back to the white-fill hull.
        }
        return WHITE_TEXTURE;
    }

    private static final BufferBuilder MASK_BUILDER = new BufferBuilder(4096);
    private static final MultiBufferSource.BufferSource MASK_BUFFERS = MultiBufferSource.immediate(MASK_BUILDER);

    // Composite scissor / distance thinning
    // Slack px added beyond the ring reach when padding a projected box, so rounding the float bounds to
    // whole pixels can never clip the outermost ring texel.
    private static final int SCISSOR_MARGIN = 3;
    private static final float[] camBox = new float[6]; // minX,minY,minZ, maxX,maxY,maxZ (camera-relative)

    private static final Matrix4f ACC_MVP = new Matrix4f();
    private static final Vector4f SCRATCH_V = new Vector4f();
    private static int ACC_W, ACC_H;

    // Exact on-screen bounds (GL bottom-left px) of the silhouette currently being accumulated, tracked
    // per drawn vertex (stable across the near plane, unlike projecting synthetic AABB corners).
    private static final float[] screenBox = new float[4]; // minX,minY,maxX,maxY

    // {@code prio} layers worn pieces over the body within the far→near order (unused in world/GUI here,
    // kept for parity); {@code snap} is the per-object ring reach in framebuffer texels. snap=1.0 for world
    // (per-pixel dilation); for GUI icons it is the icon's ring reach so the composite dilates in icon-pixel
    // steps and the ring matches the pixel-art icon instead of a screen-pixel-smooth edge.
    // {@code thickness} = the widest category thickness among the box's silhouettes (world only, 0 in the
    // GUI, which derives its reach from snap). Times scale it bounds the ring, so it sets the pass radius.
    private record Box(int x, int y, int w, int h, float scale, int id, float dist, float snap,
                       int thickness) {}
    private static final List<Box> itemBoxes = new ArrayList<>();

    // The world ring thins with distance as REF_DIST/dist, clamped to [MIN_SCALE, 1]. 4 blocks is about
    // arm's length, so a ring never grows past its full thickness on a nearby item; the 0.40 floor keeps a
    // distant ring from thinning below what a pixel can carry and dropping out entirely.
    private static final float REF_DIST = 4.0f;   // blocks
    private static final float MIN_SCALE = 0.40f;

    // GUI ring thickness as a FRACTION of an icon (1/16) pixel, matching the reference GUI outline THICKNESS.
    // The composite reach is this * the icon's on-screen pixel size, in framebuffer texels, so the ring reads
    // as a thin ~1px line rather than a full blocky icon-pixel.
    private static final float GUI_RING_ITEM_PIXELS = 0.6f;

    private static void resetCamBox() {
        camBox[0] = camBox[1] = camBox[2] = Float.POSITIVE_INFINITY;
        camBox[3] = camBox[4] = camBox[5] = Float.NEGATIVE_INFINITY;
        screenBox[0] = screenBox[1] = Float.POSITIVE_INFINITY;
        screenBox[2] = screenBox[3] = Float.NEGATIVE_INFINITY;
    }

    private static void beginAccumulation(int width, int height, Matrix4f modelView, Matrix4f proj) {
        ACC_MVP.set(proj).mul(modelView);
        ACC_W = width;
        ACC_H = height;
    }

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

    // Capture queue

    // {@code anchor} = the GUI-space slot centre + size (the {@code cg_guiAnchor} tuple); null for
    // world / first-person jobs (they scissor by silhouette bounds, not a slot).
    private record ItemJob(List<BakedQuad> quads, PoseStack.Pose pose, Matrix4f modelView,
                           int color, int category, float[] anchor, int[] scissor, int key) {}

    // Camera-relative [x,y,z,u,v] per vertex, traced against tex. data is the frame's vertex arena as it stood when the
    // job was queued, offset where this job's vertices start in it. triangles replays through a TRIANGLES-mode type
    // (Epic Fight's triangle lists).
    private record ModelJob(float[] data, int offset, int len, ResourceLocation tex, Matrix4f modelView,
                            int color, int key, int category, float[] anchor, int[] scissor, boolean triangles) {}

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

    // pose is the item's camera-relative pose at its render RETURN, modelView a copy of the live modelview there.
    // The drain replays that modelview: the AFTER_WEATHER one would apply the camera twice and offset the ring.
    public static void queueWorldItem(List<BakedQuad> quads, PoseStack.Pose pose, Matrix4f modelView,
                                      int light, int color) {
        if (!pose.pose().isFinite()) return;
        if (CustomGlintRenderer.isInShadowPass()) return;
        GlintProfiler.count(GlintProfiler.Stat.GLOW_JOB);
        worldJobs.add(new ItemJob(quads, pose, modelView, color, CAT_ITEM, null, null, nextObjectKey()));
    }

    // pose is the reproduced GUI transform, so the vertices are in GUI screen space. anchor is the slot's centre
    // and size, which the drain sizes the ring to; the live scissor is captured so the ring clips as the icon did.
    public static void queueGuiItem(List<BakedQuad> quads, PoseStack.Pose pose, int light, int color,
                                    float[] anchor) {
        if (!pose.pose().isFinite()) return;
        GlintProfiler.count(GlintProfiler.Stat.GLOW_JOB);
        guiJobs.add(new ItemJob(quads, pose, null, color, CAT_ITEM, anchor, captureScissor(), nextObjectKey()));
    }

    // Set across GameRenderer.renderItemInHand (the vanilla first-person hand pass, which nothing cancels).
    // Anything captured while it is set goes to the FP held queue whatever its display context: Punchy and
    // First-Person Model draw the held item with a THIRD_PERSON_*_HAND context, which would send it to the world
    // queue and its ring off-screen. Lowered at every frame start, so a hand render that was cancelled or threw
    // can't route the next frame's world items here.
    private static boolean inFpHand;
    public static void setFpHandPass(boolean v) { inFpHand = v; }
    public static boolean inFpHandPass() { return inFpHand; }

    // Our hand-pass flag (vanilla, Punchy, FPM off-pack), or Iris's HAND phase: under a pack the hand is drawn
    // there, outside renderItemInHand and renderHandsWithItems, so the flag never arms.
    public static boolean isFpHand() { return inFpHandPass() || CustomGlintRenderer.isShaderHandPass(); }

    // Drained at the end of the hand pass under the hand-FOV projection, over the already flushed hand items.
    public static void queueHeldFpItem(List<BakedQuad> quads, PoseStack.Pose pose, Matrix4f modelView,
                                       int light, int color) {
        if (!pose.pose().isFinite()) return;
        if (CustomGlintRenderer.isInShadowPass()) return;
        snapshotHeldFpProjection();
        GlintProfiler.count(GlintProfiler.Stat.GLOW_JOB);
        heldFpJobs.add(new ItemJob(quads, pose, modelView, color, CAT_HELD_FP, null, null, nextObjectKey()));
    }

    // A multi-texture item (shield base and banner patterns) passes the same key for every bucket, so they form
    // one ring. modelView is replayed by the world and first-person drains; the GUI drain uses the live matrices.
    static void addItemModelJob(float[] data, int len, ResourceLocation tex, Matrix4f modelView,
                                int color, ItemDisplayContext ctx, int key, float[] anchor) {
        if (CustomGlintRenderer.isInShadowPass()) return;
        key = ownKey(key);
        if (len < 4 * VERTEX_FLOATS || tex == null) return;
        int offset = stash(data, len);
        if (offset < 0) return;
        boolean gui = ctx == ItemDisplayContext.GUI;
        boolean fp = !gui && (isFpHand()
                || ctx == ItemDisplayContext.FIRST_PERSON_LEFT_HAND
                || ctx == ItemDisplayContext.FIRST_PERSON_RIGHT_HAND);
        ModelJob job = new ModelJob(arena, offset, len, tex, modelView, color, key, fp ? CAT_HELD_FP : CAT_ITEM,
                gui ? anchor : null, gui ? captureScissor() : null, false);
        if (gui) modelGuiJobs.add(job);
        else if (fp) { snapshotHeldFpProjection(); modelFpJobs.add(job); }
        else modelWorldJobs.add(job);
    }

    // data is camera-relative [x,y,z,u,v] per vertex in QUADS order. key comes from glowKeyFor, so a figure's body,
    // surface layers and armor form one ring.
    public static void queueModelOutline(float[] data, int len, ResourceLocation tex, Matrix4f modelView,
                                         int color, int key, int category) {
        if (CustomGlintRenderer.isInShadowPass()) return;
        key = ownKey(key);
        if (len < 4 * VERTEX_FLOATS || tex == null) return;
        int offset = stash(data, len);
        if (offset < 0) return;
        modelWorldJobs.add(new ModelJob(arena, offset, len, tex, modelView, color, key, category, null, null, false));
    }

    public static void queueModelOutlineTriangles(float[] data, int len, ResourceLocation tex, Matrix4f modelView,
                                                  int color, int key, int category) {
        if (CustomGlintRenderer.isInShadowPass()) return;
        key = ownKey(key);
        if (tex == null) return;
        int verts = len / VERTEX_FLOATS;
        verts -= verts % 3; // TRIANGLES: whole primitives only
        int usable = verts * VERTEX_FLOATS;
        if (usable < 3 * VERTEX_FLOATS) return;
        int offset = stash(data, usable);
        if (offset < 0) return;
        modelWorldJobs.add(new ModelJob(arena, offset, usable, tex, modelView, color, key, category, null, null, true));
    }

    public static void beginFrame() {
        worldJobs.clear();
        heldFpJobs.clear();
        guiJobs.clear();
        modelWorldJobs.clear();
        modelFpJobs.clear();
        modelGuiJobs.clear();
        glowKeyByIdentity.clear();
        glowKeyCounter = 0;
        heldFpProjValid = false;
        inFpHand = false;
        arenaUsed = 0;
        liveModelView = null;
    }

    // A broken pose from another mod (a NaN arm swing from extreme haste, a zero-scale render) or any other
    // failure inside one of our passes must cost that frame's rings, never the game. Every public pass runs
    // through here: the first failure per pass is logged with its stack, the frame's queued jobs are dropped,
    // and the GL state our passes change is put back for whatever renders next.
    private static final Set<String> loggedFailures = new HashSet<>();

    private static void guarded(String pass, Runnable body) {
        try {
            body.run();
        } catch (RuntimeException e) {
            if (loggedFailures.add(pass)) {
                LOGGER.error("[customglint] {} failed; skipping glow rings this frame", pass, e);
            }
            beginFrame();
            restoreRenderState();
        }
    }

    private static void restoreRenderState() {
        try {
            MASK_BUFFERS.endBatch();
        } catch (RuntimeException ignored) {
            // A half-built batch can't be flushed; the next frame starts a fresh one.
        }
        RenderSystem.setShaderTexture(1, 0);
        RenderSystem.disableScissor();
        RenderSystem.colorMask(true, true, true, true);
        RenderSystem.depthMask(true);
        RenderSystem.enableDepthTest();
        RenderSystem.disableBlend();
        RenderSystem.defaultBlendFunc();
        Minecraft.getInstance().getMainRenderTarget().bindWrite(true);
    }

    // Every captured silhouette is copied out of its recorder, which is reused for the next capture. One array
    // for the frame rather than one per job: a scene of glowing mobs queued a few dozen arrays a frame, each
    // garbage by the next. It is rewound at frame start and replaced when it fills; jobs queued before that keep
    // the array they were queued against, so they are untouched.
    private static float[] arena = new float[1 << 15];
    // A silhouette vertex: camera-relative x, y, z, then u, v.
    static final int VERTEX_FLOATS = 5;
    private static int arenaUsed;

    // -1 when a value isn't finite: the vertices are projected later, and one bad value would poison the screen box.
    private static int stash(float[] data, int len) {
        if (arenaUsed + len > arena.length) {
            arena = new float[Math.max(arena.length * 2, len * 2)];
            arenaUsed = 0;
        }
        int offset = arenaUsed;
        float[] to = arena;
        for (int i = 0; i < len; i++) {
            float v = data[i];
            if (!Float.isFinite(v)) return -1;
            to[offset + i] = v;
        }
        arenaUsed = offset + len;
        GlintProfiler.count(GlintProfiler.Stat.GLOW_JOB);
        return offset;
    }

    // A capture keeps the modelview it was drawn under for the deferred replay. Within one pass every capture
    // sees the same live matrix, so they share one copy instead of each making its own, and the drain groups
    // jobs by that instance.
    private static Matrix4f liveModelView;

    // Never modified once handed out.
    public static Matrix4f liveModelView() {
        Matrix4f live = RenderSystem.getModelViewMatrix();
        if (liveModelView == null || !liveModelView.equals(live)) liveModelView = new Matrix4f(live);
        return liveModelView;
    }

    // Off-pack only, at AFTER_WEATHER, where the live projection is the one the items were drawn with. Under a pack
    // see drainWorldShaderPack.
    public static void drainWorld() { guarded("drainWorld", GlowOutlineRenderer::drainWorldUnguarded); }

    private static void drainWorldUnguarded() {
        drain(worldJobs, modelWorldJobs, RenderSystem.getProjectionMatrix());
    }

    // Snapshot of the hand-FOV projection taken when a first-person held item is captured (inside the hand
    // pass, where it is drawn). Replayed at the drain rather than read live there, because the live matrix can
    // move in between: under a shader pack the drain is deferred to renderItemInHand RETURN, and sprint's
    // dynamic FOV shifts it further. Off-pack the snapshot equals the live projection, so this is a no-op there.
    private static final Matrix4f HELD_FP_PROJ = new Matrix4f();
    private static boolean heldFpProjValid = false;

    /** Capture the projection a first-person held item is drawn under: the live one, read inside the hand pass.
     *
     *  <p>TRIED: preferring the shader mod's captured gbuffer projection here when a pack is active, on the
     *  theory that the pack rasterizes the hand under its own matrix rather than the vanilla hand-FOV one the
     *  RenderSystem still holds. It is wrong. Once the mask is drawn through the same matrix the boxes are
     *  measured with, that choice puts the entire ring visibly down-left of the item under Bliss, while the live
     *  matrix lands it on the item. The hand rasterizes under the live projection; keep reading it. */
    public static void snapshotHeldFpProjection() {
        HELD_FP_PROJ.set(RenderSystem.getProjectionMatrix());
        heldFpProjValid = true;
    }

    /** Drain first-person held-item outlines at the RETURN of {@code renderItemInHand}, replaying the
     *  hand-FOV projection snapshotted when the item was drawn (see {@link #snapshotHeldFpProjection()}). */
    public static void drainHeldFp() { guarded("drainHeldFp", GlowOutlineRenderer::drainHeldFpUnguarded); }

    private static void drainHeldFpUnguarded() {
        drain(heldFpJobs, modelFpJobs, heldFpProjValid ? HELD_FP_PROJ : RenderSystem.getProjectionMatrix(), false);
        heldFpProjValid = false;
    }

    // Shader-pack (Oculus/Iris) deferred world drain
    // Snapshot of the live world projection taken at AFTER_WEATHER (which fires every frame BEFORE Iris's
    // end-of-renderLevel composite). Under a pack the world drain runs at renderLevel RETURN, past which the
    // live projection has moved to GUI ortho, so the deferred drain replays this snapshot instead.
    private static final Matrix4f WORLD_PROJ = new Matrix4f();
    private static boolean worldProjValid = false;

    /** Capture the live world projection. Called every frame at {@code AFTER_WEATHER}. */
    public static void snapshotWorldProjection() {
        WORLD_PROJ.set(RenderSystem.getProjectionMatrix());
        worldProjValid = true;
    }

    /** Deferred world drain for the shader-pack path. Iris composites its scene to the main render target
     *  at the RETURN of {@code LevelRenderer.renderLevel} ({@code finalizeLevelRendering}), overwriting
     *  anything drawn during the earlier RenderLevelStageEvent phases, so under a pack the ring must be
     *  composited AFTER that, replaying the {@link #snapshotWorldProjection() AFTER_WEATHER} projection. */
    public static void drainWorldShaderPack() { guarded("drainWorldShaderPack", GlowOutlineRenderer::drainWorldShaderPackUnguarded); }

    private static void drainWorldShaderPackUnguarded() {
        if (!worldProjValid) { worldJobs.clear(); modelWorldJobs.clear(); return; }
        drain(worldJobs, modelWorldJobs, WORLD_PROJ);
    }

    // Drain GUI / inventory / HUD item outlines, once per GUI context (container foreground, screen post, HUD
    // post; see CustomGlintClientInit) so a frame's glowing icons share one mask pass. By then the icons
    // have flushed, and the GUI matrices they drew under are still live (the slot position lives in the captured
    // pose). Differs from drain: no modelview replay; no scene-depth occlusion (stale world depth would
    // hide every icon); ring thickness follows the icon's on-screen size (GUI_RING_ITEM_PIXELS), not distance;
    // each box is clipped to the scissor captured when its icon drew, since the screen's is popped by now.
    public static void drainGui() { drainGui(Minecraft.getInstance().getMainRenderTarget()); }

    // Into target, for GUI drawn to a target of its own (the guide's page export); it is left bound.
    public static void drainGui(RenderTarget target) {
        guarded("drainGui", () -> drainGuiUnguarded(target));
    }

    // The scissor drainGuiUnguarded found, restored in its finally. Not reentrant: GUI drains never nest.
    private static final int[] PREV_SCISSOR = new int[4];

    private static void drainGuiUnguarded(RenderTarget main) {
        if (guiJobs.isEmpty() && modelGuiJobs.isEmpty()) return;
        if (silhouetteShader == null || compositeShader == null) { guiJobs.clear(); modelGuiJobs.clear(); return; }

        // The composite toggles the scissor per box, so the live one is handed back after. It isn't any icon's
        // clip; those come from each job's captured scissor.
        boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        int[] prevBox = PREV_SCISSOR;
        if (prevScissor) GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, prevBox);

        long started = GlintProfiler.begin();
        snapshotAmbientState();
        try {
            ensureTarget(main.width, main.height);
            // GUI is drained immediately while the GUI ortho matrices are live, so accumulate under the LIVE
            // modelview (no captured-modelview push like the world drain).
            beginAccumulation(main.width, main.height, RenderSystem.getModelViewMatrix(), RenderSystem.getProjectionMatrix());

            // Clear the mask for this drain. The GUI now drains a few times per frame (once per GUI context:
            // HUD post, container foreground, screen post) instead of once per item flush, so a per-drain clear is
            // cheap and keeps each context's mask clean (a later dragged-item / tooltip drain can't pick up a
            // stale silhouette from the slot pass that already composited).
            RenderSystem.depthMask(true);
            RenderSystem.colorMask(true, true, true, true);
            maskTarget.clear(Minecraft.ON_OSX);
            maskTarget.bindWrite(true);
            RenderSystem.setShaderTexture(1, 0);
            itemBoxes.clear();
            assignMaskIds(guiJobs, modelGuiJobs, main, null);

            VertexConsumer base = MASK_BUFFERS.getBuffer(silhouetteRT());
            for (ItemJob job : guiJobs) {
                resetCamBox();
                int id = maskIdOf(job.key);
                int r = (job.color >> 16) & 0xFF, g = (job.color >> 8) & 0xFF, b = job.color & 0xFF;
                SilhouetteConsumer sc = new SilhouetteConsumer(base, r, g, b, (job.category << 5) | id);
                emitItem(sc, job);
                Box box = computeGuiBox(main.width, main.height, id, false, job.anchor);
                box = clipToScissor(box, job.scissor());
                if (box != null) itemBoxes.add(box);
            }
            for (ModelJob job : modelGuiJobs) {
                resetCamBox();
                VertexConsumer tc = MASK_BUFFERS.getBuffer(silhouetteTexRT(job.tex));
                int r = (job.color >> 16) & 0xFF, g = (job.color >> 8) & 0xFF, b = job.color & 0xFF;
                int id = maskIdOf(job.key);
                SilhouetteConsumer sc = new SilhouetteConsumer(tc, r, g, b, (job.category << 5) | id);
                emitModel(sc, job);
                Box box = computeGuiBox(main.width, main.height, id, true, job.anchor);
                box = clipToScissor(box, job.scissor());
                if (box != null) itemBoxes.add(box);
            }
            MASK_BUFFERS.endBatch();
            RenderSystem.setShaderTexture(1, 0);

            if (!itemBoxes.isEmpty()) {
                // Each icon carries its OWN ring reach in framebuffer texels (box.snap). Each pass scans only that
                // reach: SearchRadius = ceil(reach), ThicknessScale = reach / SearchRadius, so a small slot icon
                // doesn't pay for the wand preview's much wider kernel.
                compositeBegin(main, maskTarget, false, true, 0.0f, 0.0f);
                for (int i = 0; i < itemBoxes.size(); i++) {
                    Box box = itemBoxes.get(i);
                    int search = Math.max(1, (int) Math.ceil(box.snap));
                    compositePass(box, box.snap / search, box.id, search);
                }
                compositeEnd();
            }
        } finally {
            bindMainAndResetState(main, true);
            if (prevScissor) RenderSystem.enableScissor(prevBox[0], prevBox[1], prevBox[2], prevBox[3]);
            else RenderSystem.disableScissor();
            guiJobs.clear();
            modelGuiJobs.clear();
            GlintProfiler.end(GlintProfiler.Stat.GLOW_DRAIN_GUI, started);
        }
    }

    // Blend + depth-test ENABLE flags captured at drain entry, restored in bindMainAndResetState. The glow
    // drain runs both in the world phase (blend off, depth on) AND the GUI phase (blend ON, depth-test OFF);
    // it must hand back exactly what it found. Forcing world defaults inside the GUI phase left
    // EnhancedVisuals' fullscreen overlay pass drawing UNBLENDED, which painted the whole screen black.
    private static boolean savedBlend, savedDepthTest;
    // BlendMode.lastApplied is not GL state, but later code depends on it. Both glow shaders declare no blend,
    // so they parse as OPAQUE and leave lastApplied opaque, which makes the next blended shader re-set its own
    // blend function over whatever its caller set. Citadel's post-effect blit (Alex's Caves) relies on that not
    // happening; see GLINT_SHADER_SHARD in CustomGlintRenderer for the black-screen case.
    private static BlendMode savedBlendMode;

    /** Snapshot the ambient blend / depth-test enable flags before the drain mutates GL state. */
    private static void snapshotAmbientState() {
        savedBlend = GL11.glIsEnabled(GL11.GL_BLEND);
        savedDepthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        savedBlendMode = BlendMode.lastApplied;
    }

    /** Guarantee the MAIN render target is the bound draw target and hand back the GL state the surrounding
     *  render phase expects. Called in the finally of every drain so a mid-drain throw (or any leftover mask
     *  texture / scissor / blend the composite set) can never send the rest of the frame into the offscreen
     *  mask (a black screen). {@code guiPhase}: the GUI/HUD render phase has a FIXED invariant: blend ON,
     *  depth-test OFF. So restore that explicitly (not a captured snapshot, which can be a transient
     *  mid-HUD state). Handing EnhancedVisuals' post-HUD overlay pass blend=OFF made it draw opaque and paint
     *  the whole screen black. The world/held drain runs in the 3D pass, so it restores what it found there. */
    private static void bindMainAndResetState(RenderTarget main, boolean guiPhase) {
        main.bindWrite(true);
        RenderSystem.setShaderTexture(0, 0);
        RenderSystem.setShaderTexture(1, 0);
        if (compositeMain != null) { // a composite threw before compositeEnd handed unit 2 back
            RenderSystem.setShaderTexture(2, savedUnit2);
            compositeMain = null;
        }
        RenderSystem.colorMask(true, true, true, true);
        RenderSystem.depthMask(true);
        if (guiPhase) {
            RenderSystem.disableDepthTest();
            RenderSystem.enableBlend();
        } else {
            if (savedDepthTest) RenderSystem.enableDepthTest(); else RenderSystem.disableDepthTest();
            if (savedBlend) RenderSystem.enableBlend(); else RenderSystem.disableBlend();
        }
        RenderSystem.defaultBlendFunc();
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        RenderSystem.disableScissor();
        BlendMode.lastApplied = savedBlendMode;
    }

    /** Shared drain: accumulate the queued silhouettes into the mask under their captured modelview + the
     *  live projection, then run the id-aware composite. Flat baked items trace the block atlas; special
     *  items trace their own texture. The live projection differs per call site (world FOV at AFTER_WEATHER
     *  vs hand FOV at renderHandsWithItems RETURN), which is exactly what each set of jobs was drawn under. */
    private static void drain(List<ItemJob> jobs, List<ModelJob> models, Matrix4f proj) {
        drain(jobs, models, proj, true);
    }

    /** {@code sceneOcclusion=false} leaves the scene-depth sampler unbound so the silhouette shader does not
     *  occlude the ring against the main depth buffer. Used for the first-person held item, which is always
     *  foreground: under a shader pack the hand item's own depth sits in that buffer and would occlude its own
     *  ring ("outline hides behind the item"). World / third-person items keep occlusion (a glowing item behind
     *  a wall must not ring through it). */
    private static void drain(List<ItemJob> jobs, List<ModelJob> models, Matrix4f proj, boolean sceneOcclusion) {
        if (jobs.isEmpty() && models.isEmpty()) return;
        if (silhouetteShader == null || compositeShader == null) { jobs.clear(); models.clear(); return; }
        RenderTarget main = Minecraft.getInstance().getMainRenderTarget();
        long started = GlintProfiler.begin();
        ensureTarget(main.width, main.height);
        snapshotAmbientState();
        try {
            accumulate(jobs, models, main, proj, sceneOcclusion);
            composite(main, itemBoxes, proj.m22(), proj.m32());
        } finally {
            bindMainAndResetState(main, false);
            jobs.clear();
            models.clear();
            GlintProfiler.end(GlintProfiler.Stat.GLOW_DRAIN_WORLD, started);
        }
    }

    /** Accumulate the silhouettes of {@code jobs}+{@code models} into the mask and compute each object's
     *  screen box into {@link #itemBoxes}. Leaves the mask bound for writing.
     *
     *  <p>Every job replays under the modelview it was DRAWN with (captured at its render RETURN), not the
     *  live drain-time modelview. Those differ on 1.20.1, and the live one offsets the ring. Jobs are grouped
     *  by that captured matrix ({@link #distinctModelViews}) and each group emits under its own. */
    private static void accumulate(List<ItemJob> jobs, List<ModelJob> models, RenderTarget main, Matrix4f proj,
                                   boolean sceneOcclusion) {
        // Force write masks on before clearing: glClear honours the live GL write masks, and the world
        // phase (AFTER_WEATHER) leaves depthMask=false; without this the mask's depth clear is a silent
        // no-op, the silhouette's LEQUAL test then drops every fragment and nothing rings.
        RenderSystem.depthMask(true);
        RenderSystem.colorMask(true, true, true, true);
        maskTarget.clear(Minecraft.ON_OSX);
        maskTarget.bindWrite(true);
        // Bind the main depth texture to unit 1 so the silhouette shader can occlude fragments behind the
        // scene. Safe: we're writing the MASK, not the main target. Skipped for the always-foreground FP held
        // item (sceneOcclusion=false): under a shader pack its own depth would otherwise occlude its ring.
        RenderSystem.setShaderTexture(1, sceneOcclusion ? main.getDepthTextureId() : 0);
        if (uSilBiasScale != null) uSilBiasScale.set(0.0f);
        itemBoxes.clear();
        assignMaskIds(jobs, models, main, proj);

        // One emit pass per distinct captured modelview, all into the same already-cleared mask, so the
        // composite below still sees every object in one image and runs once.
        for (Matrix4f modelView : distinctModelViews(jobs, models)) {
            accumulateUnder(modelView, jobs, models, main, proj);
        }

        RenderSystem.setShaderTexture(1, 0); // don't leave the resize-volatile main depth bound
    }

    /** The distinct captured modelviews across {@code jobs}+{@code models}, in queue order. Normally one: a
     *  render pass draws everything under a single RS modelview, and each job stored a copy of it.
     *
     *  <p>Picking an item up is the exception, and it is why this can't just read {@code jobs.get(0)}. Vanilla
     *  spawns an {@code ItemPickupParticle} (3 ticks) that re-renders a COPY of the item entity from inside the
     *  particle pass. {@code ParticleEngine.render} pushes the camera rotation onto the RS modelview stack for
     *  that pass, so that one item's silhouette is captured under a camera-rotated modelview, while every
     *  entity / armor silhouette from the earlier entity pass was captured under the plain one. Replaying the
     *  whole drain under either matrix double-transforms the other group and throws its rings across the screen
     *  as ghosts for the particle's lifetime. */
    private static List<Matrix4f> distinctModelViews(List<ItemJob> jobs, List<ModelJob> models) {
        List<Matrix4f> views = new ArrayList<>(1);
        for (ItemJob j : jobs) addDistinctView(views, j.modelView);
        for (ModelJob j : models) addDistinctView(views, j.modelView);
        return views;
    }

    /** Exact equality, not a delta compare: within one pass every job copied the same live {@code RenderSystem}
     *  modelview instance, so matrices that belong to the same group are bit-identical, not merely close. */
    private static void addDistinctView(List<Matrix4f> views, Matrix4f m) {
        if (m == null) return;
        for (Matrix4f v : views) if (v.equals(m)) return;
        views.add(m);
    }

    /** Emit every job captured under {@code modelView} into the already-bound mask, under that modelview. */
    private static void accumulateUnder(Matrix4f modelView, List<ItemJob> jobs, List<ModelJob> models,
                                        RenderTarget main, Matrix4f proj) {
        beginAccumulation(main.width, main.height, modelView, proj);

        // Force BOTH captured matrices onto the RS state for the mask draw. The silhouette RT's shader reads
        // ModelViewMat AND ProjMat off RenderSystem at the endBatch draw, and the screen boxes below are
        // measured through that same pair via ACC_MVP, so the two have to be the same pair or the box does not
        // bound the shape it scissors.
        //
        // Leaving the projection live is what silently mis-sized the box under a shader pack, where the drain is
        // deferred past the point the live matrix still matches the snapshot the boxes were measured with. The
        // difference is a scale, so the box error is negligible at the screen centre and tens of pixels at a
        // corner, which is why only an item posed right out at the edge showed a cut ring.
        PoseStack rsStack = RenderSystem.getModelViewStack();
        rsStack.pushPose();
        rsStack.setIdentity();
        rsStack.mulPoseMatrix(modelView);
        RenderSystem.applyModelViewMatrix();
        Matrix4f prevProj = new Matrix4f(RenderSystem.getProjectionMatrix());
        VertexSorting prevSorting = RenderSystem.getVertexSorting();
        RenderSystem.setProjectionMatrix(proj, VertexSorting.DISTANCE_TO_ORIGIN);

        VertexConsumer base = MASK_BUFFERS.getBuffer(silhouetteRT());
        for (ItemJob job : jobs) {
            if (!modelView.equals(job.modelView)) continue;
            resetCamBox();
            int id = maskIdOf(job.key);
            int r = (job.color >> 16) & 0xFF, g = (job.color >> 8) & 0xFF, b = job.color & 0xFF;
            emitItem(new SilhouetteConsumer(base, r, g, b, (job.category << 5) | id), job);
            Box box = worldBox(main, job.category, id);
            if (box != null) itemBoxes.add(box);
        }
        // The immediate buffer flushes the previous batch whenever the texture's type changes.
        for (ModelJob job : models) {
            if (!modelView.equals(job.modelView)) continue;
            resetCamBox();
            VertexConsumer tc = MASK_BUFFERS.getBuffer(
                    job.triangles ? silhouetteTexTriangleRT(job.tex) : silhouetteTexRT(job.tex));
            int r = (job.color >> 16) & 0xFF, g = (job.color >> 8) & 0xFF, b = job.color & 0xFF;
            int id = maskIdOf(job.key);
            emitModel(new SilhouetteConsumer(tc, r, g, b, (job.category << 5) | id), job);
            Box box = worldBox(main, job.category, id);
            if (box != null) itemBoxes.add(box);
        }
        // Flush before restoring the matrices: the buffered vertices only draw at endBatch, and that draw reads
        // the live matrices. Anything still buffered would draw under the next group's.
        MASK_BUFFERS.endBatch();

        RenderSystem.setProjectionMatrix(prevProj, prevSorting);
        rsStack.popPose();
        RenderSystem.applyModelViewMatrix();
    }

    // Padded for the ring this object can draw (ringRadius), not the widest category in the drain. null when off
    // screen.
    @Nullable
    private static Box worldBox(RenderTarget main, int category, int id) {
        float d = computeDist();
        float scale = computeScale(d);
        int[] box = SCISSOR_SCRATCH;
        if (!computeScissor(main.width, main.height, ringRadius(CAT_THICKNESS[category], scale), box)) return null;
        return new Box(box[0], box[1], box[2], box[3], scale, id, d, 1.0f, CAT_THICKNESS[category]);
    }

    // The composite rings a source out to r = THICKNESS * ThicknessScale, so ceil(r) texels covers every tap.
    private static int ringRadius(int thickness, float scale) {
        return Math.max(1, (int) Math.ceil(thickness * scale));
    }

    // A flat item's quads as [x,y,z,u,v] under its pose, for the bulk write. Render thread only.
    private static float[] itemScratch = new float[64 * 4 * VERTEX_FLOATS];

    private static void emitItem(SilhouetteConsumer sc, ItemJob job) {
        int floats = 0;
        for (BakedQuad quad : job.quads) floats += quadFloats(quad);
        if (itemScratch.length < floats) itemScratch = new float[Math.max(floats, itemScratch.length * 2)];
        int at = 0;
        for (BakedQuad quad : job.quads) {
            recordQuad(job.pose, quad, itemScratch, at);
            at += quadFloats(quad);
        }
        writeVertices(sc, itemScratch, 0, at / VERTEX_FLOATS);
    }

    // The real UVs drive the alpha-discard against the item texture, so the silhouette follows the real shape.
    private static void emitModel(SilhouetteConsumer sc, ModelJob job) {
        writeVertices(sc, job.data, job.offset, job.len / VERTEX_FLOATS);
    }

    private static void writeVertices(SilhouetteConsumer sc, float[] d, int offset, int count) {
        for (int v = sc.push(d, offset, count); v < count; v++) {
            int i = offset + v * VERTEX_FLOATS;
            sc.vertex(d[i], d[i + 1], d[i + 2]);
            sc.color(255, 255, 255, 255);   // overridden to glow colour + key by SilhouetteConsumer
            sc.uv(d[i + 3], d[i + 4]);
            sc.overlayCoords(OverlayTexture.NO_OVERLAY);
            sc.uv2(0);                       // light (unused by the silhouette shader)
            sc.normal(0.0f, 1.0f, 0.0f);
            sc.endVertex();
        }
    }

    /** Composite once per OUTLINE ID, FAR→NEAR. Each pass rings only its own id's silhouette and is
     *  occluded where a nearer silhouette covers it. Matrix-independent (fullscreen blit). Rebinds the
     *  main target even when there are no on-screen boxes so the offscreen mask doesn't stay bound. */
    private static void composite(RenderTarget main, List<Box> boxes, float projA, float projB) {
        if (boxes.isEmpty()) { main.bindWrite(true); return; }
        groupById(boxes);
        boxes.sort((a, b) -> Float.compare(b.dist, a.dist)); // far → near
        compositeBegin(main, maskTarget, true, false, projA, projB);
        for (int i = 0; i < boxes.size(); i++) {
            Box box = boxes.get(i);
            compositePass(box, box.scale, box.id, ringRadius(box.thickness, box.scale));
        }
        compositeEnd();
    }

    /** {@code ringOcclusion}: bind the mask depth to unit 1 so the ring is occluded where a nearer silhouette
     *  covers it (world); off for the GUI (orthographic, depth meaningless). {@code guiMode}: square reach =
     *  ThicknessScale * SearchRadius texels, no morphological-opening guard (matches the pixel-art icon). */
    private static void compositeBegin(RenderTarget main, TextureTarget maskSrc,
                                       boolean ringOcclusion, boolean guiMode, float projA, float projB) {
        // Before main is bound, because creating a target ends by binding framebuffer 0.
        if (rowScanShader != null) ensureRowTarget(main.width, main.height);
        compositeMain = main;
        savedUnit2 = RenderSystem.getShaderTexture(2);
        main.bindWrite(true);
        RenderSystem.disableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.enableBlend();
        RenderSystem.blendFuncSeparate(
                GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE,       GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        RenderSystem.setShader(() -> compositeShader);
        RenderSystem.setShaderTexture(0, maskSrc.getColorTextureId());
        // Mask depth -> unit 1 for ring occlusion (mask is a separate target from the main colour we write,
        // so no feedback). ProjA/ProjB linearise it the same way the silhouette pass projected depth. Under the
        // GUI's orthographic projection that linearisation is meaningless and would reject every ring pixel, so
        // the GUI drain passes ringOcclusion=false: unit 1 reads texture 0 (depth 0) -> nothing is occluded.
        RenderSystem.setShaderTexture(1, ringOcclusion ? maskSrc.getDepthTextureId() : 0);
        if (uProjA != null) uProjA.set(projA);
        if (uProjB != null) uProjB.set(projB);
        if (uGuiMode != null) uGuiMode.set(guiMode ? 1 : 0);
    }

    private static void compositePass(Box box, float thicknessScale, int targetId, int searchRadius) {
        boolean rowScan = rowScan(box, targetId, searchRadius);
        GlintProfiler.count(GlintProfiler.Stat.GLOW_COMPOSITE_PASS);
        if (rowScan) GlintProfiler.count(GlintProfiler.Stat.GLOW_ROW_SCAN);
        RenderSystem.enableScissor(box.x, box.y, box.w, box.h);
        if (uSearchRadius != null) uSearchRadius.set(searchRadius);
        if (uThicknessScale != null) uThicknessScale.set(thicknessScale);
        if (uTargetId != null) uTargetId.set(targetId);
        if (uUseRowScan != null) uUseRowScan.set(rowScan ? 1 : 0);
        drawFullscreenQuad();
        RenderSystem.disableScissor();
    }

    // Estimates, not measured. Below this radius an empty pixel's full kernel is about as cheap as the row scan,
    // and below this area the scan's two framebuffer switches likely cost more than its saved taps.
    private static final int ROW_SCAN_MIN_RADIUS = 3;
    private static final int ROW_SCAN_MIN_AREA = 64 * 64;

    // The composite pass's main target, and the texture unit 2 binding it found, handed back in compositeEnd.
    private static RenderTarget compositeMain;
    private static int savedUnit2;

    // Covers the rows the composite's kernel reaches above and below the box too, and leaves Sampler0 (the mask)
    // where compositeBegin bound it. False when skipped.
    private static boolean rowScan(Box box, int targetId, int searchRadius) {
        if (rowScanShader == null || rowTarget == null || compositeMain == null) return false;
        if (searchRadius < ROW_SCAN_MIN_RADIUS || box.w * box.h < ROW_SCAN_MIN_AREA) return false;
        int y0 = Math.max(0, box.y - searchRadius);
        int y1 = Math.min(rowTarget.height, box.y + box.h + searchRadius);
        if (y1 <= y0) return false;
        rowTarget.bindWrite(false);
        RenderSystem.setShader(() -> rowScanShader);
        if (uRowSearchRadius != null) uRowSearchRadius.set(searchRadius);
        if (uRowTargetId != null) uRowTargetId.set(targetId);
        RenderSystem.enableScissor(box.x, y0, box.w, y1 - y0);
        drawFullscreenQuad();
        RenderSystem.disableScissor();
        compositeMain.bindWrite(false);
        RenderSystem.setShader(() -> compositeShader);
        RenderSystem.setShaderTexture(2, rowTarget.getColorTextureId());
        return true;
    }

    private static void drawFullscreenQuad() {
        Tesselator tess = Tesselator.getInstance();
        BufferBuilder bb = tess.getBuilder();
        bb.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX);
        bb.vertex(0.0, 0.0, 0.0).uv(0.0f, 0.0f).endVertex();
        bb.vertex(1.0, 0.0, 0.0).uv(1.0f, 0.0f).endVertex();
        bb.vertex(1.0, 1.0, 0.0).uv(1.0f, 1.0f).endVertex();
        bb.vertex(0.0, 1.0, 0.0).uv(0.0f, 1.0f).endVertex();
        BufferUploader.drawWithShader(bb.end());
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

    // Render thread only. computeScissor writes here; the Box copies it out at once.
    private static final int[] SCISSOR_SCRATCH = new int[4];

    /** Padded screen-space scissor box (GL bottom-left origin, px) from the per-vertex {@link #screenBox}, written
     *  into {@code out} as x, y, w, h. False when nothing projected in front of the camera. */
    private static boolean computeScissor(int width, int height, int searchRadius, int[] out) {
        if (screenBox[0] > screenBox[2]) return false;
        int pad = searchRadius + SCISSOR_MARGIN;
        int x0 = Math.max(0,     (int) Math.floor(screenBox[0]) - pad);
        int y0 = Math.max(0,     (int) Math.floor(screenBox[1]) - pad);
        int x1 = Math.min(width, (int) Math.ceil(screenBox[2])  + pad);
        int y1 = Math.min(height,(int) Math.ceil(screenBox[3])  + pad);
        if (x1 <= x0 || y1 <= y0) return false;
        out[0] = x0; out[1] = y0; out[2] = x1 - x0; out[3] = y1 - y0;
        return true;
    }

    /** GUI variant of {@link #computeScissor}. {@code anchor} (from {@code ItemRendererMixin#cg_guiAnchor})
     *  carries the icon's GUI-space slot centre {@code [x,y,z]}, its nominal half-size in GUI px {@code [3]}
     *  (8 for a 16-px slot, 40 for the 5x wand preview), and the item texture's resolution {@code [4]}. Both
     *  the ring thickness and the slot clamp are sized off that REAL on-screen icon, not the silhouette
     *  footprint (which a 3D BEWLR overflows). Returns null when nothing accumulated / off-screen. */
    private static Box computeGuiBox(int width, int height, int id, boolean is3d, float[] anchor) {
        if (screenBox[0] > screenBox[2]) return null; // nothing accumulated
        float minX = screenBox[0], minY = screenBox[1], maxX = screenBox[2], maxY = screenBox[3];
        float guiScale = (float) Minecraft.getInstance().getWindow().getGuiScale();

        // Icon centre (framebuffer px) + nominal half-size (framebuffer px), from the projected anchor.
        // Fall back to the silhouette box if the anchor is missing or projects behind the near plane.
        float cx = (minX + maxX) * 0.5f, cy = (minY + maxY) * 0.5f;
        float halfFb = Math.max((maxX - minX), (maxY - minY)) * 0.5f;
        if (anchor != null && anchor.length > 3) {
            halfFb = anchor[3] * guiScale; // GUI px → framebuffer px (GUI ortho scales by guiScale)
            Vector4f p = SCRATCH_V.set(anchor[0], anchor[1], anchor[2], 1.0f);
            ACC_MVP.transform(p);
            if (p.w() > 1.0e-4f) {
                cx = (p.x() / p.w() * 0.5f + 0.5f) * ACC_W;
                cy = (p.y() / p.w() * 0.5f + 0.5f) * ACC_H;
            }
        }

        // Ring thickness scales with one TEXTURE pixel of the item, not a fixed 1/16: the icon is (2*halfFb)
        // framebuffer texels wide spanning texRes texture pixels, so a texture pixel is (2*halfFb / texRes)
        // texels. Keeps the ring the same relative width on a 16x16 icon AND a 32/64 high-res item (which
        // otherwise rings 2x/4x too thick). Floored at 1 texel so a high-res ring at a small gui scale stays
        // visible rather than rounding away.
        float texRes = anchor != null && anchor.length > 4 ? anchor[4] : 16.0f;
        float pxPerTexPx = Math.max(2.0f * halfFb / texRes, 1.0f);
        float reach = Math.max(1.0f, Math.round(GUI_RING_ITEM_PIXELS * pxPerTexPx));

        // 3D BEWLR icons get a small OUTWARD pad so the ring wraps the item; flat sprites trace their own edge
        // (pad 0). The slot clamp below keeps the padded ring inside the icon.
        int pad = is3d ? (int) Math.ceil(reach) : 0;
        int x0 = Math.max(0,      (int) Math.floor(minX) - pad);
        int y0 = Math.max(0,      (int) Math.floor(minY) - pad);
        int x1 = Math.min(width,  (int) Math.ceil(maxX)  + pad);
        int y1 = Math.min(height, (int) Math.ceil(maxY)  + pad);

        // Clamp the ring to the icon's nominal square (centred on the true anchor). A 3D BEWLR whose model
        // projects past its slot can't ring outside the icon; in the big wand preview the nominal square is the
        // 5x recess, so the ring still wraps the whole item. No-op for a flat sprite that already fills its slot.
        x0 = Math.max(x0, (int) Math.floor(cx - halfFb));
        y0 = Math.max(y0, (int) Math.floor(cy - halfFb));
        x1 = Math.min(x1, (int) Math.ceil(cx + halfFb));
        y1 = Math.min(y1, (int) Math.ceil(cy + halfFb));
        if (x1 <= x0 || y1 <= y0) return null;
        return new Box(x0, y0, x1 - x0, y1 - y0, 1.0f, id, 0.0f, reach, 0);
    }

    @Nullable
    private static Box intersectBox(Box b, int[] s) {
        int x0 = Math.max(b.x, s[0]);
        int y0 = Math.max(b.y, s[1]);
        int x1 = Math.min(b.x + b.w, s[0] + s[2]);
        int y1 = Math.min(b.y + b.h, s[1] + s[3]);
        if (x1 <= x0 || y1 <= y0) return null;
        return new Box(x0, y0, x1 - x0, y1 - y0, b.scale, b.id, b.dist, b.snap, b.thickness);
    }

    // The mask carries 5 bits of id, so a drain with more than 31 glowing objects has to reuse ids, and two
    // objects that share one read as the same object to the composite: no ring where they meet. A drain with 31
    // objects or fewer numbers them in order, and past that each object takes the lowest id no object touching its
    // ring box already has. Only that case measures the boxes, with one extra pass over the vertices.

    // The id of each object key for the drain in progress, indexed by key. Written for every object a drain
    // emits before it emits them, so a stale entry from an earlier drain is never read.
    private static int[] maskIdByKey = new int[64];
    // This drain's objects in emission order, the drain each key was last seen in, its index here, and its box.
    private static int[] drainKeys = new int[32];
    private static int[] seenInDrain = new int[64];
    private static int[] indexByKey = new int[64];
    private static Box[] objectBoxes = new Box[32];
    private static int drainStamp;

    private static int maskIdOf(int key) {
        return maskIdByKey[key];
    }

    // proj is what a world drain measures under; null for the GUI drain, which measures under the live matrices.
    private static void assignMaskIds(List<ItemJob> jobs, List<ModelJob> models, RenderTarget main,
                                      @Nullable Matrix4f proj) {
        int keys = glowKeyCounter + 1;
        if (maskIdByKey.length < keys) {
            maskIdByKey = Arrays.copyOf(maskIdByKey, keys * 2);
            seenInDrain = Arrays.copyOf(seenInDrain, keys * 2);
            indexByKey = Arrays.copyOf(indexByKey, keys * 2);
        }
        drainStamp++;
        int count = 0;
        for (ItemJob j : jobs) count = addDrainObject(j.key, count);
        for (ModelJob j : models) count = addDrainObject(j.key, count);
        if (count <= 31) {
            for (int i = 0; i < count; i++) maskIdByKey[drainKeys[i]] = i + 1;
            return;
        }

        if (objectBoxes.length < count) objectBoxes = new Box[count * 2];
        Arrays.fill(objectBoxes, 0, count, null);
        for (ItemJob j : jobs) {
            if (proj != null) beginAccumulation(main.width, main.height, j.modelView, proj);
            resetCamBox();
            emitItem(new SilhouetteConsumer(MEASURE_SINK, 0, 0, 0, 0), j);
            unionObjectBox(j.key, proj != null ? worldBox(main, j.category, 0)
                    : clipToScissor(computeGuiBox(main.width, main.height, 0, false, j.anchor), j.scissor));
        }
        for (ModelJob j : models) {
            if (proj != null) beginAccumulation(main.width, main.height, j.modelView, proj);
            resetCamBox();
            emitModel(new SilhouetteConsumer(MEASURE_SINK, 0, 0, 0, 0), j);
            unionObjectBox(j.key, proj != null ? worldBox(main, j.category, 0)
                    : clipToScissor(computeGuiBox(main.width, main.height, 0, true, j.anchor), j.scissor));
        }

        for (int i = 0; i < count; i++) {
            Box mine = objectBoxes[i];
            int taken = 0;
            if (mine != null) {
                for (int k = 0; k < i; k++) {
                    Box other = objectBoxes[k];
                    if (other != null && touches(mine, other)) taken |= 1 << maskIdByKey[drainKeys[k]];
                }
            }
            int free = ~taken & 0xFFFFFFFE; // ids 1..31
            // Only an object touching 31 others finds none free; it gets one in turn.
            maskIdByKey[drainKeys[i]] = free != 0 ? Integer.numberOfTrailingZeros(free) : i % 31 + 1;
        }
    }

    private static int addDrainObject(int key, int count) {
        if (seenInDrain[key] == drainStamp) return count;
        seenInDrain[key] = drainStamp;
        if (drainKeys.length <= count) drainKeys = Arrays.copyOf(drainKeys, count * 2);
        drainKeys[count] = key;
        indexByKey[key] = count;
        return count + 1;
    }

    private static void unionObjectBox(int key, @Nullable Box box) {
        if (box == null) return;
        int i = indexByKey[key];
        objectBoxes[i] = objectBoxes[i] == null ? box : unionBox(objectBoxes[i], box);
    }

    @Nullable
    private static Box clipToScissor(@Nullable Box box, @Nullable int[] scissor) {
        return box != null && scissor != null ? intersectBox(box, scissor) : box;
    }

    private static final VertexConsumer MEASURE_SINK = new VertexConsumer() {
        @Override public VertexConsumer vertex(double x, double y, double z) { return this; }
        @Override public VertexConsumer color(int red, int green, int blue, int alpha) { return this; }
        @Override public VertexConsumer uv(float u, float v) { return this; }
        @Override public VertexConsumer overlayCoords(int u, int v) { return this; }
        @Override public VertexConsumer uv2(int u, int v) { return this; }
        @Override public VertexConsumer normal(float x, float y, float z) { return this; }
        @Override public void endVertex() {}
        @Override public void defaultColor(int red, int green, int blue, int alpha) {}
        @Override public void unsetDefaultColor() {}
    };

    // Boxes of one outline id, linked through nextInId from the head in ID_HEAD. Ids are 1..31.
    private static final int[] ID_HEAD = new int[32];
    private static int[] nextInId = new int[64];
    private static final List<Box> GROUPED = new ArrayList<>();

    /** Groups boxes by outline id in-place: same-id boxes that touch union into one (max scale, min dist);
     *  distinct ids stay separate for the per-id far-to-near passes.
     *
     *  <p>Same-id boxes that do not touch stay separate too, each a pass of its own. The parts of one figure
     *  (body, layers, armor) overlap, so they still merge. Past 31 glowing objects two that are far apart can
     *  share an id (assignMaskIds never gives one to two that touch), and merging those would give one scissor
     *  rect spanning both with the composite kernel run over everything in between.
     *
     *  <p>One walk to bucket the boxes by id, then a merge inside each bucket, where the restart-from-the-top
     *  loop this replaces was cubic in the box count. */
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
                Math.max(a.snap, b.snap), Math.max(a.thickness, b.thickness));
    }

    // Forces every vertex colour to (glow rgb, key): the silhouette shader reads the glow colour from rgb and the
    // object's key from alpha.
    private static final class SilhouetteConsumer implements VertexConsumer {
        private final VertexConsumer delegate;
        private final int r, g, b, key;

        SilhouetteConsumer(VertexConsumer delegate, int r, int g, int b, int key) {
            this.delegate = delegate;
            this.r = r; this.g = g; this.b = b; this.key = key;
        }

        @Override public VertexConsumer vertex(double x, double y, double z) {
            track((float) x, (float) y, (float) z);
            delegate.vertex(x, y, z);
            return this;
        }

        // Grows the object's camera-space and screen-space boxes by one vertex (the drain's scissor and ring size).
        private static void track(float fx, float fy, float fz) {
            if (fx < camBox[0]) camBox[0] = fx;
            if (fy < camBox[1]) camBox[1] = fy;
            if (fz < camBox[2]) camBox[2] = fz;
            if (fx > camBox[3]) camBox[3] = fx;
            if (fy > camBox[4]) camBox[4] = fy;
            if (fz > camBox[5]) camBox[5] = fz;
            Vector4f p = SCRATCH_V.set(fx, fy, fz, 1.0f);
            ACC_MVP.transform(p);
            if (p.w() > 1.0e-4f) {
                float sx = (p.x() / p.w() * 0.5f + 0.5f) * ACC_W;
                float sy = (p.y() / p.w() * 0.5f + 0.5f) * ACC_H;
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

        /** Writes {@code count} [x,y,z,u,v] vertices of {@code d} from {@code offset} in one go through Embeddium's
         *  bulk writer: each still grows the boxes, and takes the forced color and key. Returns how many went in, 0
         *  without Embeddium; the caller writes the rest a vertex at a time.
         *
         *  <p>A vertex written the vanilla way is six element calls and an endVertex, and with Oculus installed Iris
         *  hooks every element step. A glowing backpack in a slot is thousands of vertices, and its silhouette was 82%
         *  of the render thread with glints and glow on (JFR). The silhouette shader reads position, uv and color only,
         *  so overlay, light and normal are the constants the per-vertex path writes too. */
        int push(float[] d, int offset, int count) {
            // the ints below are laid out as vanilla's byte writes land on a little-endian machine
            if (ByteOrder.nativeOrder() != ByteOrder.LITTLE_ENDIAN) return 0;
            Object writer = SodiumBridge.writer(delegate);
            if (writer == null) return 0;
            int color = (key & 255) << 24 | (b & 255) << 16 | (g & 255) << 8 | (r & 255);
            try (MemoryStack stack = MemoryStack.stackPush()) {
                long ptr = stack.nmalloc(PUSH_VERTICES * ENTITY_STRIDE);
                for (int first = 0; first < count; first += PUSH_VERTICES) {
                    int n = Math.min(PUSH_VERTICES, count - first);
                    for (int i = 0; i < n; i++) {
                        int k = offset + (first + i) * VERTEX_FLOATS;
                        long p = ptr + (long) i * ENTITY_STRIDE;
                        track(d[k], d[k + 1], d[k + 2]);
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
                    if (!SodiumBridge.push(writer, stack, ptr, n, DefaultVertexFormat.NEW_ENTITY)) return first;
                }
            }
            return count;
        }
        // Every glowing flat item's quads are replayed through here at the drain, and putBulkData would otherwise
        // take vanilla's path (see recordQuad): two arrays, a Vector3f and buffer views per quad and a Vector4f per
        // vertex. How much of that the JIT took away changed from build to build, and the GUI drain measured 263 KB
        // a frame for 90 icons in one run and 568 KB in the next. The silhouette shader reads position, uv and the
        // forced colour only, so the baked per-vertex light isn't applied.
        private static final Vector3f QUAD_NORMAL = new Vector3f();

        private void putQuad(PoseStack.Pose pose, BakedQuad quad, int light, int overlay) {
            int[] v = quad.getVertices();
            int stride = IQuadTransformer.STRIDE, posAt = IQuadTransformer.POSITION, uvAt = IQuadTransformer.UV0;
            Matrix4f m = pose.pose();
            Vec3i dir = quad.getDirection().getNormal();
            pose.normal().transform(dir.getX(), dir.getY(), dir.getZ(), QUAD_NORMAL);
            float nx = QUAD_NORMAL.x, ny = QUAD_NORMAL.y, nz = QUAD_NORMAL.z;
            for (int base = 0; base + stride <= v.length; base += stride) {
                m.transformPosition(Float.intBitsToFloat(v[base + posAt]), Float.intBitsToFloat(v[base + posAt + 1]),
                        Float.intBitsToFloat(v[base + posAt + 2]), QUAD_POS);
                vertex(QUAD_POS.x, QUAD_POS.y, QUAD_POS.z, 1.0f, 1.0f, 1.0f, 1.0f,
                        Float.intBitsToFloat(v[base + uvAt]), Float.intBitsToFloat(v[base + uvAt + 1]),
                        overlay, light, nx, ny, nz);
            }
        }

        @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float red, float green, float blue, int light, int overlay) { putQuad(pose, quad, light, overlay); }
        @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float red, float green, float blue, float alpha, int light, int overlay, boolean readExistingColor) { putQuad(pose, quad, light, overlay); }
        @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float[] brightness, float red, float green, float blue, int[] lights, int overlay, boolean mulColor) { putQuad(pose, quad, lights[0], overlay); }
        @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float[] brightness, float red, float green, float blue, float alpha, int[] lights, int overlay, boolean mulColor) { putQuad(pose, quad, lights[0], overlay); }

        @Override public VertexConsumer color(int red, int green, int blue, int alpha) { delegate.color(r, g, b, key); return this; }
        @Override public VertexConsumer uv(float u, float v) { delegate.uv(u, v); return this; }
        @Override public VertexConsumer overlayCoords(int u, int v) { delegate.overlayCoords(u, v); return this; }
        @Override public VertexConsumer uv2(int u, int v) { delegate.uv2(u, v); return this; }
        @Override public VertexConsumer normal(float nx, float ny, float nz) { delegate.normal(nx, ny, nz); return this; }
        @Override public void endVertex() { delegate.endVertex(); }
        @Override public void defaultColor(int red, int green, int blue, int alpha) { delegate.defaultColor(red, green, blue, alpha); }
        @Override public void unsetDefaultColor() { delegate.unsetDefaultColor(); }
    }

    // Every putBulkData overload ends in vanilla's float[] one, which on anything but a BufferBuilder (the only
    // consumer Embeddium speeds up) allocates two arrays, a Vector3f and buffer views per quad and a Vector4f per
    // vertex. A glow capture re-renders the whole item or model into a recorder that only keeps [x,y,z,u,v], so
    // the recorders read the quad themselves: for a glowing backpack that was about 40 KB a frame each.
    private static final Vector3f QUAD_POS = new Vector3f();

    static int quadFloats(BakedQuad quad) {
        return quad.getVertices().length / IQuadTransformer.STRIDE * VERTEX_FLOATS;
    }

    // dst needs quadFloats(quad) of room from at. Render thread only.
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

    // Each vertex of a re-rendered special item goes into a bucket for the texture its RenderType binds, so the
    // silhouette alpha-discards against that texture. A shape drawn through several layers is recorded more than
    // once, harmlessly.
    private static final CapturingBufferSource SPECIAL_CAPTURE = new CapturingBufferSource();

    // One is enough: each capture is queued before the next starts, and IN_OUTLINE keeps one from starting inside
    // another.
    public static CapturingBufferSource specialCapture() {
        SPECIAL_CAPTURE.reset();
        return SPECIAL_CAPTURE;
    }

    public static final class CapturingBufferSource implements MultiBufferSource {
        // One recorder per texture this capture drew through, so a vertex goes straight into its bucket: no map
        // lookup and no boxed count per vertex, which is what a shield or trident re-render emits every frame it
        // glows. An item draws through a texture or two, so a linear search over these beats a map.
        private ResourceLocation[] textures = new ResourceLocation[4];
        private RecordingConsumer[] recorders = new RecordingConsumer[4];
        private int used;

        // Recorders from earlier captures, to record into arrays already grown. The textures they were for don't
        // matter: TRIED keeping the recorders keyed by texture across captures, dropping them all past 8 textures,
        // but a GUI of troll weapons (one texture per variant, more than 8) then dropped and rebuilt them for every
        // icon, about 14 KB each a frame.
        private final ArrayDeque<RecordingConsumer> spare = new ArrayDeque<>();
        private static final int KEPT_RECORDERS = 8;

        void reset() {
            for (int i = 0; i < used; i++) {
                if (spare.size() < KEPT_RECORDERS) {
                    recorders[i].count = 0;
                    spare.push(recorders[i]);
                }
                recorders[i] = null;
                textures[i] = null;
            }
            used = 0;
        }

        // One key for the whole item, so its textures form one ring with no seam. anchor is for the GUI drain's
        // slot clamp only.
        public void queueGroups(int color, Matrix4f modelView, ItemDisplayContext ctx, float[] anchor) {
            int key = nextObjectKey();
            for (int i = 0; i < used; i++) {
                addItemModelJob(recorders[i].data, recorders[i].count, textures[i], modelView, color, ctx, key, anchor);
            }
        }

        @Override public VertexConsumer getBuffer(RenderType renderType) {
            ResourceLocation tex = resolveRenderTypeTexture(renderType);
            for (int i = 0; i < used; i++) if (tex.equals(textures[i])) return recorders[i];
            if (used == textures.length) {
                textures = Arrays.copyOf(textures, used * 2);
                recorders = Arrays.copyOf(recorders, used * 2);
            }
            RecordingConsumer r = spare.isEmpty() ? new RecordingConsumer() : spare.pop();
            textures[used] = tex;
            recorders[used++] = r;
            return r;
        }

        private static final class RecordingConsumer implements VertexConsumer {
            private float[] data = new float[1024];
            private int count;
            private float px, py, pz; // stash position until uv flushes the 5-tuple
            @Override public VertexConsumer vertex(double x, double y, double z) { px = (float) x; py = (float) y; pz = (float) z; return this; }
            @Override public VertexConsumer uv(float u, float v) {
                if (count + VERTEX_FLOATS > data.length) data = Arrays.copyOf(data, data.length * 2);
                data[count++] = px; data[count++] = py; data[count++] = pz; data[count++] = u; data[count++] = v;
                return this;
            }
            // Every putBulkData overload, so none falls through to vanilla's allocating one (see recordQuad).
            private void put(PoseStack.Pose pose, BakedQuad quad) {
                int n = quadFloats(quad);
                if (count + n > data.length) data = Arrays.copyOf(data, Math.max(data.length * 2, count + n));
                recordQuad(pose, quad, data, count);
                count += n;
            }
            @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float r, float g, float b, int light, int overlay) { put(pose, quad); }
            @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float r, float g, float b, float a, int light, int overlay, boolean readExistingColor) { put(pose, quad); }
            @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float[] brightness, float r, float g, float b, int[] lights, int overlay, boolean mulColor) { put(pose, quad); }
            @Override public void putBulkData(PoseStack.Pose pose, BakedQuad quad, float[] brightness, float r, float g, float b, float a, int[] lights, int overlay, boolean mulColor) { put(pose, quad); }
            @Override public VertexConsumer color(int r, int g, int b, int a) { return this; }
            @Override public VertexConsumer overlayCoords(int u, int v) { return this; }
            @Override public VertexConsumer uv2(int u, int v) { return this; }
            @Override public VertexConsumer normal(float nx, float ny, float nz) { return this; }
            @Override public void endVertex() {}
            @Override public void defaultColor(int r, int g, int b, int a) {}
            @Override public void unsetDefaultColor() {}
        }
    }
}
