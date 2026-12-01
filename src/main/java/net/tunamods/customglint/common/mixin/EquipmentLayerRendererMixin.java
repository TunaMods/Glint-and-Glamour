package net.tunamods.customglint.common.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.layers.EquipmentLayerRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.resources.model.EquipmentClientInfo;
import net.minecraft.client.resources.palette.PalettedTextureManager;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.client.ClientHooks;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.client.GlintFeatureRenderer;
import net.tunamods.customglint.common.client.GlintPipelines;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import javax.annotation.Nullable;
import java.util.List;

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
 * <p>Each glint layer/colour is queued as its own {@code GlintFeatureRenderer} node reusing the equipment
 * {@code model} that drew the armor. The node's colour becomes the model's per-vertex colour (read by
 * {@code customglint:core/glint_color}). Outline/glow is a separate later pass.
 *
 * <p>Vanilla submits each equipment layer at an order of its own, from {@code order} up, then the trim and the
 * trim's foil. The orders run one after another, each one's solid phase before the next one's, so the glint
 * goes at an order after every one vanilla can have used here: at order 0 it drew before the armor it
 * EQUAL-tests against and matched nothing.
 *
 * <p>A trimmed piece's own glint keeps off the trim's texels and its trim glint keeps to them (see
 * {@link GlintPipelines.TrimMask}), masked in the shader against the trim texture vanilla drew, in phase and
 * under a shader pack alike.
 */
@Mixin(EquipmentLayerRenderer.class)
public class EquipmentLayerRendererMixin {

    private static final String RENDER_LAYERS =
        "renderLayers(Lnet/minecraft/client/resources/model/EquipmentClientInfo$LayerType;"
            + "Lnet/minecraft/resources/ResourceKey;Lnet/minecraft/client/model/Model;"
            + "Ljava/lang/Object;Lnet/minecraft/world/item/ItemStack;"
            + "Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;"
            + "ILnet/minecraft/resources/Identifier;II)V";

    // The handle vanilla drew this call's trim with (its slot on the paletted trim atlas), for the masks at
    // RETURN. Cleared at HEAD, so a call that threw can't hand its trim to the next one.
    @Unique private PalettedTextureManager.Handle cg_trimHandle;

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

    @Inject(method = RENDER_LAYERS, at = @At("HEAD"), require = 0)
    @SuppressWarnings("rawtypes")
    private void cg_forgetTrim(EquipmentClientInfo.LayerType layerType, ResourceKey assetId, Model model,
            Object state, ItemStack itemStack, PoseStack poseStack, SubmitNodeCollector collector,
            int lightCoords, Identifier playerTextureOverride, int outlineColor, int order, CallbackInfo ci) {
        cg_trimHandle = null;
    }

    @ModifyExpressionValue(
        method = RENDER_LAYERS,
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/rendertype/RenderTypes;armorTrim(Lnet/minecraft/resources/Identifier;Z)Lnet/minecraft/client/renderer/rendertype/RenderType;"),
        require = 0
    )
    private RenderType cg_captureTrim(RenderType original, @Local PalettedTextureManager.Handle handle) {
        // A missing trim texture is fully opaque and would mask the whole piece, so it counts as no trim.
        cg_trimHandle = handle == null || MissingTextureAtlasSprite.getLocation().equals(handle.textureLocation())
                ? null : handle;
        return original;
    }

