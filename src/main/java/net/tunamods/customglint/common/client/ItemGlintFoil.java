package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.tunamods.customglint.common.CustomGlint;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The flat-item glint, built layer-major per item feature group ({@code ItemRendererMixin}).
 *
 * <p>A feature group hands out one staged builder at a time, and switching to another RenderType can start a
 * new draw: it re-prepares the type (texture lookups plus a fresh transform uniform) and, since that uniform is
 * new, never matches an existing draw. Writing each quad into every layer in turn therefore cost one draw per
 * quad per layer, and a generated 2D sprite is hundreds of edge quads. So the foil pass only records each
 * glinted submit here, and {@link #flush} writes every recorded quad grouped by layer RenderType: one builder,
 * one draw per layer type for the whole group. With no shader pack on the builders are the group's
 * {@link GlintBatch} ({@code RenderTypeFeatureRendererMixin}), which copies whatever a type writes after another
 * type cut in on it, so writing a layer at a time pays there too. Render thread only.
 */
public final class ItemGlintFoil {
    private ItemGlintFoil() {}

    // only: the one sprite whose quads the entry writes, null for every quad.
    private record Entry(PoseStack.Pose pose, List<BakedQuad> quads, int light, int overlay, int argb,
                         @Nullable TextureAtlasSprite only) {}

    private static final Map<RenderType, List<Entry>> PENDING = new LinkedHashMap<>();

    public static void add(CustomGlint.Data glint, PoseStack.Pose pose, List<BakedQuad> quads, int light, int overlay) {
        add(glint, pose, quads, light, overlay, null, null);
    }

    // A trimmed armor piece whose trim has a glint: the piece's glint goes on the piece's quads alone, masked off
    // the trim per sprite (CustomGlintRenderer.itemTrimMask; a leather piece has two sprites under its trim).
    public static void addOffTrim(CustomGlint.Data glint, PoseStack.Pose pose, List<BakedQuad> quads, int light,
                                  int overlay, TextureAtlasSprite trim) {
        List<TextureAtlasSprite> sprites = PIECE_SPRITES;
        sprites.clear();
        for (BakedQuad quad : quads) {
            TextureAtlasSprite sprite = quad.materialInfo().sprite();
            if (CustomGlintRenderer.isItemTrimSprite(sprite) || sprites.contains(sprite)) continue;
            sprites.add(sprite);
            add(glint, pose, quads, light, overlay, sprite, CustomGlintRenderer.itemTrimMask(trim, sprite, false));
        }
    }

    private static final List<TextureAtlasSprite> PIECE_SPRITES = new ArrayList<>();

    // And the trim's own glint, on the trim's quads and texels alone.
    public static void addTrim(CustomGlint.Data trimGlint, PoseStack.Pose pose, List<BakedQuad> quads, int light,
                               int overlay, TextureAtlasSprite trim) {
        add(trimGlint, pose, quads, light, overlay, trim, CustomGlintRenderer.itemTrimMask(trim, trim, true));
    }

    private static void add(CustomGlint.Data glint, PoseStack.Pose pose, List<BakedQuad> quads, int light, int overlay,
                            @Nullable TextureAtlasSprite only, @Nullable GlintPipelines.TrimMask trim) {
        CustomGlint.Layer[] layers = glint.layers();
        for (int layerIdx = 0; layerIdx < layers.length; layerIdx++) {
            int passes = EntityGlintRender.passCount(layers[layerIdx]);
            for (int i = 0; i < passes; i++) {
                put(CustomGlintRenderer.forItemGlint(glint, layerIdx, i, trim), pose, quads, light, overlay,
                        EntityGlintRender.passColor(glint, layerIdx, i), only);
            }
        }
    }

    private static void put(RenderType rt, PoseStack.Pose pose, List<BakedQuad> quads, int light, int overlay, int argb,
                            @Nullable TextureAtlasSprite only) {
        if (rt == null) return;
        PENDING.computeIfAbsent(rt, k -> new ArrayList<>()).add(new Entry(pose, quads, light, overlay, argb, only));
    }

    /**
     * Writes everything recorded since the last flush through {@code builders} (the group's
     * {@code getVertexBuilder}), one RenderType at a time. The layer colour is forced onto the vertices because
     * the glint shader tints the grayscale design by the per-vertex Color. Alpha is honoured verbatim: every
     * colour source ORs in 0xFF, so a 0 alpha only ever comes from the editor's A slider.
     */
    public static void flush(Function<RenderType, VertexConsumer> builders) {
        if (PENDING.isEmpty()) return;
        try {
            QuadInstance qi = new QuadInstance();
            for (Map.Entry<RenderType, List<Entry>> e : PENDING.entrySet()) {
                VertexConsumer builder = builders.apply(e.getKey());
                for (Entry entry : e.getValue()) {
                    int argb = entry.argb();
                    VertexConsumer colored = new CustomGlintRenderer.FullColorOverrideConsumer(builder,
                            (argb >> 16) & 0xFF, (argb >> 8) & 0xFF, argb & 0xFF, (argb >>> 24) & 0xFF);
                    qi.setLightCoords(entry.light());
                    qi.setOverlayCoords(entry.overlay());
                    TextureAtlasSprite only = entry.only();
                    for (BakedQuad quad : entry.quads()) {
                        if (only == null || quad.materialInfo().sprite() == only) colored.putBakedQuad(entry.pose(), quad, qi);
                    }
                }
            }
        } finally {
            PENDING.clear();
        }
    }

    /** Drops anything recorded but never flushed (a group that threw mid-build). */
    public static void clear() {
        PENDING.clear();
    }
}
