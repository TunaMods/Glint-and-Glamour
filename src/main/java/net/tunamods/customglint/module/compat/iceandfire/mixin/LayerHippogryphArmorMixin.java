package net.tunamods.customglint.module.compat.iceandfire.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.LivingEntity;
import javax.annotation.Nullable;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;
import net.tunamods.customglint.module.compat.iceandfire.IceAndFireGlint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Standalone-only compat: LayerHippogriffSaddle renders armor / saddle / bridle / chest in one pass.
 * The armor branch (armor tier != 0) picks one of four solid textures (iron/gold/diamond/netherite) and
 * draws the parent hippogryph model with that texture; the armor carries its own glint. The saddle, bridle
 * and chest carry none. Under a glint every piece takes the type IceAndFireGlint.equipmentType gives it, which keeps
 * the mount's glint off them.
 *
 * Unlike dragon armor (per-part textures resolved at runtime, captured via @WrapOperation on
 * entityCutoutNoCull), hippogryph armor uses three pre-built RenderTypes built in the layer's
 * ctor. We resolve the texture directly from getArmor() rather than redirecting; the mapping is
 * stable and the texture paths are part of IaF's published assets.
 *
 * Glint mechanics identical to {@link LayerDragonArmorMixin}: the glint uses
 * {@link CustomGlintRenderer#forArmorGlint}, which masks to the armor texture's opaque texels via
 * EQUAL depth against the armorCutoutNoCull base draw (no stencil). See that mixin for the full
 * rationale (the parent body model shares depth with the armor mesh, so an EQUAL_DEPTH glint
 * without that cutout mask would paint glint onto the bare hippogryph too). The glow outline is
 * captured here by re-rendering the parent model against the armor texture: the IaF mount armor
 * renders through no vanilla layer, so the generic in-phase tee never reaches it.
 *
 * Armor ItemStack source: {@link MountArmorCache}. IaF's hippogryphInventory SimpleContainer
 * doesn't sync to clients (only the armor tier int does), so we sync the stack ourselves via
 * GlintMountArmorSyncPacket (server trigger: EntityHippogryphArmorSyncMixin from tick() with
 * change detection + StartTracking listener in IceAndFireCompat).
 */
@Pseudo
@Mixin(targets = "com.iafenvoy.iceandfire.render.entity.HippogryphEntityRenderer$LayerHippogriffSaddle", remap = false)
public class LayerHippogryphArmorMixin {

    // CE armor textures live under textures/entity/hippogryph/, NOT textures/models/. A wrong path
    // resolves to the missing-texture placeholder, which is fully opaque, so forArmorGlint's cutout
    // mask then passes over the entire model and the glint covers the whole hippogryph instead of
    // just the armor. Confirmed via unzip -l on iceandfire-2.0-beta.17.jar.
    private static final ResourceLocation CG_TEX_IRON =
            ResourceLocation.fromNamespaceAndPath("iceandfire", "textures/entity/hippogryph/armor_iron.png");
    private static final ResourceLocation CG_TEX_GOLD =
            ResourceLocation.fromNamespaceAndPath("iceandfire", "textures/entity/hippogryph/armor_gold.png");
    private static final ResourceLocation CG_TEX_DIAMOND =
            ResourceLocation.fromNamespaceAndPath("iceandfire", "textures/entity/hippogryph/armor_diamond.png");
    private static final ResourceLocation CG_TEX_NETHERITE =
            ResourceLocation.fromNamespaceAndPath("iceandfire", "textures/entity/hippogryph/armor_netherite.png");

    // The saddle layer redraws the whole hippogryph model once per equipment piece (saddle, bridle, chest, and
    // the armor tier) through the wrapped buffer, so the mount's own entity glint fanned onto every one of them,
    // painting glint over the saddle and chest that don't carry it. Unwrap so those equipment draws render plain;
    // the armor's own glint is re-added below through the unwrapped buffer, and the body keeps its glint from the
    // main renderer. No-op when the mount has no entity glint (the buffer isn't wrapped then).
    @WrapOperation(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILcom/iafenvoy/iceandfire/entity/HippogryphEntity;FFFFFF)V",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/client/renderer/MultiBufferSource;getBuffer(Lnet/minecraft/client/renderer/RenderType;)Lcom/mojang/blaze3d/vertex/VertexConsumer;"),
            require = 0)
    private VertexConsumer cg_unwrapEquipment(MultiBufferSource src, RenderType rt,
            Operation<VertexConsumer> original) {
        LivingEntity mount = CG_MOUNT.get();
        RenderType type = mount == null ? rt : IceAndFireGlint.equipmentType(mount, armorTexture(mount), CG_EQUIPMENT, src, rt);
        return original.call(EntityGlintRender.unwrap(src), type);
    }

    // The mount being drawn, for the getBuffer wrap above; null outside the layer's render.
    private static final ThreadLocal<LivingEntity> CG_MOUNT = new ThreadLocal<>();

    @Inject(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILcom/iafenvoy/iceandfire/entity/HippogryphEntity;FFFFFF)V",
            at = @At("HEAD"), require = 0)
    private void cg_mount(PoseStack pose, MultiBufferSource buffer, int light,
            @Coerce LivingEntity entity, float a, float b, float c, float d, float e, float f,
            CallbackInfo ci) {
        CG_MOUNT.set(CustomGlintRenderer.IN_OUTLINE.get() ? null : entity);
    }

    @Inject(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILcom/iafenvoy/iceandfire/entity/HippogryphEntity;FFFFFF)V",
            at = @At("RETURN"), require = 0)
    private void cg_apply(PoseStack pose, MultiBufferSource buffer, int light,
            @Coerce LivingEntity entity, float a, float b, float c, float d, float e, float f,
            CallbackInfo ci) {
        CG_MOUNT.set(null);
        if (CustomGlintRenderer.IN_OUTLINE.get()) return;
        IceAndFireGlint.applyMountEquipment(this, entity, armorTexture(entity), pose, buffer, light);
    }

    @Nullable
    private static ResourceLocation armorTexture(LivingEntity entity) {
        return switch (IceAndFireGlint.armorTier(entity)) {
            case 1 -> CG_TEX_IRON;
            case 2 -> CG_TEX_GOLD;
            case 3 -> CG_TEX_DIAMOND;
            case 4 -> CG_TEX_NETHERITE;
            default -> null;
        };
    }

    // as the layer's constructor builds them
    private static final IceAndFireGlint.MountTextures CG_EQUIPMENT = new IceAndFireGlint.MountTextures(
            ResourceLocation.fromNamespaceAndPath("iceandfire", "textures/entity/hippogryph/saddle.png"),
            ResourceLocation.fromNamespaceAndPath("iceandfire", "textures/entity/hippogryph/bridle.png"),
            ResourceLocation.fromNamespaceAndPath("iceandfire", "textures/entity/hippogryph/chest.png"));
}
