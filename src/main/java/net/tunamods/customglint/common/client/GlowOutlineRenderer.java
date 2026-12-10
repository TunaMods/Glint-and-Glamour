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
import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.SimpleTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.server.packs.resources.Resource;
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

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;

import java.io.InputStream;
import java.nio.ByteBuffer;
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
import java.util.Optional;
import java.util.Set;

import javax.annotation.Nullable;

/**
 * Glowing objects' silhouettes go into an offscreen mask, then a composite draws a ring per object over the scene.
 * The silhouette pass discards fragments behind the scene's depth, so nothing rings through a wall.
 */
public final class GlowOutlineRenderer extends RenderStateShard {

    private static final Logger LOGGER = LogUtils.getLogger();

    private GlowOutlineRenderer() { super("", () -> {}, () -> {}); }

    // The mask key is (category << 5) | id: top 2 bits = category, low 5 = an id 1..31. Stamped into the
    // silhouette vertex-colour alpha so the composite keeps each object's ring separate and picks a
    // per-category thickness (see glow_composite.fsh THICKNESS[]). The id is chosen per drain (assignMaskIds).
    public static final int CAT_ENTITY = 0, CAT_ARMOR = 1, CAT_ITEM = 2, CAT_HELD_FP = 3;

    // Per-category ring thickness in texels. Must mirror glow_composite.fsh THICKNESS[]. Times an object's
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
            uTargetId, uGuiMode, uUseRowScan, uRingDepth;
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
            uRingDepth      = shader.getUniform("RingDepth");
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
        ALPHA_TABLES.clear();
        lastOpaqueTex = null;
        lastOpaqueTable = null;
    }

    // NEW_ENTITY so putBulkData writes naturally; the silhouette shader reads only Position/Color/UV0.
    // NO_CULL solid union, LEQUAL depth (front-most fragment wins), no blend; occlusion is done in-shader
    // against the scene depth (Sampler1, bound by the drain just before the flush). The shader
    // alpha-discards against the bound texture so the mask traces the real shape.
    private static RenderType buildSilhouetteRT(String name, ResourceLocation tex) {
        return buildSilhouetteRT(name, tex, VertexFormat.Mode.QUADS);
    }

    // mode has to match the captured stream: Epic Fight's triangle lists replayed through a QUADS buffer scramble.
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
            // A non-composite RT or a renamed field falls back to the white-fill hull.
        }
        return WHITE_TEXTURE;
    }

    private static final BufferBuilder MASK_BUILDER = new BufferBuilder(4096);
    private static final MultiBufferSource.BufferSource MASK_BUFFERS = MultiBufferSource.immediate(MASK_BUILDER);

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

    // {@code snap} is the per-object ring reach in framebuffer texels. snap=1.0 for world
    // (per-pixel dilation); for GUI icons it is the icon's ring reach so the composite dilates in icon-pixel
    // steps and the ring matches the pixel-art icon instead of a screen-pixel-smooth edge.
    // {@code thickness} = the widest category thickness among the box's silhouettes (world only, 0 in the
    // GUI, which derives its reach from snap). Times scale it bounds the ring, so it sets the pass radius.
    // {@code depth} is the GUI icon's NDC z, which the GUI composite depth-tests at (see compositeBegin);
    // GUI_NEAREST_DEPTH for an icon with no anchor, 0 in the world (no depth test there, the quad's old z).
    private record Box(int x, int y, int w, int h, float scale, int id, float dist, float snap,
                       int thickness, float depth) {}
    // Just inside the near plane: never occluded, and not on the clip boundary itself.
    private static final float GUI_NEAREST_DEPTH = -0.999f;
    private static final List<Box> itemBoxes = new ArrayList<>();

    // The world ring thins with distance as REF_DIST/dist, clamped to [MIN_SCALE, 1]. 4 blocks is about
    // arm's length, so a ring never grows past its full thickness on a nearby item; the 0.40 floor keeps a
    // distant ring from thinning below what a pixel can carry and dropping out entirely.
    private static final float REF_DIST = 4.0f;   // blocks
    private static final float MIN_SCALE = 0.40f;

    // GUI ring thickness as a fraction of an icon (1/16) pixel, matching the reference GUI outline THICKNESS.
    // The composite reach is this * the icon's on-screen pixel size, in framebuffer texels, so the ring reads
    // as a thin line about 1 px wide rather than a full blocky icon-pixel.
    private static final float GUI_RING_ITEM_PIXELS = 0.6f;

    private static void resetCamBox() {
        camBox[0] = camBox[1] = camBox[2] = Float.POSITIVE_INFINITY;
        camBox[3] = camBox[4] = camBox[5] = Float.NEGATIVE_INFINITY;
        screenBox[0] = screenBox[1] = Float.POSITIVE_INFINITY;
        screenBox[2] = screenBox[3] = Float.NEGATIVE_INFINITY;
    }

    private static void beginAccumulation(int width, int height, Matrix4f modelView, Matrix4f proj) {
        Matrix4f m = ACC_MVP.set(proj).mul(modelView);
        MX0 = m.m00(); MX1 = m.m10(); MX2 = m.m20(); MX3 = m.m30();
        MY0 = m.m01(); MY1 = m.m11(); MY2 = m.m21(); MY3 = m.m31();
        MW0 = m.m03(); MW1 = m.m13(); MW2 = m.m23(); MW3 = m.m33();
        ACC_W = width;
        ACC_H = height;
    }

    // ACC_MVP's x, y and w rows, for track's per-vertex projection. It ran Matrix4f.transform(Vector4f), JOML's
    // generic multiply through the Matrix4fc interface, all four rows: on 1.21.1, 676 of 1565 render-thread CPU
    // samples across nine world glow recordings, and a world drain whose time doubled between runs with the same work
    // as the JIT treated that path differently. Plain arithmetic on these is the same projection without the generic
    // path or the z row.
    private static float MX0, MX1, MX2, MX3, MY0, MY1, MY2, MY3, MW0, MW1, MW2, MW3;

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

    // {@code anchor} = the GUI-space slot centre + size (the {@code cg_guiAnchor} tuple); null for
    // world / first-person jobs (they scissor by silhouette bounds, not a slot).
    private record ItemJob(List<BakedQuad> quads, PoseStack.Pose pose, Matrix4f modelView,
                           int color, int category, float[] anchor, int[] scissor, int key) {}

    // Camera-relative [x,y,z,u,v] per vertex, traced against tex. data is the frame's vertex arena as it stood when the
    // job was queued, offset where this job's vertices start in it. bounds is their box (see trackBounds). triangles
    // replays through a TRIANGLES-mode type (Epic Fight's triangle lists).
    private record ModelJob(float[] data, int offset, int len, float[] bounds, ResourceLocation tex, Matrix4f modelView,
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
        // an item a figure in a screen holds: with the figure, in the GUI drain
        if (figureInGui()) guiJobs.add(new ItemJob(quads, pose, null, color, CAT_ENTITY, null, captureScissor(), nextObjectKey()));
        else worldJobs.add(new ItemJob(quads, pose, modelView, color, CAT_ITEM, null, null, nextObjectKey()));
    }

    // A capture outside the level render and the hand pass: a figure drawn in a screen (the inventory's player, a
    // mob in the guide or the profiler). Its vertices are in GUI space under the pose the screen drew it with, like a
    // GUI icon's, so it goes to the GUI drain, which composites under the live GUI matrices. Its category stays
    // CAT_ENTITY or CAT_ARMOR, which tells the drain to size the ring as a figure's (computeGuiBox). Queued as a world
    // job it waited for a drain already past and was dropped at the next frame start: no figure in a screen glowed.
    static boolean figureInGui() {
        return !CustomGlintRenderer.isRenderingWorld() && !isFpHand();
    }

    // A model silhouette into the world queue, or the GUI one for a figure in a screen (figureInGui). Dropped in the hand
    // pass outside the level render (First Person Model's body), which no drain replays under the matrices it was
    // drawn with.
    private static void addModelOutline(int offset, int len, ResourceLocation tex, Matrix4f modelView, int color,
                                        int key, int category, boolean triangles) {
        boolean world = CustomGlintRenderer.isRenderingWorld();
        if (!world && isFpHand()) return;
        (world ? modelWorldJobs : modelGuiJobs).add(new ModelJob(arena, offset, len, stashedBounds, tex, modelView, color,
                key, category, null, world ? null : captureScissor(), triangles));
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
        int offset = cullAndStash(data, len, tex, 4);
        if (offset < 0) return;
        len = stashedLen;
        boolean gui = ctx == ItemDisplayContext.GUI;
        boolean fp = !gui && (isFpHand()
                || ctx == ItemDisplayContext.FIRST_PERSON_LEFT_HAND
                || ctx == ItemDisplayContext.FIRST_PERSON_RIGHT_HAND);
        // an item a figure in a screen holds: with the figure, in the GUI drain
        boolean figure = !gui && !fp && figureInGui();
        ModelJob job = new ModelJob(arena, offset, len, stashedBounds, tex, modelView, color, key,
                fp ? CAT_HELD_FP : figure ? CAT_ENTITY : CAT_ITEM,
                gui ? anchor : null, gui || figure ? captureScissor() : null, false);
        if (gui || figure) modelGuiJobs.add(job);
        else if (fp) { snapshotHeldFpProjection(); modelFpJobs.add(job); }
        else modelWorldJobs.add(job);
    }

    // data is camera-relative [x,y,z,u,v] per vertex in QUADS order. key comes from glowKeyFor, so a figure's body,
    // surface layers and armor form one ring.
    public static void queueModelOutline(float[] data, int len, ResourceLocation tex, Matrix4f modelView,
                                         int color, int key, int category) {
        if (CustomGlintRenderer.isInShadowPass()) return;
        key = ownKey(key);
        int offset = cullAndStash(data, len, tex, 4);
        if (offset < 0) return;
        addModelOutline(offset, stashedLen, tex, modelView, color, key, category, false);
    }

    public static void queueModelOutlineTriangles(float[] data, int len, ResourceLocation tex, Matrix4f modelView,
                                                  int color, int key, int category) {
        if (CustomGlintRenderer.isInShadowPass()) return;
        key = ownKey(key);
        int verts = len / VERTEX_FLOATS;
        verts -= verts % 3; // TRIANGLES: whole primitives only
        int offset = cullAndStash(data, verts * VERTEX_FLOATS, tex, 3);
        if (offset < 0) return;
        addModelOutline(offset, stashedLen, tex, modelView, color, key, category, true);
    }

    // What cullAndStash kept, in floats. Render thread only.
    private static int stashedLen;

    // data's primitives that can reach the mask (cullTransparent), copied into the arena. Returns where they start
    // there, with their length in stashedLen, or -1 when nothing is left to draw.
    private static int cullAndStash(float[] data, int len, @Nullable ResourceLocation tex, int vertsPerPrim) {
        if (len < vertsPerPrim * VERTEX_FLOATS || tex == null) return -1;
        int kept = cullTransparent(data, len, tex, vertsPerPrim);
        if (kept >= 0) { data = cullScratch; len = kept; }
        if (len == 0) return -1;
        len -= len % VERTEX_FLOATS;
        stashedLen = len;
        return stash(data, len);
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
    // Leaves the vertices' bounds in stashedBounds.
    private static int stash(float[] data, int len) {
        if (arenaUsed + len > arena.length) {
            arena = new float[Math.max(arena.length * 2, len * 2)];
            arenaUsed = 0;
        }
        int offset = arenaUsed;
        float[] to = arena;
        float minX = Float.POSITIVE_INFINITY, minY = minX, minZ = minX, maxX = Float.NEGATIVE_INFINITY, maxY = maxX, maxZ = maxX;
        for (int i = 0, o = offset; i + VERTEX_FLOATS <= len; i += VERTEX_FLOATS, o += VERTEX_FLOATS) {
            float x = data[i], y = data[i + 1], z = data[i + 2], u = data[i + 3], v = data[i + 4];
            // one test a vertex: the sum is finite only when all five are
            if (!Float.isFinite(x + y + z + u + v)) return -1;
            to[o] = x; to[o + 1] = y; to[o + 2] = z; to[o + 3] = u; to[o + 4] = v;
            if (x < minX) minX = x;
            if (y < minY) minY = y;
            if (z < minZ) minZ = z;
            if (x > maxX) maxX = x;
            if (y > maxY) maxY = y;
            if (z > maxZ) maxZ = z;
        }
        stashedBounds = new float[] { minX, minY, minZ, maxX, maxY, maxZ };
        arenaUsed = offset + len;
        GlintProfiler.count(GlintProfiler.Stat.GLOW_JOB);
        return offset;
    }

    // The bounds of the vertices stash last copied: min x, y, z, then max. A new array each time, kept by the job.
    private static float[] stashedBounds;

    // The object's boxes from a model job's bounds, for a drain under the matrices beginAccumulation set: true when all
    // eight corners are in front of the camera, where the corners' screen box holds every vertex's (always, in the
    // GUI). The drain then projects eight points a job where it projected every vertex: a screen of 90 glowing
    // backpacks spent 131 of 208 drain samples doing that (JFR, 2026-12-10). False for a box that crosses the camera
    // plane, whose corners say nothing about where its visible vertices land; that job is tracked per vertex.
    private static boolean trackBounds(float[] b) {
        for (int c = 0; c < 8; c++) {
            float x = b[(c & 1) == 0 ? 0 : 3], y = b[(c & 2) == 0 ? 1 : 4], z = b[(c & 4) == 0 ? 2 : 5];
            if (MW0 * x + MW1 * y + MW2 * z + MW3 <= 1.0e-4f) return false;
        }
        for (int c = 0; c < 8; c++) {
            SilhouetteConsumer.track(b[(c & 1) == 0 ? 0 : 3], b[(c & 2) == 0 ? 1 : 4], b[(c & 4) == 0 ? 2 : 5]);
        }
        return true;
    }

    // A model silhouette is a whole posed model traced against one texture, and every primitive whose texture area is
    // transparent is discarded by the silhouette shader after being projected, pushed and rasterized: a skin's
    // outer layer, a mob's overlay, any model texture with unused areas. Dropping those primitives when the job is
    // queued leaves the drain only what can reach the mask. On 1.21.1, where Ice and Fire CE draws the whole dragon
    // model once per armor part, it cut each part's replay to about its own quarter.
    //
    // The opaque texels of a resource-backed texture, per tile, as a summed-area table, so a primitive's UV box is
    // four reads. Opaque means what glow_silhouette.fsh keeps: alpha >= 0.05.
    private static final class AlphaTable {
        private static final int MAX_CELLS = 256;  // per axis: big textures go to tiles of several texels
        private static final int MIN_ALPHA = 13;   // ceil(0.05 * 255)
        final int width, height, tile, cols, rows;
        final int[] sums; // (cols + 1) * (rows + 1)

        AlphaTable(NativeImage image) {
            width = image.getWidth();
            height = image.getHeight();
            tile = Math.max(1, (Math.max(width, height) + MAX_CELLS - 1) / MAX_CELLS);
            cols = (width + tile - 1) / tile;
            rows = (height + tile - 1) / tile;
            boolean[] opaque = new boolean[cols * rows];
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    if ((image.getPixelRGBA(x, y) >>> 24) >= MIN_ALPHA) opaque[(y / tile) * cols + x / tile] = true;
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
            int x0 = clampTexel((int) (u0 * width) - 1, width) / tile;
            int x1 = clampTexel((int) (u1 * width) + 1, width) / tile;
            int y0 = clampTexel((int) (v0 * height) - 1, height) / tile;
            int y1 = clampTexel((int) (v1 * height) + 1, height) / tile;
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

    private static float[] cullScratch = new float[4096];

    // data's whole primitives (vertsPerPrim vertices of [x,y,z,u,v]) that can put a pixel in the mask, copied into
    // cullScratch; returns how many floats that is. Returns -1, copying nothing, when tex has no table.
    private static int cullTransparent(float[] data, int len, ResourceLocation tex, int vertsPerPrim) {
        AlphaTable table = alphaTable(tex);
        if (table == null) return -1;
        int primFloats = vertsPerPrim * VERTEX_FLOATS;
        if (cullScratch.length < len) cullScratch = new float[Math.max(len, cullScratch.length * 2)];
        int kept = 0;
        for (int p = 0; p + primFloats <= len; p += primFloats) {
            float u0 = Float.POSITIVE_INFINITY, v0 = Float.POSITIVE_INFINITY;
            float u1 = Float.NEGATIVE_INFINITY, v1 = Float.NEGATIVE_INFINITY;
            for (int i = p + 3; i < p + primFloats; i += VERTEX_FLOATS) {
                float u = data[i], v = data[i + 1];
                if (u < u0) u0 = u;
                if (u > u1) u1 = u;
                if (v < v0) v0 = v;
                if (v > v1) v1 = v;
            }
            if (!table.anyOpaque(u0, v0, u1, v1)) continue;
            System.arraycopy(data, p, cullScratch, kept, primFloats);
            kept += primFloats;
        }
        GlintProfiler.add(GlintProfiler.Stat.GLOW_CULLED, (len - kept) / primFloats);
        return kept;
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

    // Capture the projection a first-person held item is drawn under: the live one, read inside the hand pass.
    //
    // TRIED: preferring the shader mod's captured gbuffer projection here when a pack is active, on the
    // theory that the pack rasterizes the hand under its own matrix rather than the vanilla hand-FOV one the
    // RenderSystem still holds. It is wrong. Once the mask is drawn through the same matrix the boxes are
    // measured with, that choice puts the entire ring visibly down-left of the item under Bliss, while the live
    // matrix lands it on the item. The hand rasterizes under the live projection; keep reading it.
    public static void snapshotHeldFpProjection() {
        HELD_FP_PROJ.set(RenderSystem.getProjectionMatrix());
        heldFpProjValid = true;
    }

    public static void drainHeldFp() { guarded("drainHeldFp", GlowOutlineRenderer::drainHeldFpUnguarded); }

    private static void drainHeldFpUnguarded() {
        drain(heldFpJobs, modelFpJobs, heldFpProjValid ? HELD_FP_PROJ : RenderSystem.getProjectionMatrix(), false);
        heldFpProjValid = false;
    }

    // Taken at AFTER_WEATHER for the pack drain at renderLevel RETURN, when the live projection is already GUI ortho.
    private static final Matrix4f WORLD_PROJ = new Matrix4f();
    private static boolean worldProjValid = false;

    public static void snapshotWorldProjection() {
        WORLD_PROJ.set(RenderSystem.getProjectionMatrix());
        worldProjValid = true;
    }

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
            beginAccumulation(main.width, main.height, RenderSystem.getModelViewMatrix(), RenderSystem.getProjectionMatrix());

            // Cleared per drain, so a later context (dragged item, tooltip) can't pick up a silhouette the slot
            // pass already composited.
            RenderSystem.depthMask(true);
            RenderSystem.colorMask(true, true, true, true);
            maskTarget.clear(Minecraft.ON_OSX);
            maskTarget.bindWrite(true);
            RenderSystem.setShaderTexture(1, 0);
            itemBoxes.clear();
            sortForBatching(modelGuiJobs);
            assignMaskIds(guiJobs, modelGuiJobs, main, null);

            VertexConsumer base = MASK_BUFFERS.getBuffer(silhouetteRT());
            for (int i = 0; i < guiJobs.size(); i++) {
                ItemJob job = guiJobs.get(i);
                int id = emitItemJob(base, job);
                addBox(boxesMeasured ? withId(measuredItemBoxes[i], id)
                        : clipToScissor(computeGuiBox(main.width, main.height, id, false, job.anchor, job.category != CAT_ITEM), job.scissor()));
            }
            for (int i = 0; i < modelGuiJobs.size(); i++) {
                ModelJob job = modelGuiJobs.get(i);
                int id = emitModelJob(job);
                addBox(boxesMeasured ? withId(measuredModelBoxes[i], id)
                        : clipToScissor(computeGuiBox(main.width, main.height, id, true, job.anchor, job.category != CAT_ITEM), job.scissor()));
            }
            MASK_BUFFERS.endBatch();
            RenderSystem.setShaderTexture(1, 0);

            if (!itemBoxes.isEmpty()) {
                // Each icon carries its own ring reach in framebuffer texels (box.snap). Each pass scans only that
                // reach: SearchRadius = ceil(reach), ThicknessScale = reach / SearchRadius, so a small slot icon
                // doesn't pay for the wand preview's much wider kernel.
                compositeBegin(main, maskTarget, false, true, 0.0f, 0.0f);
                int[] radii = passRadii(itemBoxes.size());
                float[] thickness = passThickness(itemBoxes.size());
                for (int i = 0; i < itemBoxes.size(); i++) {
                    Box box = itemBoxes.get(i);
                    radii[i] = Math.max(1, (int) Math.ceil(box.snap));
                    thickness[i] = box.snap / radii[i];
                }
                compositeAll(itemBoxes, radii, thickness);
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

    // Blend and depth-test enable flags captured at drain entry, restored in bindMainAndResetState. The glow
    // drain runs both in the world phase (blend off, depth on) and the GUI phase (blend on, depth-test off);
    // it must hand back exactly what it found. Forcing world defaults inside the GUI phase left
    // EnhancedVisuals' fullscreen overlay pass drawing unblended, which painted the whole screen black.
    private static boolean savedBlend, savedDepthTest;
    // BlendMode.lastApplied is not GL state, but later code depends on it. Both glow shaders declare no blend,
    // so they parse as OPAQUE and leave lastApplied opaque, which makes the next blended shader re-set its own
    // blend function over whatever its caller set. Citadel's post-effect blit (Alex's Caves) relies on that not
    // happening; see GLINT_SHADER_SHARD in CustomGlintRenderer for the black-screen case.
    private static BlendMode savedBlendMode;

    private static void snapshotAmbientState() {
        savedBlend = GL11.glIsEnabled(GL11.GL_BLEND);
        savedDepthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        savedBlendMode = BlendMode.lastApplied;
    }

    // Rebinds the main target and hands back the GL state the surrounding phase expects, from every drain's
    // finally, so a mid-drain throw or leftover composite state can't send the rest of the frame into the mask
    // (a black screen). The GUI/HUD phase always runs blend on, depth-test off, so guiPhase restores
    // that outright rather than a snapshot, which can be a transient mid-HUD state: handing EnhancedVisuals'
    // post-HUD overlay pass blend off made it paint the whole screen black. The world/held drains restore what
    // they found.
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

    // proj differs per call site (world FOV, hand FOV): each is what its jobs were drawn under.
    private static void drain(List<ItemJob> jobs, List<ModelJob> models, Matrix4f proj) {
        drain(jobs, models, proj, true);
    }

    // sceneOcclusion false leaves the scene depth unbound, for the first-person item: under a pack its own depth
    // sits in that buffer and would hide its ring. World items keep occlusion, so nothing rings through a wall.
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

    // Leaves the mask bound for writing. Every job replays under the modelview it was drawn with, not the live one,
    // which differs on 1.20.1 and offsets the ring.
    private static void accumulate(List<ItemJob> jobs, List<ModelJob> models, RenderTarget main, Matrix4f proj,
                                   boolean sceneOcclusion) {
        // Force write masks on before clearing: glClear honours the live GL write masks, and the world
        // phase (AFTER_WEATHER) leaves depthMask=false; without this the mask's depth clear is a silent
        // no-op, the silhouette's LEQUAL test then drops every fragment and nothing rings.
        RenderSystem.depthMask(true);
        RenderSystem.colorMask(true, true, true, true);
        maskTarget.clear(Minecraft.ON_OSX);
        maskTarget.bindWrite(true);
        // Main depth on unit 1, so silhouettes behind the scene are discarded. Safe: this writes the mask.
        RenderSystem.setShaderTexture(1, sceneOcclusion ? main.getDepthTextureId() : 0);
        if (uSilBiasScale != null) uSilBiasScale.set(0.0f);
        itemBoxes.clear();
        sortForBatching(models);
        assignMaskIds(jobs, models, main, proj);

        // One emit pass per distinct captured modelview, all into the same already-cleared mask, so the
        // composite below still sees every object in one image and runs once.
        for (Matrix4f modelView : distinctModelViews(jobs, models)) {
            accumulateUnder(modelView, jobs, models, main, proj);
        }

        RenderSystem.setShaderTexture(1, 0); // don't leave the resize-volatile main depth bound
    }

    // The distinct captured modelviews across jobs+models, in queue order. Normally one: a
    // render pass draws everything under a single RS modelview, and each job stored a copy of it.
    //
    // Picking an item up is the exception, and it is why this can't just read jobs.get(0). Vanilla
    // spawns an ItemPickupParticle (3 ticks) that re-renders a copy of the item entity from inside the
    // particle pass. ParticleEngine.render pushes the camera rotation onto the RS modelview stack for
    // that pass, so that one item's silhouette is captured under a camera-rotated modelview, while every
    // entity / armor silhouette from the earlier entity pass was captured under the plain one. Replaying the
    // whole drain under either matrix double-transforms the other group and throws its rings across the screen
    // as ghosts for the particle's lifetime.
    private static List<Matrix4f> distinctModelViews(List<ItemJob> jobs, List<ModelJob> models) {
        List<Matrix4f> views = new ArrayList<>(1);
        for (ItemJob j : jobs) addDistinctView(views, j.modelView);
        for (ModelJob j : models) addDistinctView(views, j.modelView);
        return views;
    }

    // Exact equality is right: within one pass every job copied the same live modelview, so a group's matrices are
    // bit-identical.
    private static void addDistinctView(List<Matrix4f> views, Matrix4f m) {
        if (m == null) return;
        for (Matrix4f v : views) if (v.equals(m)) return;
        views.add(m);
    }

    private static void accumulateUnder(Matrix4f modelView, List<ItemJob> jobs, List<ModelJob> models,
                                        RenderTarget main, Matrix4f proj) {
        beginAccumulation(main.width, main.height, modelView, proj);

        // Force both captured matrices onto the RS state for the mask draw. The silhouette RT's shader reads
        // ModelViewMat and ProjMat off RenderSystem at the endBatch draw, and the screen boxes below are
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
        for (int i = 0; i < jobs.size(); i++) {
            ItemJob job = jobs.get(i);
            if (!modelView.equals(job.modelView)) continue;
            int id = emitItemJob(base, job);
            addBox(boxesMeasured ? withId(measuredItemBoxes[i], id) : worldBox(main, job.category, id));
        }
        for (int i = 0; i < models.size(); i++) {
            ModelJob job = models.get(i);
            if (!modelView.equals(job.modelView)) continue;
            int id = emitModelJob(job);
            addBox(boxesMeasured ? withId(measuredModelBoxes[i], id) : worldBox(main, job.category, id));
        }
        // Flush before restoring the matrices: the buffered vertices only draw at endBatch, and that draw reads
        // the live matrices. Anything still buffered would draw under the next group's.
        MASK_BUFFERS.endBatch();

        RenderSystem.setProjectionMatrix(prevProj, prevSorting);
        rsStack.popPose();
        RenderSystem.applyModelViewMatrix();
    }

    // Orders model jobs so the ones that draw through the same silhouette RenderType (mode, then texture) sit together.
    // The mask source ends its batch whenever the type changes, and jobs arrive figure by figure (a knight's four
    // armor textures, then the next knight's), so twelve knights in one armor set drew 48 batches, each its own
    // vertex upload and draw call, where four would do; on 1.21.1 the drain's GPU time followed the job count (12
    // jobs 0.48 ms, 48 jobs about 1.15, 144 about 1.9). Each job keeps its own key, colour and screen box, the mask is
    // depth-tested LEQUAL so the order doesn't pick which silhouette wins, and the composite orders its passes from
    // the boxes. Only neighbours count, so jobs are counted into groups in the order each texture first shows up and
    // placed in one pass, stable within a group. An insertion sort compares ResourceLocations about n*n/4 times for
    // jobs that arrive interleaved: on 1.21.1, 7 of 123 render-thread samples in a scene of 144 jobs (JFR).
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

    // Padded for the ring this object can draw (ringRadius), not the widest category in the drain. null when off
    // screen.
    @Nullable
    private static Box worldBox(RenderTarget main, int category, int id) {
        float d = computeDist();
        float scale = computeScale(d);
        int[] box = SCISSOR_SCRATCH;
        if (!computeScissor(main.width, main.height, ringRadius(CAT_THICKNESS[category], scale), box)) return null;
        return new Box(box[0], box[1], box[2], box[3], scale, id, d, 1.0f, CAT_THICKNESS[category], 0.0f);
    }

    // The composite rings a source out to r = THICKNESS * ThicknessScale, so ceil(r) texels covers every tap.
    private static int ringRadius(int thickness, float scale) {
        return Math.max(1, (int) Math.ceil(thickness * scale));
    }

    // A flat item's silhouette into base (the block-atlas mask type) under its drain id, which it returns. Starts a
    // new screen box, unless assignMaskIds already measured this drain's.
    private static int emitItemJob(VertexConsumer base, ItemJob job) {
        resetCamBox();
        int id = maskIdOf(job.key);
        emitItem(SILHOUETTE.set(base, job.color, (job.category << 5) | id).tracking(!boxesMeasured), job);
        return id;
    }

    // A model silhouette into the mask type bound to its own texture; the immediate buffer flushes the previous
    // batch whenever that type changes. Returns its drain id. Starts a new screen box, as emitItemJob does.
    private static int emitModelJob(ModelJob job) {
        resetCamBox();
        int id = maskIdOf(job.key);
        VertexConsumer tc = MASK_BUFFERS.getBuffer(
                job.triangles ? silhouetteTexTriangleRT(job.tex) : silhouetteTexRT(job.tex));
        boolean tracked = boxesMeasured || trackBounds(job.bounds);
        emitModel(SILHOUETTE.set(tc, job.color, (job.category << 5) | id).tracking(!tracked), job);
        return id;
    }

    private static void addBox(@Nullable Box box) {
        if (box != null) itemBoxes.add(box);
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
            // white, no light: SilhouetteConsumer forces the glow colour and key, and the shader reads no light
            sc.vertex(d[i], d[i + 1], d[i + 2], 1.0f, 1.0f, 1.0f, 1.0f, d[i + 3], d[i + 4],
                    OverlayTexture.NO_OVERLAY, 0, 0.0f, 1.0f, 0.0f);
        }
    }

    // One pass per id, far to near, each occluded where a nearer silhouette covers it. Rebinds main even with
    // nothing on screen, so the mask doesn't stay bound.
    private static void composite(RenderTarget main, List<Box> boxes, float projA, float projB) {
        if (boxes.isEmpty()) { main.bindWrite(true); return; }
        groupById(boxes);
        boxes.sort((a, b) -> Float.compare(b.dist, a.dist));
        compositeBegin(main, maskTarget, true, false, projA, projB);
        int[] radii = passRadii(boxes.size());
        float[] thickness = passThickness(boxes.size());
        for (int i = 0; i < boxes.size(); i++) {
            Box box = boxes.get(i);
            radii[i] = ringRadius(box.thickness, box.scale);
            thickness[i] = box.scale;
        }
        compositeAll(boxes, radii, thickness);
        compositeEnd();
    }

    // ringOcclusion is off for the GUI, whose orthographic depth means nothing. guiMode: square reach of
    // ThicknessScale * SearchRadius texels and no opening guard, to match the pixel-art icon.
    private static void compositeBegin(RenderTarget main, TextureTarget maskSrc,
                                       boolean ringOcclusion, boolean guiMode, float projA, float projB) {
        // Before main is bound, because creating a target ends by binding framebuffer 0.
        if (rowScanShader != null) ensureRowTarget(main.width, main.height);
        compositeMain = main;
        savedUnit2 = RenderSystem.getShaderTexture(2);
        main.bindWrite(true);
        // The GUI ring depth-tests at its icon's z (Box.depth), so anything the GUI drew in front of the icon keeps
        // it off: the stack count (200 nearer), which vanilla draws before every GUI drain. Vanilla clears depth
        // before the HUD and again before the screen.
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
        RenderSystem.setShaderTexture(0, maskSrc.getColorTextureId());
        // Mask depth on unit 1 for ring occlusion. Off in the GUI: under its orthographic projection the linearised
        // depth would reject every ring pixel.
        RenderSystem.setShaderTexture(1, ringOcclusion ? maskSrc.getDepthTextureId() : 0);
        if (uProjA != null) uProjA.set(projA);
        if (uProjB != null) uProjB.set(projB);
        if (uGuiMode != null) uGuiMode.set(guiMode ? 1 : 0);
    }

    // rowScan when compositeAll scanned its box.
    private static void compositePass(Box box, float thicknessScale, int targetId, int searchRadius, boolean rowScan) {
        GlintProfiler.count(GlintProfiler.Stat.GLOW_COMPOSITE_PASS);
        if (rowScan) GlintProfiler.count(GlintProfiler.Stat.GLOW_ROW_SCAN);
        RenderSystem.enableScissor(box.x, box.y, box.w, box.h);
        if (uSearchRadius != null) uSearchRadius.set(searchRadius);
        if (uThicknessScale != null) uThicknessScale.set(thicknessScale);
        if (uTargetId != null) uTargetId.set(targetId);
        if (uUseRowScan != null) uUseRowScan.set(rowScan ? 1 : 0);
        if (uRingDepth != null) uRingDepth.set(box.depth);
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

    // Every composite pass of a drain, boxes in their draw order, radii[i] and thickness[i] each pass's search radius
    // and ThicknessScale. Between compositeBegin and compositeEnd. Each scan covers the rows the composite's kernel
    // reaches above and below its box too, and leaves Sampler0 (the mask) where compositeBegin bound it.
    //
    // Scanned pass by pass, the row target was written by a pass's scan, read by its composite, then written again
    // by the next pass's scan: each scan had to finish before its composite and each composite before the next
    // scan, so the passes ran one at a time, about 20-50 us each whatever their area (on 1.21.1, 24 dropped backpacks
    // 0.54 ms of GPU, 12 elytra 0.50). One shared any-id scan for the whole drain removed that (backpacks 0.19, elytra
    // 0.34) but lost the per-id early-out wherever boxes crowd: a pixel next to another object's silhouette ran the
    // full kernel for nothing (24 mobs and 48 items 1.60 to 1.73 ms, six dragons 1.64 to 2.23).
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

    // GL bottom-left pixels, written into out as x, y, w, h. False when nothing projected in front of the camera.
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
     *  the ring thickness and the slot clamp are sized off that real on-screen icon, not the silhouette
     *  footprint (which a 3D BEWLR overflows). Returns null when nothing accumulated / off-screen. */
    // figure: an entity drawn in a screen (see figureInGui), with no slot to size or clamp its ring by.
    private static Box computeGuiBox(int width, int height, int id, boolean is3d, float[] anchor, boolean figure) {
        if (screenBox[0] > screenBox[2]) return null;
        float minX = screenBox[0], minY = screenBox[1], maxX = screenBox[2], maxY = screenBox[3];
        float guiScale = (float) Minecraft.getInstance().getWindow().getGuiScale();

        // Icon centre (framebuffer px) + nominal half-size (framebuffer px), from the projected anchor.
        // Fall back to the silhouette box if the anchor is missing or projects behind the near plane.
        float cx = (minX + maxX) * 0.5f, cy = (minY + maxY) * 0.5f;
        float halfFb = Math.max((maxX - minX), (maxY - minY)) * 0.5f;
        float depth = GUI_NEAREST_DEPTH;
        if (anchor != null && anchor.length > 3) {
            halfFb = anchor[3] * guiScale; // GUI px to framebuffer px (GUI ortho scales by guiScale)
            Vector4f p = SCRATCH_V.set(anchor[0], anchor[1], anchor[2], 1.0f);
            ACC_MVP.transform(p);
            if (p.w() > 1.0e-4f) {
                cx = (p.x() / p.w() * 0.5f + 0.5f) * ACC_W;
                cy = (p.y() / p.w() * 0.5f + 0.5f) * ACC_H;
                depth = Math.max(GUI_NEAREST_DEPTH, Math.min(1.0f, p.z() / p.w()));
            }
        }

        // Ring thickness scales with one texture pixel of the item, not a fixed 1/16: the icon is (2*halfFb)
        // framebuffer texels wide spanning texRes texture pixels, so a texture pixel is (2*halfFb / texRes)
        // texels. Keeps the ring the same relative width on a 16x16 icon and a 32/64 high-res item (which
        // otherwise rings 2x/4x too thick). Floored at 1 texel so a high-res ring at a small gui scale stays
        // visible rather than rounding away.
        // A figure has no item texture to measure: its ring is the width a slot icon's is at this GUI scale (a 16 px
        // icon spans 16 GUI px, so one of its pixels is guiScale framebuffer texels).
        float texRes = anchor != null && anchor.length > 4 ? anchor[4] : 16.0f;
        float pxPerTexPx = figure ? guiScale : Math.max(2.0f * halfFb / texRes, 1.0f);
        float reach = Math.max(1.0f, Math.round(GUI_RING_ITEM_PIXELS * pxPerTexPx));

        // 3D BEWLR icons and figures get a small outward pad so the ring wraps them; flat sprites trace their own
        // edge (pad 0). The slot clamp below keeps the padded ring inside the icon.
        int pad = is3d || figure ? (int) Math.ceil(reach) : 0;
        int x0 = Math.max(0,      (int) Math.floor(minX) - pad);
        int y0 = Math.max(0,      (int) Math.floor(minY) - pad);
        int x1 = Math.min(width,  (int) Math.ceil(maxX)  + pad);
        int y1 = Math.min(height, (int) Math.ceil(maxY)  + pad);
        if (figure) {
            if (x1 <= x0 || y1 <= y0) return null;
            return new Box(x0, y0, x1 - x0, y1 - y0, 1.0f, id, 0.0f, reach, 0, depth);
        }

        // Clamp the ring to the icon's nominal square (centred on the true anchor). A 3D BEWLR whose model
        // projects past its slot can't ring outside the icon; in the big wand preview the nominal square is the
        // 5x recess, so the ring still wraps the whole item. No-op for a flat sprite that already fills its slot.
        x0 = Math.max(x0, (int) Math.floor(cx - halfFb));
        y0 = Math.max(y0, (int) Math.floor(cy - halfFb));
        x1 = Math.min(x1, (int) Math.ceil(cx + halfFb));
        y1 = Math.min(y1, (int) Math.ceil(cy + halfFb));
        if (x1 <= x0 || y1 <= y0) return null;
        return new Box(x0, y0, x1 - x0, y1 - y0, 1.0f, id, 0.0f, reach, 0, depth);
    }

    @Nullable
    private static Box intersectBox(Box b, int[] s) {
        int x0 = Math.max(b.x, s[0]);
        int y0 = Math.max(b.y, s[1]);
        int x1 = Math.min(b.x + b.w, s[0] + s[2]);
        int y1 = Math.min(b.y + b.h, s[1] + s[3]);
        if (x1 <= x0 || y1 <= y0) return null;
        return new Box(x0, y0, x1 - x0, y1 - y0, b.scale, b.id, b.dist, b.snap, b.thickness, b.depth);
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

    // Past 31 objects assignMaskIds walks every job's vertices to measure its box before any is written. Those boxes
    // are kept, by the job's place in its list, and the write that follows takes them and skips the measuring: both
    // passes tracking cost a drain of 72 objects about a quarter of its time (JFR, 2026-12-10). Good for the drain
    // that set boxesMeasured, whose lists must not be reordered between the two.
    private static boolean boxesMeasured;
    private static Box[] measuredItemBoxes = new Box[32], measuredModelBoxes = new Box[32];

    @Nullable
    private static Box withId(@Nullable Box b, int id) {
        return b == null ? null : new Box(b.x, b.y, b.w, b.h, b.scale, id, b.dist, b.snap, b.thickness, b.depth);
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
        boxesMeasured = false;
        if (count <= 31) {
            for (int i = 0; i < count; i++) maskIdByKey[drainKeys[i]] = i + 1;
            return;
        }

        if (objectBoxes.length < count) objectBoxes = new Box[count * 2];
        Arrays.fill(objectBoxes, 0, count, null);
        if (measuredItemBoxes.length < jobs.size()) measuredItemBoxes = new Box[jobs.size() * 2];
        if (measuredModelBoxes.length < models.size()) measuredModelBoxes = new Box[models.size() * 2];
        for (int i = 0; i < jobs.size(); i++) {
            ItemJob j = jobs.get(i);
            if (proj != null) beginAccumulation(main.width, main.height, j.modelView, proj);
            resetCamBox();
            emitItem(SILHOUETTE.set(MEASURE_SINK, 0, 0), j);
            measuredItemBoxes[i] = proj != null ? worldBox(main, j.category, 0)
                    : clipToScissor(computeGuiBox(main.width, main.height, 0, false, j.anchor, j.category != CAT_ITEM), j.scissor);
            unionObjectBox(j.key, measuredItemBoxes[i]);
        }
        for (int i = 0; i < models.size(); i++) {
            ModelJob j = models.get(i);
            if (proj != null) beginAccumulation(main.width, main.height, j.modelView, proj);
            resetCamBox();
            if (!trackBounds(j.bounds)) emitModel(SILHOUETTE.set(MEASURE_SINK, 0, 0), j);
            measuredModelBoxes[i] = proj != null ? worldBox(main, j.category, 0)
                    : clipToScissor(computeGuiBox(main.width, main.height, 0, true, j.anchor, j.category != CAT_ITEM), j.scissor);
            unionObjectBox(j.key, measuredModelBoxes[i]);
        }
        boxesMeasured = true;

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
        @Override public void vertex(float x, float y, float z, float red, float green, float blue, float alpha,
                                     float u, float v, int overlay, int light, float nx, float ny, float nz) {}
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
                Math.max(a.snap, b.snap), Math.max(a.thickness, b.thickness), Math.min(a.depth, b.depth));
    }

    // Forces every vertex colour to (glow rgb, key): the silhouette shader reads the glow colour from rgb and the
    // object's key from alpha. One instance, pointed at each job in turn (set): jobs are written one after another,
    // and a new one per job per drain was a GUI drain's garbage per glowing icon. Render thread only.
    private static final SilhouetteConsumer SILHOUETTE = new SilhouetteConsumer();

    private static final class SilhouetteConsumer implements VertexConsumer {
        private VertexConsumer delegate;
        private int r, g, b, key;
        // r, g, b and key as the floats a full vertex call takes. A builder turns one back into a byte by
        // truncating c * 255, and the half step keeps that on the byte it came from.
        private float rf, gf, bf, keyf;
        // false for a job whose boxes come from somewhere else (boxesMeasured, trackBounds)
        private boolean tracking = true;

        SilhouetteConsumer set(VertexConsumer delegate, int color, int key) {
            this.delegate = delegate;
            this.r = (color >> 16) & 0xFF;
            this.g = (color >> 8) & 0xFF;
            this.b = color & 0xFF;
            this.key = key;
            this.rf = (r + 0.5f) / 255.0f;
            this.gf = (g + 0.5f) / 255.0f;
            this.bf = (b + 0.5f) / 255.0f;
            this.keyf = ((key & 255) + 0.5f) / 255.0f;
            this.tracking = true;
            return this;
        }

        SilhouetteConsumer tracking(boolean on) {
            tracking = on;
            return this;
        }

        @Override public VertexConsumer vertex(double x, double y, double z) {
            if (tracking) track((float) x, (float) y, (float) z);
            delegate.vertex(x, y, z);
            return this;
        }

        // The whole vertex in one call, which a NEW_ENTITY builder writes straight to memory. Element by element it
        // is seven calls through this consumer and seven more into the builder.
        @Override public void vertex(float x, float y, float z, float red, float green, float blue, float alpha,
                                     float u, float v, int overlay, int light, float nx, float ny, float nz) {
            if (tracking) track(x, y, z);
            delegate.vertex(x, y, z, rf, gf, bf, keyf, u, v, overlay, light, nx, ny, nz);
        }

        // Grows the object's camera-space and screen-space boxes by one vertex (the drain's scissor and ring size).
        private static void track(float fx, float fy, float fz) {
            if (fx < camBox[0]) camBox[0] = fx;
            if (fy < camBox[1]) camBox[1] = fy;
            if (fz < camBox[2]) camBox[2] = fz;
            if (fx > camBox[3]) camBox[3] = fx;
            if (fy > camBox[4]) camBox[4] = fy;
            if (fz > camBox[5]) camBox[5] = fz;
            float w = MW0 * fx + MW1 * fy + MW2 * fz + MW3;
            if (w > 1.0e-4f) {
                float inv = 1.0f / w;
                float sx = ((MX0 * fx + MX1 * fy + MX2 * fz + MX3) * inv * 0.5f + 0.5f) * ACC_W;
                float sy = ((MY0 * fx + MY1 * fy + MY2 * fz + MY3) * inv * 0.5f + 0.5f) * ACC_H;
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

        // A block of PUSH_VERTICES staged vertices, kept for the session. Render thread only.
        private static final ByteBuffer STAGE = MemoryUtil.memAlloc(PUSH_VERTICES * ENTITY_STRIDE);
        private static final long STAGE_PTR = MemoryUtil.memAddress(STAGE);

        /** Writes {@code count} [x,y,z,u,v] vertices of {@code d} from {@code offset} in blocks: through Embeddium's
         *  bulk writer, or without Embeddium as a copy into a plain NEW_ENTITY builder (the mask builder). Each still
         *  grows the boxes, and takes the forced color and key. Returns how many went in; the caller writes the rest
         *  a vertex at a time. The measuring pass (MEASURE_SINK) only grows the boxes.
         *
         *  <p>A vertex written the vanilla way is six element calls and an endVertex, and with Oculus installed Iris
         *  hooks every element step. A glowing backpack in a slot is thousands of vertices, and its silhouette was 82%
         *  of the render thread with glints and glow on (JFR). The silhouette shader reads position, uv and color only,
         *  so overlay, light and normal are the constants the per-vertex path writes too. */
        int push(float[] d, int offset, int count) {
            if (delegate == MEASURE_SINK) {
                for (int i = 0, k = offset; i < count; i++, k += VERTEX_FLOATS) track(d[k], d[k + 1], d[k + 2]);
                return count;
            }
            // the ints below are laid out as vanilla's byte writes land on a little-endian machine
            if (ByteOrder.nativeOrder() != ByteOrder.LITTLE_ENDIAN) return 0;
            Object writer = SodiumBridge.writer(delegate);
            if (writer == null && !GlintQuads.plainBuilder(delegate, DefaultVertexFormat.NEW_ENTITY)) return 0;
            int color = (key & 255) << 24 | (b & 255) << 16 | (g & 255) << 8 | (r & 255);
            long ptr = STAGE_PTR;
            boolean measure = tracking;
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
                if (writer == null) {
                    ((BufferBuilder) delegate).putBulkData(STAGE.position(0).limit(n * ENTITY_STRIDE));
                } else {
                    try (MemoryStack stack = MemoryStack.stackPush()) {
                        if (!SodiumBridge.push(writer, stack, ptr, n, DefaultVertexFormat.NEW_ENTITY)) return first;
                    }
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
            // Model parts write each vertex through this one call; the interface default splits it into six.
            @Override public void vertex(float x, float y, float z, float red, float green, float blue, float alpha,
                                         float u, float v, int overlay, int light, float nx, float ny, float nz) {
                px = x; py = y; pz = z;
                uv(u, v);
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
