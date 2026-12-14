package net.tunamods.customglint.common.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.layers.EquipmentLayerRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.EquipmentClientInfo;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.client.ClientHooks;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlintPipelines;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import javax.annotation.Nullable;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Custom per-equipment glint, drawn in the 26.1 deferred submit-node pipeline.
 *
 * <p><b>26.1 unified all equipment rendering through {@link EquipmentLayerRenderer#renderLayers}.</b>
 * The old dedicated layers ({@code HumanoidArmorLayer}, {@code ElytraLayer}, {@code HorseArmorLayer})
 * no longer draw directly, humanoid armor ({@code HumanoidArmorLayer}), elytra/capes
 * ({@code WingsLayer}, {@code LayerType.WINGS}), and barding/animal armor
 * ({@code SimpleEquipmentLayer}, {@code LayerType.HORSE_BODY}/{@code WOLF_BODY}/…) all funnel into this
 * one method, and every layer is submitted with {@code RenderTypes.armorCutoutNoCull} (EQUAL depth +
 * {@code VIEW_OFFSET_Z_LAYERING}). So a single mixin here replaces the three old layer mixins, and the
 * dedicated horse-armor {@code NO_LAYERING} path the 1.21.1 build used for barding is gone from the armor
 * side, {@link CustomGlintRenderer#forArmorGlint} (VIEW_OFFSET_Z) is correct for every equipment layer here.
 * (The {@code NO_LAYERING} render state itself still exists in {@link CustomGlintRenderer#forEntityBodyGlint},
 * which now backs entity-body draws rather than barding.) The {@code WingsLayer} {@code (0,0,0.125)} elytra offset
 * is already on the {@code PoseStack} by the time {@code renderLayers} runs, so our glint inherits it.
 *
 * <p>Each glint layer/colour is queued as its own {@code submitModel} node reusing the equipment
 * {@code model} that drew the armor. The node's {@code tintedColor} becomes the model's per-vertex
 * colour (read by {@code customglint:core/glint_color}); the deferred {@code ModelFeatureRenderer}
 * draws each RenderType in its own serialized batch, so the per-layer shared-buffer flush that bit the
 * item path does not apply here. Outline/glow is a separate later pass; these nodes pass outlineColor 0.
 */
@Mixin(EquipmentLayerRenderer.class)
public class EquipmentLayerRendererMixin {

    private static final String RENDER_LAYERS =
        "renderLayers(Lnet/minecraft/client/resources/model/EquipmentClientInfo$LayerType;"
            + "Lnet/minecraft/resources/ResourceKey;Lnet/minecraft/client/model/Model;"
            + "Ljava/lang/Object;Lnet/minecraft/world/item/ItemStack;"
            + "Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;"
            + "ILnet/minecraft/resources/Identifier;II)V";

    /**
     * Suppresses vanilla's enchantment foil ({@code armorEntityGlint}) on a piece that carries our own
     * glint, so the two don't stack, our glint replaces the look, matching the item path.
     */
    @ModifyExpressionValue(
        method = RENDER_LAYERS,
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/item/ItemStack;hasFoil()Z"),
        require = 0
    )
    private boolean cg_suppressVanillaFoil(boolean original, @Local(argsOnly = true) ItemStack itemStack) {
        return original && CustomGlint.readForRender(itemStack) == null;
    }

    // The trim sprite vanilla drew this piece's trim with, captured from its trim sprite lookup (the one
    // Function.apply in renderLayers that answers a sprite; the other answers the layer texture). Null when the
    // piece has no trim, or for a layer type vanilla draws no trim on. Render thread only.
    @Unique
    private TextureAtlasSprite cg_trimSprite;

    @Inject(method = RENDER_LAYERS, at = @At("HEAD"), require = 0)
    @SuppressWarnings("rawtypes")
    private void cg_clearTrimSprite(EquipmentClientInfo.LayerType layerType, ResourceKey assetId, Model model,
            Object state, ItemStack itemStack, PoseStack poseStack, SubmitNodeCollector collector,
            int lightCoords, Identifier playerTextureOverride, int outlineColor, int order, CallbackInfo ci) {
        GlintProfiler.enter(GlintProfiler.Stat.ARMOR_PIECE);
        cg_trimSprite = null;
    }

    @ModifyExpressionValue(
        method = RENDER_LAYERS,
        at = @At(value = "INVOKE", target = "Ljava/util/function/Function;apply(Ljava/lang/Object;)Ljava/lang/Object;"),
        require = 0
    )
    private Object cg_captureTrimSprite(Object original) {
        if (original instanceof TextureAtlasSprite sprite) cg_trimSprite = sprite;
        return original;
    }

    @Inject(method = RENDER_LAYERS, at = @At("RETURN"), require = 0)
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void cg_equipmentGlint(EquipmentClientInfo.LayerType layerType, ResourceKey assetId, Model model,
            Object state, ItemStack itemStack, PoseStack poseStack, SubmitNodeCollector collector,
            int lightCoords, Identifier playerTextureOverride, int outlineColor, int order,
            CallbackInfo ci, @Local(ordinal = 0) List<?> layers) {
        long started = GlintProfiler.begin();
        cg_glintLayers(layerType, assetId, model, state, itemStack, poseStack, collector, lightCoords, playerTextureOverride,
                order, layers);
        GlintProfiler.end(GlintProfiler.Stat.ARMOR_GLINT, started);
        GlintProfiler.exit(GlintProfiler.Stat.ARMOR_PIECE);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void cg_glintLayers(EquipmentClientInfo.LayerType layerType, ResourceKey assetId, Model model, Object state,
            ItemStack itemStack, PoseStack poseStack, SubmitNodeCollector collector, int lightCoords, Identifier playerTextureOverride,
            int order, List<?> layers) {
        if (layers.isEmpty()) return;
        // One component fetch covers glint + both glow flags below (each accessor would otherwise re-fetch
        // the GlintState component), this fires per equipment layer per wearer per frame.
        var glintState = CustomGlint.readStateForRender(itemStack);
        CustomGlint.Data glint = glintState.data();
        // Elytra/capes (WINGS) are thin double-sided meshes AND the two folded wings overlap along the spine.
        // In phase the EQUAL depth test already keeps only the nearest surface, but the post-shader overlay
        // has no such test, so it gets a depth pre-pass (forWingDepthPrepass) + a LEQUAL wing pass, which
        // keeps the nearest surface per pixel and stops the additive glint doubling into a bright spine seam.
        // Back-face culling is NOT the answer here (it eats the mirrored wing's faces, killing the glint on
        // the underside), see the note on GlintPipelines.CHROMATIC_OVERLAY_WING. The wing glow also needs its
        // OWN isolated ring so it doesn't fuse into the wearer's body outline.
        boolean isWings = layerType == EquipmentClientInfo.LayerType.WINGS;

        // A trim with a glint of its own keeps the piece's glint off it, and its glint goes on the trim alone. Both
        // are masked against the trim sprite, see CustomGlintRenderer.forArmorGlint. A trim without one takes the
        // piece's glint like the rest of the piece, as it does on the item.
        TextureAtlasSprite trim = CustomGlint.hasTrim(itemStack) ? cg_trimSprite(cg_trimSprite) : null;
        if (glint != null) {
            cg_drawGlint(glint, trim == null ? GlintPipelines.TRIM_NONE : GlintPipelines.TRIM_EXCLUDE, trim, layers,
                    layerType, assetId, model, state, itemStack, poseStack, collector, lightCoords,
                    playerTextureOverride, isWings);
        }
        if (trim != null) {
            CustomGlint.Data trimGlint = CustomGlint.readTrim(itemStack);
            if (trimGlint != null) {
                cg_drawGlint(trimGlint, GlintPipelines.TRIM_ONLY, trim, layers, layerType, assetId, model, state,
                        itemStack, poseStack, collector, lightCoords, playerTextureOverride, isWings);
            }
        }

        // Glow outline, independent of the glint (a Glow-Trimmed armor piece with no glint still
        // outlines). Queued for the AfterWeather drain (the same mask + composite as entities).
        // The first layer's texture drives the silhouette alpha-discard so the ring follows the real
        // armor shape; the model + state are re-posed via setupAnim at drain (matching the armor body
        // draw), so multi-wearer scenes don't share a stale pose. Covers humanoid armor, elytra/capes
        // (WINGS), and barding (HORSE_BODY/WOLF_BODY), all funnel through renderLayers.
        boolean glowing = glintState.glowing();
        int[] glowColors = glintState.glowColors();
        if (glowing || glowColors.length > 0) {
            Identifier tex = cg_equipTexture(layers, layerType, itemStack, playerTextureOverride);
            if (tex != null) {
                EntityGlintRender.queueArmorOutline(model, state, poseStack.last(), tex, lightCoords,
                        glint, glowing, glowColors, glintState.glowSpeed(), glintState.glowInterp(), isWings);
            }
        }
    }

    // A missing sprite is fully opaque and would mask the whole piece, so it counts as no trim.
    @Nullable
    private static TextureAtlasSprite cg_trimSprite(@Nullable TextureAtlasSprite sprite) {
        if (sprite == null || MissingTextureAtlasSprite.getLocation().equals(sprite.contents().name())) return null;
        return sprite;
    }

    // Every layer of glint, in phase or queued for the post-Iris overlay. trimMask and trim mask it to, or off,
    // the piece's trim.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void cg_drawGlint(CustomGlint.Data glint, int trimMask, @Nullable TextureAtlasSprite trim,
            List<?> layers, EquipmentClientInfo.LayerType layerType, ResourceKey assetId, Model model, Object state,
            ItemStack itemStack, PoseStack poseStack, SubmitNodeCollector collector, int lightCoords,
            Identifier playerTextureOverride, boolean isWings) {
        CustomGlint.Layer[] gl = glint.layers();
        // Under an active shader pack NOTHING draws in-phase correctly: Iris replaces our program, so
        // chromatic goes flat white (the reported elytra bug) and normal glint goes SOLID (opaque
        // gbuffer program). Queue BOTH for the post-Iris overlay drain, cut out against the equipment
        // texture. See EntityGlintRender.queueGlintOverlayModel / drainChromaticOverlays.
        boolean pack = CustomGlintRenderer.isShaderPackActive();
        Identifier tex = pack ? cg_equipTexture(layers, layerType, itemStack, playerTextureOverride) : null;
        if (pack && tex == null) return;
        // Depth pre-pass RT for the two overlapping folded wings (null for flat armor); the drain
        // primes the isolated depth with it so the LEQUAL wing pass drops the farther wing.
        RenderType wingDepth = pack && isWings ? CustomGlintRenderer.forWingDepthPrepass(tex) : null;
        for (int layerIdx = 0; layerIdx < gl.length; layerIdx++) {
            int[] colors = EntityGlintRender.layerColors(gl[layerIdx]);
            boolean chroma = CustomGlint.isChromatic(gl[layerIdx]);
            if (pack) {
                if (chroma) {
                    RenderType rt = CustomGlintRenderer.forArmorGlintOverlay(glint, layerIdx, tex, isWings, trimMask, trim);
                    if (rt != null) EntityGlintRender.queueChromaticModel(model, state, poseStack.last(), rt, lightCoords, false, wingDepth);
                } else if (gl[layerIdx].simultaneous()) {
                    for (int i = 0; i < colors.length; i++) {
                        RenderType rt = CustomGlintRenderer.forArmorGlintOverlayNormal(glint, layerIdx, i, tex, isWings, trimMask, trim);
                        if (rt != null) EntityGlintRender.queueGlintOverlayModel(model, state, poseStack.last(), rt, lightCoords,
                                CustomGlintRenderer.packAdjustedColor(glint, layerIdx, colors[i]), false, wingDepth);
                    }
                } else {
                    int color = CustomGlintRenderer.computeAnimatedColor(glint, layerIdx);
                    RenderType rt = CustomGlintRenderer.forArmorGlintOverlayNormal(glint, layerIdx, 0, tex, isWings, trimMask, trim);
                    if (rt != null) EntityGlintRender.queueGlintOverlayModel(model, state, poseStack.last(), rt, lightCoords, color, false, wingDepth);
                }
            } else if (gl[layerIdx].simultaneous() && !chroma) {
                for (int i = 0; i < colors.length; i++) {
                    RenderType rt = CustomGlintRenderer.forArmorGlint(glint, layerIdx, i, trimMask, trim);
                    if (rt != null) cg_submit(collector, model, state, poseStack, rt, lightCoords,
                            CustomGlintRenderer.packAdjustedColor(glint, layerIdx, colors[i]));
                }
            } else {
                int color = CustomGlintRenderer.computeAnimatedColor(glint, layerIdx);
                RenderType rt = CustomGlintRenderer.forArmorGlint(glint, layerIdx, 0, trimMask, trim);
                if (rt != null) cg_submit(collector, model, state, poseStack, rt, lightCoords, color);
            }
        }
    }

    /** The equipment layer's resolved texture (player-skin override, then the layer's own texture, then the
     *  Forge armor-texture hook for modded armor). Its alpha drives the cutout silhouette for both the glow
     *  outline and the post-Iris chromatic overlay. Returns null when the ordinal-captured {@code layers}
     *  local doesn't hold {@link EquipmentClientInfo.Layer}s, so a rebound {@code @Local(ordinal=0)} degrades
     *  the cosmetic passes instead of throwing on the render thread. */
    private static Identifier cg_equipTexture(List<?> layers, EquipmentClientInfo.LayerType layerType,
            ItemStack itemStack, Identifier playerTextureOverride) {
        if (layers.isEmpty() || !(layers.get(0) instanceof EquipmentClientInfo.Layer first)) return null;
        Identifier tex = first.usePlayerTexture() && playerTextureOverride != null
                ? playerTextureOverride : cg_layerTexture(first, layerType);
        return ClientHooks.getArmorTexture(itemStack, layerType, first, tex);
    }

    // Layer.getTextureLocation builds its Identifier on every call. Vanilla memoizes it inside the renderer; this
    // asks once per glowing piece per frame, and per glinted one under a shader pack.
    @Unique private static final Map<EquipmentClientInfo.Layer, Identifier[]> cg_layerTextures = new HashMap<>();

    @Unique
    private static Identifier cg_layerTexture(EquipmentClientInfo.Layer layer, EquipmentClientInfo.LayerType layerType) {
        Identifier[] byType = cg_layerTextures.computeIfAbsent(layer,
                l -> new Identifier[EquipmentClientInfo.LayerType.values().length]);
        Identifier texture = byType[layerType.ordinal()];
        if (texture == null) byType[layerType.ordinal()] = texture = layer.getTextureLocation(layerType);
        return texture;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void cg_submit(SubmitNodeCollector collector, Model model, Object state, PoseStack poseStack,
            RenderType rt, int lightCoords, int argb) {
        // Alpha as given, as on every glint path: a color's alpha scales its brightness, so 0 is invisible.
        collector.submitModel(model, state, poseStack, rt, lightCoords, OverlayTexture.NO_OVERLAY,
                argb, null, 0, null);
    }
}
