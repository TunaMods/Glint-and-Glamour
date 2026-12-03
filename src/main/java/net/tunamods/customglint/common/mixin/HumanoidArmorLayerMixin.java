package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.entity.layers.HumanoidArmorLayer;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.armortrim.ArmorTrim;
import net.minecraftforge.client.ForgeHooksClient;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;

/** Intercepts renderArmorPiece at RETURN to draw custom glint and (if glowing) stencil outline on vanilla + modded armor. Dual SRG/named targets, require=0 on both. */
@Mixin(HumanoidArmorLayer.class)
public class HumanoidArmorLayerMixin {

    /** SRG target: injects at RETURN of renderArmorPiece in obfuscated environments. */
    @Inject(method = "m_117118_", at = @At("RETURN"), require = 0)
    private void cg_armorGlint_srg(PoseStack pPoseStack, MultiBufferSource pBuffer,
            LivingEntity pLivingEntity, EquipmentSlot pSlot, int pPackedLight,
            HumanoidModel pModel, CallbackInfo ci) {
        applyArmorGlint((HumanoidArmorLayer<?, ?, ?>) (Object) this,
                pPoseStack, pBuffer, pLivingEntity, pSlot, pPackedLight, pModel);
        GlintProfiler.exit(GlintProfiler.Stat.ARMOR_PIECE);
    }

    @Inject(
        method = "renderArmorPiece(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/entity/EquipmentSlot;ILnet/minecraft/client/model/HumanoidModel;)V",
        at = @At("RETURN"), require = 0, remap = false
    )
    private void cg_armorGlint_named(PoseStack pPoseStack, MultiBufferSource pBuffer,
            LivingEntity pLivingEntity, EquipmentSlot pSlot, int pPackedLight,
            HumanoidModel pModel, CallbackInfo ci) {
        applyArmorGlint((HumanoidArmorLayer<?, ?, ?>) (Object) this,
                pPoseStack, pBuffer, pLivingEntity, pSlot, pPackedLight, pModel);
        GlintProfiler.exit(GlintProfiler.Stat.ARMOR_PIECE);
    }

    private static void applyArmorGlint(HumanoidArmorLayer<?, ?, ?> layer,
            PoseStack poseStack, MultiBufferSource buffer,
            LivingEntity entity, EquipmentSlot slot, int packedLight, HumanoidModel model) {
        ItemStack stack = entity.getItemBySlot(slot);
        if (stack.isEmpty() || !(stack.getItem() instanceof ArmorItem armor)) return;
        // Vanilla draws nothing for a piece outside its own slot (a chestplate /item-replaced onto the head), so
        // there is no armor for a glint, trim cover or glow ring to sit on.
        if (armor.getEquipmentSlot() != slot) return;
        CustomGlint.Data glint = CustomGlint.readCached(stack);
        CustomGlint.Data trimGlint = CustomGlint.readTrimCached(stack);
        boolean glowing = CustomGlint.isGlowing(stack);
        if (glint == null && trimGlint == null && !glowing) return;
        long started = GlintProfiler.begin();

        Model rendererModel = ForgeHooksClient.getArmorModel(entity, stack, slot, model);
        // A modded IClientItemExtensions.getArmorModel override can return null.
        if (rendererModel == null) rendererModel = model;

        // The piece's own glint never shows on its trim: the trim is drawn again over it (forTrimCover), and a
        // trim glint goes on that cover alone.
        TextureAtlasSprite trimSprite = (glint != null || trimGlint != null) && !CustomGlintRenderer.isInShadowPass()
                ? trimSprite(entity, stack, armor, slot) : null;
        boolean late = trimSprite != null && CustomGlintRenderer.isShaderPackActive();
        // Through the entity glint wrapper, so a wearer with a glint of its own still gets the flushes below. Our
        // types and the trims sheet pass that wrapper straight through to this source.
        MultiBufferSource.BufferSource batched =
                EntityGlintRender.unwrap(buffer) instanceof MultiBufferSource.BufferSource bs ? bs : null;
        if (glint != null) {
            List<RenderType> drawn = drawGlint(glint, false, late, buffer, poseStack, packedLight, rendererModel);
            // This glint waits in fixed buffers until the entity batch ends; it has to be down before the cover.
            if (trimSprite != null && batched != null) for (RenderType rt : drawn) batched.endBatch(rt);
        }
        if (trimSprite != null) {
            RenderType cover = CustomGlintRenderer.forTrimCover();
            // Vanilla's trim waits in its fixed buffer too; the cover has to land over it, not under it.
            if (batched != null) batched.endBatch(Sheets.armorTrimsSheet());
            rendererModel.renderToBuffer(poseStack, trimSprite.wrap(buffer.getBuffer(cover)), packedLight,
                    OverlayTexture.NO_OVERLAY, 1.0f, 1.0f, 1.0f, 1.0f);
            if (batched != null) batched.endBatch(cover);
            if (trimGlint != null) {
                List<RenderType> drawn = drawGlint(trimGlint, true, true, buffer, poseStack, packedLight, rendererModel);
                // Drawn now, under the same state as the cover its EQUAL test matches. First Person Model draws the
                // local player outside the entity loop (at a checkPoseStack call in renderLevel), and a trim glint
                // left for the batch flush never showed on that player.
                if (batched != null) for (RenderType rt : drawn) batched.endBatch(rt);
            }
        }

        // Glow outline: re-render the resolved armor model into the glow mask, traced against the real armor
        // texture (Forge's getArmorResource covers modded armor). Shares the wearer's outline id (identity =
        // entity), so body + every armor piece compose as ONE ring. CAT_ARMOR picks the armor ring thickness.
        if (glowing) {
            ResourceLocation tex = null;
            try {
                tex = ((HumanoidArmorLayer<?, ?, ?>) layer).getArmorResource(entity, stack, slot, null);
            } catch (Throwable ignored) {
                // Non-standard layer / renamed Forge hook → skip the glow outline rather than crash.
            }
            if (tex != null) {
                EntityGlintRender.captureModelSilhouette(entity, rendererModel, tex, poseStack, packedLight,
                        CustomGlintRenderer.resolveGlowColor(stack), GlowOutlineRenderer.CAT_ARMOR);
            }
        }
    }