    @Inject(method = RENDER_LAYERS, at = @At("RETURN"), require = 0)
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void cg_equipmentGlint(EquipmentClientInfo.LayerType layerType, ResourceKey assetId, Model model,
            Object state, ItemStack itemStack, PoseStack poseStack, SubmitNodeCollector collector,
            int lightCoords, Identifier playerTextureOverride, int outlineColor, int order,
            CallbackInfo ci, @Local(ordinal = 0) List<?> layers) {
        PalettedTextureManager.Handle trimHandle = cg_trimHandle;
        cg_trimHandle = null;
        if (layers.isEmpty()) return;
        // One component fetch covers glint + both glow flags below (each accessor would otherwise re-fetch
        // the GlintState component), this fires per equipment layer per wearer per frame.
        var glintState = CustomGlint.readStateForRender(itemStack);
        CustomGlint.Data glint = glintState.data();
        CustomGlint.Data trimGlint = trimHandle != null ? CustomGlint.readTrim(itemStack) : null;
        // Elytra/capes (WINGS) are thin double-sided meshes AND the two folded wings overlap along the spine.
        // In phase the EQUAL depth test already keeps only the nearest surface, but the post-shader overlay
        // has no such test, so it gets a depth pre-pass (forWingDepthPrepass) + a LEQUAL wing pass, which
        // keeps the nearest surface per pixel and stops the additive glint doubling into a bright spine seam.
        // Back-face culling is NOT the answer here (it eats the mirrored wing's faces, killing the glint on
        // the underside), see the note on GlintPipelines.CHROMATIC_OVERLAY_WING. The wing glow also needs its
        // OWN isolated ring so it doesn't fuse into the wearer's body outline.
        boolean isWings = layerType == EquipmentClientInfo.LayerType.WINGS;
        // Past each layer's order, the trim's and the trim foil's.
        OrderedSubmitNodeCollector glintCollector = glint != null || trimGlint != null
                ? collector.order(order + layers.size() + 2) : null;

        if (glint != null) cg_drawGlint(glint, trimHandle != null ? CustomGlintRenderer.trimMask(trimHandle, false) : null,
                layerType, model, state, itemStack, poseStack, glintCollector, lightCoords, playerTextureOverride, layers, isWings);
        if (trimGlint != null) cg_drawGlint(trimGlint, CustomGlintRenderer.trimMask(trimHandle, true),
                layerType, model, state, itemStack, poseStack, glintCollector, lightCoords, playerTextureOverride, layers, false);

        // Glow outline, independent of the glint (a Glow-Trimmed armor piece with no glint still
        // outlines). Queued for the after-main-pass drain (the same mask + composite as entities).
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

    // One glint over the piece. trim, when the piece has one, keeps this glint off the trim (the piece's own
    // glint) or on it alone (the trim glint).
    @Unique
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void cg_drawGlint(CustomGlint.Data glint, @Nullable GlintPipelines.TrimMask trim,
            EquipmentClientInfo.LayerType layerType, Model model, Object state, ItemStack itemStack, PoseStack poseStack,
            OrderedSubmitNodeCollector collector, int lightCoords, Identifier playerTextureOverride, List<?> layers,
            boolean isWings) {
        CustomGlint.Layer[] gl = glint.layers();
        for (int layerIdx = 0; layerIdx < gl.length; layerIdx++) {
            int[] colors = EntityGlintRender.layerColors(gl[layerIdx]);
            // Under an active shader pack NOTHING draws in-phase correctly: Iris replaces our program, so
            // chromatic goes flat white (the reported elytra bug) and normal glint goes SOLID (opaque
            // gbuffer program). Queue BOTH for the post-Iris overlay drain, cut out against the equipment
            // texture. See EntityGlintRender.queueGlintOverlayModel / drainChromaticOverlays.
            boolean chroma = CustomGlint.isChromatic(gl[layerIdx]);
            if (CustomGlintRenderer.isShaderPackActive()) {
                Identifier tex = cg_equipTexture(layers, layerType, itemStack, playerTextureOverride);
                // Depth pre-pass RT for the two overlapping folded wings (null for flat armor); the drain
                // primes the isolated depth with it so the LEQUAL wing pass drops the farther wing.
                RenderType wingDepth = isWings && tex != null ? CustomGlintRenderer.forWingDepthPrepass(tex) : null;
                if (chroma) {
                    RenderType rt = tex == null ? null : trim != null
                            ? CustomGlintRenderer.forArmorGlintOverlay(glint, layerIdx, tex, trim)
                            : CustomGlintRenderer.forArmorGlintOverlay(glint, layerIdx, tex, isWings);
                    if (rt != null) EntityGlintRender.queueChromaticModel(model, state, poseStack.last(), rt, lightCoords, false, wingDepth);
                } else if (gl[layerIdx].simultaneous()) {
                    for (int i = 0; i < colors.length; i++) {
                        RenderType rt = tex == null ? null : cg_overlayNormal(glint, layerIdx, i, tex, isWings, trim);
                        if (rt != null) EntityGlintRender.queueGlintOverlayModel(model, state, poseStack.last(), rt, lightCoords,
                                CustomGlintRenderer.packAdjustedColor(glint, layerIdx, colors[i]), false, wingDepth);
                    }
                } else {
                    int color = CustomGlintRenderer.computeAnimatedColor(glint, layerIdx);
                    RenderType rt = tex == null ? null : cg_overlayNormal(glint, layerIdx, 0, tex, isWings, trim);
                    if (rt != null) EntityGlintRender.queueGlintOverlayModel(model, state, poseStack.last(), rt, lightCoords, color, false, wingDepth);
                }
            } else if (gl[layerIdx].simultaneous() && !chroma) {
                for (int i = 0; i < colors.length; i++) {
                    RenderType rt = CustomGlintRenderer.forArmorGlint(glint, layerIdx, i, trim);
                    if (rt != null) cg_submit(collector, model, state, poseStack, rt, lightCoords,
                            CustomGlintRenderer.packAdjustedColor(glint, layerIdx, colors[i]));
                }
            } else {
                int color = CustomGlintRenderer.computeAnimatedColor(glint, layerIdx);
                RenderType rt = CustomGlintRenderer.forArmorGlint(glint, layerIdx, 0, trim);
                if (rt != null) cg_submit(collector, model, state, poseStack, rt, lightCoords, color);
            }
        }
    }

    @Unique
    private static RenderType cg_overlayNormal(CustomGlint.Data glint, int layerIdx, int colorIdx, Identifier tex,
            boolean isWings, @Nullable GlintPipelines.TrimMask trim) {
        return trim != null ? CustomGlintRenderer.forArmorGlintOverlayNormal(glint, layerIdx, colorIdx, tex, trim)
                : CustomGlintRenderer.forArmorGlintOverlayNormal(glint, layerIdx, colorIdx, tex, isWings);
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
                ? playerTextureOverride : first.getTextureLocation(layerType);
        return ClientHooks.getArmorTexture(itemStack, layerType, first, tex);
    }

    // Alpha honored as written, as on items and entities: every color source carries an alpha byte (dye colors
    // are opaque), so a 0 alpha only comes from the editor's A slider and draws nothing, as in 1.20.1.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void cg_submit(OrderedSubmitNodeCollector collector, Model model, Object state, PoseStack poseStack,
            RenderType rt, int lightCoords, int argb) {
        GlintFeatureRenderer.submitModel(collector, model, state, poseStack, rt, lightCoords, OverlayTexture.NO_OVERLAY, argb);
    }
}
