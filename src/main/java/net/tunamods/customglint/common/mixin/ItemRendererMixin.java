package net.tunamods.customglint.common.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.OutlineBufferSource;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.ItemFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.world.item.ItemDisplayContext;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CgGlintHolder;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlintCarrier;
import net.tunamods.customglint.common.client.GlintDrawBatch;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Draws the custom per-item glint in the 26.1 deferred item pipeline.
 *
 * <p>The 1.21.5 item-model rework deleted {@code ItemRenderer}; item quads are now queued as
 * {@code ItemSubmit} nodes and drawn later in {@link ItemFeatureRenderer#renderItem}, which routes the
 * foil overlay through the private {@code getFoilBuffer(MultiBufferSource, RenderType, PoseStack.Pose)}.
 * The original stack is gone by draw time, so the glint rides the node (see {@link CgGlintHolder} /
 * {@link GlintCarrier}). At HEAD of {@code renderItem} we publish the node's glint into
 * {@link GlintCarrier#DRAW_GLINT}; the foil-buffer call then returns one consumer writing
 * our animated glint layers in place of vanilla's single glint sheet. The base item texture is drawn
 * separately by {@code renderItem}, so the replacement carries only the glint layers.
 */
@Mixin(ItemFeatureRenderer.class)
public class ItemRendererMixin {

    /**
     * Mute vanilla's glowing outline on an item that carries OUR glow, the item-pipeline twin of
     * {@code ModelFeatureRendererMixin.cg_muteVanillaGlow}. Covers dropped items on the floor and
     * 3rd-person held items: when such an item is also vanilla-glowing (e.g. a glowing dropped entity,
     * or held by a glowing mob), {@code renderItem} would tee its silhouette into the OutlineBufferSource
     * via {@code submit.outlineColor()}. We draw our own ring for it, so force the colour to 0 to drop
     * vanilla's tee and avoid two stacked outlines. Gated on the same glow condition this mixin queues our
     * item ring on (see {@code cg_renderItemHead}).
     */
    @ModifyExpressionValue(method = "renderItem",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/SubmitNodeStorage$ItemSubmit;outlineColor()I"),
            require = 0)
    private int cg_muteVanillaItemGlow(int original, @Local(argsOnly = true) SubmitNodeStorage.ItemSubmit submit) {
        CgGlintHolder holder = (CgGlintHolder) (Object) submit;
        int[] glowColors = holder.customglint$getGlowColors();
        if (holder.customglint$isGlowing() || (glowColors != null && glowColors.length > 0)) {
            return 0;
        }
        return original;
    }

    @Inject(method = "renderItem", at = @At("HEAD"), require = 0)
    private void cg_renderItemHead(MultiBufferSource.BufferSource bufferSource,
            OutlineBufferSource outlineBufferSource, SubmitNodeStorage.ItemSubmit submit, CallbackInfo ci) {
        GlintProfiler.count(GlintProfiler.Stat.ITEM_RENDER);
        cg_itemFan = null; // an item whose draw threw never reached the reset at RETURN
        CgGlintHolder holder = (CgGlintHolder) (Object) submit;
        GlintCarrier.DRAW_GLINT.set(holder.customglint$getGlint());
        // Queue the item's glow outline for the AfterWeather drain (the same isolated
        // silhouette-mask + composite pass that draws entity rings, see EntityGlintRender). The item's
        // base quads have just been (or are about to be) drawn to the main target, so by drain time the
        // scene depth the mask shader samples for occlusion is committed.
        boolean glowing = holder.customglint$isGlowing();
        int[] glowColors = holder.customglint$getGlowColors();
        // GUI icons get their glow from the flat halo blit (GuiRendererMixin), not this 3D silhouette
        // composite, which drains at AfterWeather (a world phase) and would otherwise just queue
        // per-glowing-icon jobs every atlas bake that never draw correctly. Skip them.
        boolean isGui = submit.displayContext() == ItemDisplayContext.GUI;
        // First-person hand items go to a separate queue drained only at the hand point (view-space
        // pose; the world drain would project it against the world matrix and the ring would float
        // off the item, most visible under Iris, which renders the hand inside the level framegraph).
        // OR in the hand-render window flag: a special-model quad item (a Sophisticated Backpack) submits
        // its base model with ItemDisplayContext.NONE, so the node's own context can't report first-person;
        // the flag is live through the deferred hand draw (renderHandsWithItems HEAD..RETURN).
        boolean heldFp = (submit.displayContext() != null && submit.displayContext().firstPerson())
                || EntityGlintRender.inFirstPersonHand();
        if (!isGui && (glowing || (glowColors != null && glowColors.length > 0))) {
            EntityGlintRender.queueItemOutline(submit.quads(), submit.pose(), submit.lightCoords(),
                    holder.customglint$getGlint(), glowing, glowColors,
                    holder.customglint$getGlowSpeed(), holder.customglint$getGlowInterp(), heldFp);
        }
        // Under an active shader pack NO glint layer can draw in-phase correctly: Iris replaces our program,
        // so chromatic goes flat white and normal glint goes SOLID (every gbuffer entity program it can pick
        // is opaque, it replaces the item surface instead of adding onto it). Queue EVERY layer for the
        // post-Iris overlay drain (world drain for 3rd-person/dropped, hand drain for first-person); the
        // in-phase applyGlint below skips all layers under a pack. Off the pack, applyGlint draws normally.
        CustomGlint.Data glint = holder.customglint$getGlint();
        // A trimmed armor piece as an item: its trim's own glint goes on the trim's quads alone, and the piece's
        // glint stays off them (CustomGlintRenderer.forItemTrimGlint). Without a trim glint nothing changes.
        // The trim is a layer of its own in the item model, so the piece and its trim come as two nodes on one
        // plane: the sprite rides both (ItemModelResolverMixin), and only the trim's node has quads of it.
        CustomGlint.Data trimGlint = isGui ? null : holder.customglint$getTrimGlint();
        TextureAtlasSprite trim = trimGlint == null ? null : holder.customglint$getTrimSprite();
        boolean ownsTrim = trim != null && CustomGlintRenderer.itemTrimSprite(submit.quads()) != null;
        cg_trim = trim;
        cg_ownsTrim = ownsTrim;
        cg_quads = submit.quads();
        cg_quadIndex = 0;
        cg_fanSprite = null;
        if (!isGui && CustomGlintRenderer.isShaderPackActive()) {
            if (glint != null) cg_queueOverlay(submit.quads(), submit, glint, heldFp, trim);
            // The overlay cuts each quad to its own sprite's texels, so the trim's quads are all it takes.
            if (ownsTrim) cg_queueOverlay(cg_trimQuads(submit.quads()), submit, trimGlint, heldFp, null);
        }
    }

    private static void cg_queueOverlay(List<BakedQuad> quads, SubmitNodeStorage.ItemSubmit submit,
            CustomGlint.Data glint, boolean heldFp, @Nullable TextureAtlasSprite trim) {
        CustomGlint.Layer[] gl = glint.layers();
        for (int layerIdx = 0; layerIdx < gl.length; layerIdx++) {
            boolean chroma = CustomGlint.isChromatic(gl[layerIdx]);
            for (int pass = 0, passes = EntityGlintRender.passCount(gl[layerIdx]); pass < passes; pass++) {
                EntityGlintRender.queueGlintOverlayItem(quads, submit.pose(), glint, layerIdx, pass,
                        chroma ? 0xFFFFFFFF : EntityGlintRender.passColor(glint, layerIdx, pass),
                        submit.lightCoords(), heldFp, trim);
            }
        }
    }

    @Inject(method = "renderItem", at = @At("RETURN"), require = 0)
    private void cg_renderItemReturn(MultiBufferSource.BufferSource bufferSource,
            OutlineBufferSource outlineBufferSource, SubmitNodeStorage.ItemSubmit submit, CallbackInfo ci) {
        GlintCarrier.DRAW_GLINT.set(null);
        cg_itemFan = null;
        TextureAtlasSprite trim = cg_trim;
        cg_trim = null;
        cg_quads = null;
        if (trim != null && cg_ownsTrim && !CustomGlintRenderer.isShaderPackActive()) {
            CustomGlint.Data trimGlint = ((CgGlintHolder) (Object) submit).customglint$getTrimGlint();
            if (trimGlint != null) cg_drawTrimGlint(bufferSource, trimGlint, submit, trim);
        }
    }

    // This item's armor trim sprite, null unless it has a trim glint to draw; whether this node holds the trim's
    // quads; the node's quads; and how many of them the foil hook has been asked about (vanilla asks once per
    // quad, in order). Render thread only, as cg_itemFan is.
    @Unique @Nullable private static TextureAtlasSprite cg_trim;
    @Unique private static boolean cg_ownsTrim;
    @Unique @Nullable private static List<BakedQuad> cg_quads;
    @Unique private static int cg_quadIndex;
    // The sprite cg_fan was last built for, on an item whose glint stays off its trim.
    @Unique @Nullable private static TextureAtlasSprite cg_fanSprite;
    @Unique private static final QuadInstance cg_trimInstance = new QuadInstance();

    // A list of its own: the node's is the render state's scratch list, and a queued job keeps this one until
    // the drain.
    private static List<BakedQuad> cg_trimQuads(List<BakedQuad> quads) {
        List<BakedQuad> trimQuads = new ArrayList<>();
        for (BakedQuad quad : quads) {
            if (CustomGlintRenderer.isItemTrimSprite(quad.materialInfo().sprite())) trimQuads.add(quad);
        }
        return trimQuads;
    }

    // In phase, after the item's own quads: the trim's quads again into each trim glint layer. The same quads
    // under the same pose land on the depth the trim was drawn at, which the glint's EQUAL test needs.
    private static void cg_drawTrimGlint(MultiBufferSource.BufferSource bufferSource, CustomGlint.Data trimGlint,
            SubmitNodeStorage.ItemSubmit submit, TextureAtlasSprite trim) {
        QuadInstance instance = cg_trimInstance;
        instance.setLightCoords(submit.lightCoords());
        instance.setOverlayCoords(OverlayTexture.NO_OVERLAY);
        CustomGlint.Layer[] layers = trimGlint.layers();
        for (int layerIdx = 0; layerIdx < layers.length; layerIdx++) {
            for (int pass = 0, passes = EntityGlintRender.passCount(layers[layerIdx]); pass < passes; pass++) {
                cg_writeTrimGlint(bufferSource, CustomGlintRenderer.forItemTrimGlint(trimGlint, layerIdx, pass, trim),
                        EntityGlintRender.passColor(trimGlint, layerIdx, pass), submit, instance);
            }
        }
    }

    // One layer at a time, each through its own buffer to the end: a source whose types share one builder ends
    // a type's mesh when the next is asked for.
    private static void cg_writeTrimGlint(MultiBufferSource.BufferSource bufferSource, @Nullable RenderType rt, int color,
            SubmitNodeStorage.ItemSubmit submit, QuadInstance instance) {
        if (rt == null) return;
        VertexConsumer buffer = cg_buffer(bufferSource, rt);
        instance.setColor(color);
        for (BakedQuad quad : submit.quads()) {
            if (CustomGlintRenderer.isItemTrimSprite(quad.materialInfo().sprite())) {
                buffer.putBakedQuad(submit.pose(), quad, instance);
            }
        }
    }

    // The piece's own glint on an item with a trim glint: nothing on the trim's quads, and on the others a fan
    // of types masked off the trim, built per sprite (a leather piece has two under its trim).
    private static VertexConsumer cg_foilOffTrim(MultiBufferSource bufferSource, CustomGlint.Data glint) {
        List<BakedQuad> quads = cg_quads;
        int index = cg_quadIndex++;
        if (quads == null || index >= quads.size()) return CustomGlintRenderer.NO_OP_CONSUMER;
        TextureAtlasSprite sprite = quads.get(index).materialInfo().sprite();
        if (CustomGlintRenderer.isItemTrimSprite(sprite)) return CustomGlintRenderer.NO_OP_CONSUMER;
        if (sprite == cg_fanSprite && cg_fanReusable) return cg_fan;
        VertexConsumer consumer = applyGlint(bufferSource, glint, sprite, cg_trim);
        cg_fanSprite = consumer != null ? sprite : null;
        return consumer;
    }

    // This item's glint consumer, built at its first quad. Vanilla asks for the foil buffer once per quad, and
    // building ours per quad (a RenderType lookup per layer, the wrappers, a list and an array) was 36% of what a
    // frame of glinted items allocated and 40% of the level's CPU samples (JFR, world_glint: 3398 builds a frame
    // for 48 items). Render thread only; renderItem never nests.
    @Unique private static VertexConsumer cg_itemFan;
    // False when a layer's type could not get a builder of its own in this source: it then shares the source's
    // one builder, which the base quads' own getBuffer ends, so its consumer has to be asked for again per quad.
    @Unique private static boolean cg_fanReusable;

    // Wraps renderItem's call rather than injecting into getFoilBuffer: a cancellable inject allocates a
    // CallbackInfoReturnable per call, and the call is per quad (6 to 12% of a frame's allocation, JFR).
    @WrapOperation(
        method = "renderItem",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/feature/ItemFeatureRenderer;getFoilBuffer(Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/client/renderer/rendertype/RenderType;Lcom/mojang/blaze3d/vertex/PoseStack$Pose;)Lcom/mojang/blaze3d/vertex/VertexConsumer;"),
        require = 0
    )
    private VertexConsumer cg_onFoilBuffer(MultiBufferSource bufferSource, RenderType renderType,
            PoseStack.Pose foilDecalPose, Operation<VertexConsumer> original) {
        if (cg_itemFan != null) return cg_itemFan;
        long started = GlintProfiler.begin();
        VertexConsumer ours = cg_foilBuffer(bufferSource);
        GlintProfiler.end(GlintProfiler.Stat.ITEM_GLINT, started);
        return ours != null ? ours : original.call(bufferSource, renderType, foilDecalPose);
    }

    // Null leaves vanilla's own foil buffer in place.
    private static VertexConsumer cg_foilBuffer(MultiBufferSource bufferSource) {
        CustomGlint.Data glint = GlintCarrier.DRAW_GLINT.get();
        // Under an active shader pack our glint is drawn by the post-Iris overlay drain (queued in
        // cg_renderItemHead), never in-phase (an in-phase glint goes SOLID). Return a swallowing consumer so
        // vanilla's enchant foil is eaten here (our glint EATS it, never stacks) and nothing draws in-phase.
        if (glint != null && CustomGlintRenderer.isShaderPackActive()) {
            cg_itemFan = CustomGlintRenderer.NO_OP_CONSUMER;
            return CustomGlintRenderer.NO_OP_CONSUMER;
        }
        if (glint != null && cg_trim != null) return cg_foilOffTrim(bufferSource, glint);
        VertexConsumer consumer = applyGlint(bufferSource, glint, null, null);
        if (consumer != null && cg_fanReusable) cg_itemFan = consumer;
        return consumer;
    }

    /**
     * One consumer writing every glint layer, or null if there is no renderable glint.
     * The 26.1 glint shader ({@code customglint:core/glint_color}) tints the grayscale design by the
     * per-vertex {@code Color} attribute (there is no per-RenderType ColorModulator hook anymore), so
     * {@link CustomGlintRenderer.GlintLayerFan} writes each layer's vertices in the layer's animated colour.
     * Without this the design is drawn tinted white.
     */
    private static VertexConsumer applyGlint(MultiBufferSource buffer, CustomGlint.Data glint,
            @Nullable TextureAtlasSprite base, @Nullable TextureAtlasSprite trim) {
        if (glint == null) return null;

        CustomGlint.Layer[] layers = glint.layers();
        CustomGlintRenderer.GlintLayerFan fan = cg_fan;
        fan.clear();
        cg_fanReusable = true;
        // Off the shader path this draws the glint in-phase. Under a pack the foil-buffer hook returns the
        // swallowing NO_OP consumer before ever reaching here, so this loop is the non-pack path only.
        for (int layerIdx = 0; layerIdx < layers.length; layerIdx++) {
            for (int pass = 0, passes = EntityGlintRender.passCount(layers[layerIdx]); pass < passes; pass++) {
                RenderType rt = trim == null ? CustomGlintRenderer.forGlint(glint, layerIdx, true, pass)
                        : CustomGlintRenderer.forItemGlintOffTrim(glint, layerIdx, pass, base, trim);
                if (rt != null) fan.add(cg_buffer(buffer, rt), EntityGlintRender.passColor(glint, layerIdx, pass));
            }
        }
        // Alpha as given (A=0 is fully transparent): every colour source carries full alpha by default
        // (CustomGlint.color()/the named constants/the dye table all OR in 0xFF), so a 0 alpha byte only ever
        // comes from the editor's A slider and must NOT be forced opaque.
        return fan.isEmpty() ? null : fan;
    }

    // The one fan every item's glint is written through: built per item, its two arrays and itself were 5% of
    // what a frame of glinted items allocated (JFR, world_glint). Safe to share for the reason cg_itemFan is.
    @Unique private static final CustomGlintRenderer.GlintLayerFan cg_fan = new CustomGlintRenderer.GlintLayerFan();

    /**
     * Returns the buffer for a glint layer, first ensuring the layer's RenderType has its own
     * {@code ByteBufferBuilder} in the <em>actual</em> buffer source being drawn through. An immediate
     * {@code BufferSource} routes any RenderType not in {@code fixedBuffers} through one shared builder,
     * and requesting a second such type flushes the first, which silently dropped every glint layer
     * past the first (and differs between the world source and the GUI source). Giving each layer a
     * dedicated buffer lets them all accumulate and draw together.
     */
    private static VertexConsumer cg_buffer(MultiBufferSource buffer, RenderType rt) {
        // Registered with the renderer, so an evicted type's builder leaves this source too.
        if (buffer instanceof MultiBufferSource.BufferSource src) {
            CustomGlintRenderer.adoptFixedBuffer(src, rt);
            if (!GlintDrawBatch.sinks(src) && !src.fixedBuffers.containsKey(rt)) cg_fanReusable = false;
        } else {
            cg_fanReusable = false;
        }
        return buffer.getBuffer(rt);
    }
}
