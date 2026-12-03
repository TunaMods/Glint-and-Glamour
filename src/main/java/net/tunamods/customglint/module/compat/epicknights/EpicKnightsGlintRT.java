package net.tunamods.customglint.module.compat.epicknights;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;
import org.lwjgl.opengl.GL11;

import javax.annotation.Nullable;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Compat-local render pipeline for Epic Knights armor decorations.
 *
 * The naive approach (just render parts with a glint render type) fails two ways.
 * <ul>
 *   <li>EQUAL depth test is invisible: EK's decoration depth and our glint depth differ by an FP
 *   epsilon despite using the same VIEW_OFFSET_Z_LAYERING. The same EQUAL works fine on vanilla
 *   armor ({@code CustomGlintRenderer.forArmorGlint}), so it's something about EK's pipeline.</li>
 *   <li>LEQUAL depth + no mask renders the full cuboid bounding box of each decoration ModelPart,
 *   bleeding through the transparent regions of the decoration texture. Looks "huge" because
 *   the plume's cuboid is much larger than its visible feather shape.</li>
 * </ul>
 *
 * Solution: a per-slot stencil pre-pass (see {@link #forDecorationStencilWriteSlot} /
 * {@link #forDecorationGlintSlot}).
 * 1. WRITE: render parts through {@code RENDERTYPE_OUTLINE_SHADER} (alpha-discard, so transparent
 *    texels are skipped) with stencil op REPLACE, stamping a unique per-decoration slot value where
 *    the discard passes. Color/depth masks off so nothing visible is drawn.
 * 2. GLINT: render glint passes with stencil test EQUAL slot; glint only appears on that
 *    decoration's opaque texels. LEQUAL depth handles occlusion.
 * Each {@code applyDecorationGlint} call takes a fresh slot from {@code CustomGlintRenderer.nextStencilSlot()}
 * so overlapping decorations don't cross-contaminate. There are two dispatch paths (a shader pack active, or
 * not); {@link #clearCaches()} releases the per-slot caches on reload and on logout.
 *
 * <p>The glint RenderTypes themselves are built by the core ({@link CustomGlintRenderer#buildModelGlint},
 * {@link CustomGlintRenderer#buildChromaticStencilGlint}) with this class's depth test and layering, so a
 * decoration scrolls, tints, draws its simultaneous colors and is evicted exactly like every other surface.
 */
public final class EpicKnightsGlintRT extends RenderStateShard {
    private EpicKnightsGlintRT() { super("", () -> {}, () -> {}); }

    // A reload cleanup, run with CustomGlintRenderer.clearTextures(). The glint caches key on continuous
    // speed/scale floats (and the slot caches on the per-frame stencil slot), so without it they would keep dead
    // RenderTypes and builders for the whole session.
    public static void clearCaches() {
        evictAll(SLOT_WRITE_CACHE);
        evictGlints(SLOT_GLINT_CACHE);
        evictAll(SLOT_CHROMATIC_CACHE);
        evictAll(DEPTH_PREWRITE_CACHE);
        evictGlints(SHADER_GLINT_CACHE);
        SIBLING_CACHE.clear(); // the packs may have changed which overlays exist
    }

    private static void evictAll(Map<?, RenderType> cache) {
        for (RenderType rt : cache.values()) CustomGlintRenderer.unregisterFixedBuffer(rt);
        cache.clear();
    }

    private static void evictGlints(Map<?, CustomGlintRenderer.GlintRT> cache) {
        for (CustomGlintRenderer.GlintRT g : cache.values()) CustomGlintRenderer.unregisterFixedBuffer(g.rt());
        cache.clear();
    }

    // A value key, since these are looked up per layer per color every frame. The whole layer is in it, so two
    // layers that differ only in interpolation or simultaneity don't share a RenderType and its color.
    // slot is -1 for the shader-pack cache, colorIdx -1 for chromatic.
    private record DecoKey(int slot, CustomGlint.Layer layer, int layerIdx, int colorIdx) {}

    // The stencil slot in a key moves with allocation order, so one decoration lands on many slots over a
    // session. Every cache here is one of the core's bounded ones for that reason: access-ordered, never
    // evicting an entry handed out this frame (its vertices are still waiting in its builder), and giving the
    // builder and the tinted texture back when one does go.
    private static final int DECO_CACHE_CAP = 256;

    private static String decoKeyString(String prefix, int slot, CustomGlint.Layer layer, int layerIdx, int colorIdx) {
        return prefix + slot + "|" + layer.design() + "|" + Arrays.toString(layer.colors()) + "|" + layer.speed()
                + "|" + layer.patternScale() + "|" + layer.interpolate() + "|" + layer.simultaneous() + "|"
                + layer.seed() + "|" + colorIdx + "|" + layerIdx + "|" + layer.scrollDir() + "|" + layer.scrollOffset();
    }

    static { CustomGlintRenderer.additionalReloadCleanup.add(EpicKnightsGlintRT::clearCaches); }

    private static final RenderStateShard.WriteMaskStateShard EK_NO_WRITE =
            new RenderStateShard.WriteMaskStateShard(false, false);

    // Per-slot WRITE RT cache, keyed by (slot, tex). Each entry's TextureStateShard closes
    // over a stable texture, so multiple textures in one slot don't clobber each other's
    // binding under FullyBuffered's deferred flush. Bounded: 255 slots times every decoration texture a
    // session meets is otherwise a RenderType and a builder each, kept until the next reload.
    private static final Map<WriteKey, RenderType> SLOT_WRITE_CACHE = CustomGlintRenderer.boundedTypeCache(DECO_CACHE_CAP * 2);
    private record WriteKey(int slot, ResourceLocation texture) {}

    // Depth-correct per-slot WRITE shard. dpfail=KEEP (no back-plane bleed). Honors the once-
    // per-frame pendingFrameStencilClear gate from CustomGlintRenderer so the stencil
    // buffer is cleared at the first WRITE of the frame (any glint pipeline can do it).
    private static RenderStateShard.LayeringStateShard ekStencilWriteLayeringSlot(final int v) {
        return new RenderStateShard.LayeringStateShard(
                "custom_glint_ek_stencil_write_slot_v" + v,
                () -> {
                    Minecraft.getInstance().getMainRenderTarget().enableStencil();
                    GL11.glEnable(GL11.GL_STENCIL_TEST);
                    GL11.glStencilMask(0xFF);
                    if (CustomGlintRenderer.pendingFrameStencilClear) {
                        GL11.glClear(GL11.GL_STENCIL_BUFFER_BIT);
                        CustomGlintRenderer.pendingFrameStencilClear = false;
                    }
                    GL11.glStencilFunc(GL11.GL_ALWAYS, v, 0xFF);
                    GL11.glStencilOp(GL11.GL_KEEP, GL11.GL_KEEP, GL11.GL_REPLACE);
                },
                () -> {
                    GL11.glStencilFunc(GL11.GL_ALWAYS, 0, 0xFF);
                    GL11.glStencilOp(GL11.GL_KEEP, GL11.GL_KEEP, GL11.GL_KEEP);
                    GL11.glDisable(GL11.GL_STENCIL_TEST);
                });
    }

    // Crowns need a stencil write through both base and overlay (the shape is in the overlay); a mutable per-slot
    // holder would collapse the second call's texture onto both deferred draws under FullyBuffered.
    public static RenderType forDecorationStencilWriteSlot(int v, ResourceLocation texture) {
        WriteKey key = new WriteKey(v, texture);
        RenderType rt = SLOT_WRITE_CACHE.get(key);
        if (rt == null) {
            rt = RenderType.create(
                    "customglint:ek_deco_stencil_write_slot|" + (v + "|" + texture).hashCode(),
                    DefaultVertexFormat.POSITION_COLOR_TEX,
                    VertexFormat.Mode.QUADS,
                    1536, false, false,
                    RenderType.CompositeState.builder()
                            .setShaderState(RENDERTYPE_OUTLINE_SHADER)
                            .setTextureState(new TextureStateShard(texture, false, false))
                            .setCullState(NO_CULL)
                            .setDepthTestState(LEQUAL_DEPTH_TEST)
                            .setOutputState(CustomGlintRenderer.FORCE_MAIN_TARGET)
                            .setTransparencyState(TRANSLUCENT_TRANSPARENCY)
                            .setWriteMaskState(EK_NO_WRITE)
                            .setLayeringState(ekStencilWriteLayeringSlot(v))
                            .createCompositeState(false));
            SLOT_WRITE_CACHE.put(key, rt);
        }
        CustomGlintRenderer.useFixedBuffer(rt);
        return rt;
    }

    // stencil EQUAL v, with vanilla VIEW_OFFSET_Z's polygon offset (-1, -10)
    private static RenderStateShard.LayeringStateShard ekGlintStencilTestLayeringSlot(final int v) {
        return new RenderStateShard.LayeringStateShard(
                "custom_glint_ek_glint_stencil_test_slot_v" + v,
                () -> {
                    GL11.glEnable(GL11.GL_STENCIL_TEST);
                    GL11.glStencilMask(0xFF);
                    GL11.glStencilFunc(GL11.GL_EQUAL, v, 0xFF);
                    GL11.glStencilOp(GL11.GL_KEEP, GL11.GL_KEEP, GL11.GL_KEEP);
                    GL11.glEnable(GL11.GL_POLYGON_OFFSET_FILL);
                    GL11.glPolygonOffset(-1.0f, -10.0f);
                },
                () -> {
                    GL11.glStencilFunc(GL11.GL_ALWAYS, 0, 0xFF);
                    GL11.glDisable(GL11.GL_STENCIL_TEST);
                    GL11.glPolygonOffset(0.0f, 0.0f);
                    GL11.glDisable(GL11.GL_POLYGON_OFFSET_FILL);
                });
    }

    // The base UV scale of a decoration glint (matches core forGlint), further scaled by the layer's
    // patternScale. The scroll itself is the core's setModelScrollMatrix, so a decoration moves the same
    // way as every other surface.
    private static final float DECO_UV_SCALE = 8.0f;

    private static final Map<DecoKey, CustomGlintRenderer.GlintRT> SLOT_GLINT_CACHE = CustomGlintRenderer.boundedGlintCache();

    public static RenderType forDecorationGlintSlot(int slot, CustomGlint.Data glint, int layerIdx,
            float[] frameColor, int colorIdx) {
        CustomGlint.Layer layer = glint.layers()[layerIdx];
        int ci = CustomGlintRenderer.passColorIdx(layer, colorIdx);
        if (ci == CustomGlintRenderer.SKIP_PASS) return null;
        DecoKey dk = new DecoKey(slot, layer, layerIdx, ci);
        CustomGlintRenderer.GlintRT hit = SLOT_GLINT_CACHE.get(dk);
        if (hit == null) {
            if (CustomGlintRenderer.getTexture(layer.design()) == null) return null;
            String k = decoKeyString("ek-deco-slot|", slot, layer, layerIdx, ci);
            hit = CustomGlintRenderer.buildModelGlint("customglint:ek_deco_glint_slot|" + k.hashCode(), k, layer, ci,
                    LEQUAL_DEPTH_TEST, ekGlintStencilTestLayeringSlot(slot), DECO_UV_SCALE);
            SLOT_GLINT_CACHE.put(dk, hit);
        }
        return hit.use(frameColor);
    }

    // Per-slot CHROMATIC RT cache, keyed like SLOT_GLINT_CACHE (chromatic has no design texture, and
    // colorIdx is -1). Lives here rather than in the core's BY_CHROMATIC because the key carries our per-frame
    // stencil slot, which would thrash that LRU. See CustomGlintRenderer.buildChromaticStencilGlint.
    private static final Map<DecoKey, RenderType> SLOT_CHROMATIC_CACHE = CustomGlintRenderer.boundedTypeCache(DECO_CACHE_CAP);

    // Chromatic counterpart of forDecorationGlintSlot for the stencil paths. Shares the decoration's
    // stencil slot: the mask trims the glint to the decoration silhouette and is independent of which design the
    // layer draws, so chromatic gates on exactly the same stamp the texture layers do.
    public static RenderType forDecorationChromaticSlot(int slot, CustomGlint.Data glint, int layerIdx) {
        CustomGlint.Layer layer = glint.layers()[layerIdx];
        DecoKey dk = new DecoKey(slot, layer, layerIdx, -1);
        RenderType hit = SLOT_CHROMATIC_CACHE.get(dk);
        if (hit == null) {
            String key = decoKeyString("ek-deco-chroma-slot|", slot, layer, layerIdx, -1);
            hit = CustomGlintRenderer.buildChromaticStencilGlint(layer, key, ekGlintStencilTestLayeringSlot(slot));
            if (hit == null) return null; // chromatic shader not loaded yet
            SLOT_CHROMATIC_CACHE.put(dk, hit);
        }
        CustomGlintRenderer.useFixedBuffer(hit);
        return hit;
    }

    // Derive the sibling texture for an EK decoration: base to overlay, or overlay to base.
    //
    // EK splits decoration art across two files for dyeable items:
    // base = textures/.../foo.png         (dye-tinted layer)
    // overlay = textures/.../foo_overlay.png  (un-tinted detail)
    //
    // For most decorations the shape lives in the base (plumes, surcoats); for crowns it's
    // inverted: base holds only the 16 gem pixels, overlay holds the 96 band pixels. Stencil
    // write must therefore union both texture's opaque pixels so the glint mask covers the
    // complete decoration silhouette regardless of layout. Same for the outline halo.
    //
    // Returns null if the path doesn't match the expected suffix shape, or for non-dyeable
    // decorations whose sibling file doesn't exist.
    private static ResourceLocation siblingTexture(ResourceLocation tex) {
        // Asked up to three times per decoration per frame (both glint paths and the glow capture), and the answer
        // is a resource-pack lookup that can reach the disk. It only changes with the packs, so ask once per reload.
        return SIBLING_CACHE.computeIfAbsent(tex, t -> Optional.ofNullable(lookUpSiblingTexture(t))).orElse(null);
    }

    private static final Map<ResourceLocation, Optional<ResourceLocation>> SIBLING_CACHE = new HashMap<>();

    @Nullable
    private static ResourceLocation lookUpSiblingTexture(ResourceLocation tex) {
        String path = tex.getPath();
        ResourceLocation sibling;
        if (path.endsWith("_overlay.png")) {
            sibling = new ResourceLocation(tex.getNamespace(),
                    path.substring(0, path.length() - "_overlay.png".length()) + ".png");
        } else if (path.endsWith(".png")) {
            sibling = new ResourceLocation(tex.getNamespace(),
                    path.substring(0, path.length() - ".png".length()) + "_overlay.png");
        } else {
            return null;
        }
        // Existence check avoids triggering the missing-texture pink fallback (which has
        // full alpha, so it would write stencil over the entire decoration cuboid).
        return Minecraft.getInstance().getResourceManager().getResource(sibling).isPresent() ? sibling : null;
    }

    // Dispatches on shader-mod state, each with its own constraints:
    //
    // - No shaders: main render target is vanilla's, stencil buffer is reliable,
    //   call order matches GL submission order. Stencil-mask path works.
    // - Shaders off (Oculus loaded, no pack): FullyBuffered defers each endBatch to a
    //   graph-ordered flush, so every stencil state change has to be baked into an RT layering
    //   shard. Same stencil mask, driven from the shards instead of manual GL.
    // - Shaders on (active pack): FullyBuffered reorders RT flushes by TransparencyType,
    //   so a stencil silhouette we stamp is gone before our glint tests it. Masks with a depth
    //   pre-pass instead of stencil.
    //
    // The first two share applyDecorationGlint_stencil: baking the stencil state into the shards is
    // right with or without a shader mod, and only the pre-flush differs.
    public static void applyDecorationGlint(PoseStack pose, MultiBufferSource buffer, int light,
            int overlay, ModelPart[] parts, ResourceLocation decorationTexture, CustomGlint.Data glint) {
        if (CustomGlintRenderer.isInShadowPass()) return;
        long started = GlintProfiler.begin();
        if (CustomGlintRenderer.isShaderPackActive()) {
            applyDecorationGlint_shadersOn(pose, buffer, light, overlay, parts, decorationTexture, glint);
        } else {
            applyDecorationGlint_stencil(pose, buffer, light, overlay, parts, decorationTexture, glint);
        }
        GlintProfiler.end(GlintProfiler.Stat.COMPAT_EPICKNIGHTS, started);
    }

    // Traces both base and overlay texture (crowns put the band in the overlay, the base holds only the gems) under
    // the wearer's key and CAT_ARMOR, as the base armor does, so body, armor and every decoration form one ring.
    public static void captureDecorationOutline(LivingEntity entity, PoseStack pose, ModelPart[] parts,
            ResourceLocation decorationTexture, int light, ItemStack stack) {
        if (CustomGlintRenderer.isInShadowPass()) return;
        long started = GlintProfiler.begin();
        int color = CustomGlintRenderer.resolveGlowColor(stack);
        EntityGlintRender.capturePartsSilhouette(entity, parts, decorationTexture, pose, light, color,
                GlowOutlineRenderer.CAT_ARMOR);
        ResourceLocation sibling = siblingTexture(decorationTexture);
        if (sibling != null) {
            EntityGlintRender.capturePartsSilhouette(entity, parts, sibling, pose, light, color,
                    GlowOutlineRenderer.CAT_ARMOR);
        }
        GlintProfiler.end(GlintProfiler.Stat.COMPAT_EPICKNIGHTS, started);
    }

    // The two decoration surfaces, as the core's glint walk sees them. The stencil one carries the slot of
    // the decoration being drawn, set just before each walk; render thread only.
    private static final class StencilSurface implements CustomGlintRenderer.GlintSurface {
        int slot;
        @Override public RenderType texture(CustomGlint.Data glint, int layerIdx, float[] color, int colorIdx) {
            return forDecorationGlintSlot(slot, glint, layerIdx, color, colorIdx);
        }
        // Chromatic has no design PNG, so forDecorationGlintSlot returns null for it and the layer would
        // silently vanish. Its own RT gates on the same slot the texture layers use.
        @Override public RenderType chromatic(CustomGlint.Data glint, int layerIdx) {
            return forDecorationChromaticSlot(slot, glint, layerIdx);
        }
    }
    private static final StencilSurface STENCIL_SURFACE = new StencilSurface();

    private static final CustomGlintRenderer.GlintSurface SHADER_SURFACE = new CustomGlintRenderer.GlintSurface() {
        @Override public RenderType texture(CustomGlint.Data glint, int layerIdx, float[] color, int colorIdx) {
            return forDecorationGlintShader(glint, layerIdx, color, colorIdx);
        }
        // Chromatic has no design PNG; the depth prewrite masks it as it does the texture layers.
        @Override public RenderType chromatic(CustomGlint.Data glint, int layerIdx) {
            return CustomGlintRenderer.forChromaticDecorationGlint(glint, layerIdx);
        }
    };

    // The stencil path: no shader pack active, with or without a shader mod installed. Under FullyBuffered the
    // write still lands before the glint because the flush graph orders types by getBuffer insertion: WRITE is
    // asked for first, then GLINT.
    private static void applyDecorationGlint_stencil(PoseStack pose, MultiBufferSource buffer, int light,
            int overlay, ModelPart[] parts, ResourceLocation decorationTexture, CustomGlint.Data glint) {
        // After an Oculus/Iris pack toggle (activate then deactivate), the entity render dispatcher
        // hands layers a synthetic lambda MultiBufferSource that does not extend BufferSource. The old
        // `instanceof BufferSource` check then bailed here and the decoration glint silently vanished
        // until a world reload rebuilt the dispatcher with a real BufferSource. Fall back to the global
        // bufferSource (the canonical singleton that wrapper delegates to under the hood) so getBuffer
        // and endBatch hit the same underlying builders.
        MultiBufferSource.BufferSource bs = buffer instanceof MultiBufferSource.BufferSource direct
                ? direct : Minecraft.getInstance().renderBuffers().bufferSource();
        if (bs == null) return;

        // Pre-flush, so EK's pending decoration verts have their depth down before the stencil write tests
        // against it. Under FullyBuffered that takes a full drain, to keep the slot-stamped writes from
        // competing with unflushed earlier work in the graph order. With no shader mod the decoration's own
        // batch is the source's last one, and ending just that is enough: a full endBatch walks every fixed
        // buffer and splits the whole entity batch, once per decoration per frame.
        if (CustomGlintRenderer.isShaderModInstalled()) bs.endBatch();
        else bs.endLastBatch();

        int slot = CustomGlintRenderer.nextStencilSlot();

        stencilWrite(bs, slot, decorationTexture, pose, parts, light);
        ResourceLocation sibling = siblingTexture(decorationTexture);
        if (sibling != null) stencilWrite(bs, slot, sibling, pose, parts, light);

        STENCIL_SURFACE.slot = slot;
        VertexConsumer combined = CustomGlintRenderer.glintOnly(bs, glint, STENCIL_SURFACE);
        if (combined == null) return;
        for (ModelPart part : parts) {
            part.render(pose, combined, light, overlay, 1.0f, 1.0f, 1.0f, 1.0f);
        }
        CustomGlintRenderer.endGlintBatches(bs);
    }

    private static void stencilWrite(MultiBufferSource.BufferSource bs, int slot, ResourceLocation texture,
            PoseStack pose, ModelPart[] parts, int light) {
        RenderType writeRT = forDecorationStencilWriteSlot(slot, texture);
        VertexConsumer writeVC = bs.getBuffer(writeRT);
        for (ModelPart part : parts) {
            part.render(pose, writeVC, light, OverlayTexture.NO_OVERLAY, 1, 1, 1, 0);
        }
        bs.endBatch(writeRT);
    }

    // Under a pack, FullyBufferedMultiBufferSource reorders flushes by TransparencyType, so a stamped stencil
    // silhouette is gone before the glint tests it (with Oculus and no pack, insertion order still holds). So this
    // masks with depth: forDecorationDepthPrewrite writes depth at opaque texels of base and sibling texture, and
    // forDecorationGlintShader tests EQUAL against it.
    //
    // On flat decorations whose shape lives entirely in texture alpha (plumes, surcoats) the depth
    // prewrite covers the whole cuboid quad, so the glint paints across it. Known limitation; the
    // alternative of no glint under shaders is worse. 3D decorations (crowns, horns) come out clean
    // because their geometry is the visible silhouette.
    private static void applyDecorationGlint_shadersOn(PoseStack pose, MultiBufferSource buffer, int light,
            int overlay, ModelPart[] parts, ResourceLocation decorationTexture, CustomGlint.Data glint) {
        depthPrewrite(buffer, decorationTexture, pose, parts, light);
        ResourceLocation sibling = siblingTexture(decorationTexture);
        if (sibling != null) depthPrewrite(buffer, sibling, pose, parts, light);

        VertexConsumer combined = CustomGlintRenderer.glintOnly(buffer, glint, SHADER_SURFACE);
        if (combined == null) return;
        for (ModelPart part : parts) {
            part.render(pose, combined, light, overlay, 1.0f, 1.0f, 1.0f, 1.0f);
        }
    }

    private static void depthPrewrite(MultiBufferSource buffer, ResourceLocation texture, PoseStack pose,
            ModelPart[] parts, int light) {
        VertexConsumer prewriteVC = buffer.getBuffer(forDecorationDepthPrewrite(texture));
        for (ModelPart part : parts) {
            part.render(pose, prewriteVC, light, OverlayTexture.NO_OVERLAY, 1, 1, 1, 1);
        }
    }

    // RENDERTYPE_OUTLINE_SHADER discards alpha 0 itself, whatever the pack, so depth lands only at opaque texels, and
    // raw (no polygon offset), which the EQUAL glint pass matches exactly. Colour write off. Tagged late so our depth
    // is the last written at each texel.
    private static final Map<ResourceLocation, RenderType> DEPTH_PREWRITE_CACHE = CustomGlintRenderer.boundedTypeCache(DECO_CACHE_CAP);
    private static RenderType forDecorationDepthPrewrite(ResourceLocation decoTex) {
        RenderType rt = DEPTH_PREWRITE_CACHE.get(decoTex);
        if (rt == null) {
            rt = RenderType.create(
                    "customglint:ek_deco_depth_prewrite",
                    DefaultVertexFormat.POSITION_COLOR_TEX,
                    VertexFormat.Mode.QUADS,
                    1536, false, false,
                    RenderType.CompositeState.builder()
                            .setShaderState(RENDERTYPE_OUTLINE_SHADER)
                            .setTextureState(new TextureStateShard(decoTex, false, false))
                            .setCullState(NO_CULL)
                            .setDepthTestState(LEQUAL_DEPTH_TEST)
                            .setWriteMaskState(DEPTH_WRITE)
                            .setTransparencyState(TRANSLUCENT_TRANSPARENCY)
                            .setOutputState(CustomGlintRenderer.FORCE_MAIN_TARGET)
                            .createCompositeState(false));
            CustomGlintRenderer.tagAsLateRenderForShaders(rt);
            DEPTH_PREWRITE_CACHE.put(decoTex, rt);
        }
        CustomGlintRenderer.useFixedBuffer(rt); // per draw, so an idle sweep can't leave it without a builder
        return rt;
    }

    // EQUAL with no layering against the depth pre-pass, so the glint follows the decoration's shape with no stencil.
    // forDecorationGlintSlot stays LEQUAL: the stencil path needs it (the FP epsilon in the class doc). Tagged LINES so
    // it flushes after the decoration's depth; otherwise FullyBuffered can schedule it first and EQUAL meets clear
    // depth.
    private static final Map<DecoKey, CustomGlintRenderer.GlintRT> SHADER_GLINT_CACHE = CustomGlintRenderer.boundedGlintCache();
    public static RenderType forDecorationGlintShader(CustomGlint.Data glint, int layerIdx,
            float[] frameColor, int colorIdx) {
        CustomGlint.Layer layer = glint.layers()[layerIdx];
        int ci = CustomGlintRenderer.passColorIdx(layer, colorIdx);
        if (ci == CustomGlintRenderer.SKIP_PASS) return null;
        DecoKey dk = new DecoKey(-1, layer, layerIdx, ci);
        CustomGlintRenderer.GlintRT hit = SHADER_GLINT_CACHE.get(dk);
        if (hit == null) {
            if (CustomGlintRenderer.getTexture(layer.design()) == null) return null;
            String k = decoKeyString("ek-deco-sh|", -1, layer, layerIdx, ci);
            hit = CustomGlintRenderer.buildModelGlint("customglint:ek_decoration_glint_sh|" + k.hashCode(), k, layer, ci,
                    EQUAL_DEPTH_TEST, NO_LAYERING, DECO_UV_SCALE);
            CustomGlintRenderer.tagAsLateRenderForShaders(hit.rt());
            SHADER_GLINT_CACHE.put(dk, hit);
        }
        return hit.use(frameColor);
    }
}