    // Returns the render types it drew into, so a caller can flush them.
    private static List<RenderType> drawGlint(CustomGlint.Data glint, boolean trim, boolean late, MultiBufferSource buffer,
            PoseStack poseStack, int packedLight, Model rendererModel) {
        CustomGlint.Layer[] layers = glint.layers();
        float[] buf = CustomGlintRenderer.COLOR_BUF.get();
        List<RenderType> types = new ArrayList<>();
        List<VertexConsumer> list = new ArrayList<>();
        for (int layerIdx = 0; layerIdx < layers.length; layerIdx++) {
            if (CustomGlint.isChromatic(layers[layerIdx])) {
                RenderType crt = trim ? CustomGlintRenderer.forChromaticTrimGlint(glint, layerIdx)
                        : CustomGlintRenderer.forChromaticArmorGlint(glint, layerIdx, late);
                if (crt != null) {
                    types.add(crt);
                    list.add(CustomGlintRenderer.chromaticWorldBuffer(buffer, crt));
                }
                continue;
            }
            int[] colors = layers[layerIdx].colors();
            if (layers[layerIdx].simultaneous()) {
                for (int i = 0; i < colors.length; i++) {
                    CustomGlintRenderer.fillPremul(buf, colors[i]);
                    RenderType rt = trim ? CustomGlintRenderer.forTrimGlint(glint, layerIdx, buf, i)
                            : CustomGlintRenderer.forArmorGlint(glint, layerIdx, buf, i, late);
                    if (rt != null) {
                        types.add(rt);
                        list.add(buffer.getBuffer(rt));
                    }
                }
            } else {
                CustomGlintRenderer.fillPremul(buf, CustomGlintRenderer.computeAnimatedColor(glint, layerIdx));
                RenderType rt = trim ? CustomGlintRenderer.forTrimGlint(glint, layerIdx, buf, 0)
                        : CustomGlintRenderer.forArmorGlint(glint, layerIdx, buf, 0, late);
                if (rt != null) {
                    types.add(rt);
                    list.add(buffer.getBuffer(rt));
                }
            }
        }
        if (list.isEmpty()) return types;
        VertexConsumer combined = list.size() == 1 ? list.get(0) : VertexMultiConsumer.create(list.toArray(new VertexConsumer[0]));
        rendererModel.renderToBuffer(poseStack, combined, packedLight, OverlayTexture.NO_OVERLAY, 1.0f, 1.0f, 1.0f, 1.0f);
        return types;
    }

    // The sprite vanilla's renderTrim draws this piece's trim with, or null when it has no trim. Leggings use
    // the inner texture, as in HumanoidArmorLayer.usesInnerModel. A missing sprite is fully opaque and would
    // mask the whole piece, so it counts as no trim.
    @Nullable
    private static TextureAtlasSprite trimSprite(LivingEntity entity, ItemStack stack, ArmorItem armor, EquipmentSlot slot) {
        ArmorTrim trim = ArmorTrim.getTrim(entity.level().registryAccess(), stack).orElse(null);
        if (trim == null) return null;
        ResourceLocation tex = slot == EquipmentSlot.LEGS ? trim.innerTexture(armor.getMaterial()) : trim.outerTexture(armor.getMaterial());
        TextureAtlasSprite sprite = Minecraft.getInstance().getModelManager().getAtlas(Sheets.ARMOR_TRIMS_SHEET).getSprite(tex);
        return MissingTextureAtlasSprite.getLocation().equals(sprite.contents().name()) ? null : sprite;
    }

}
