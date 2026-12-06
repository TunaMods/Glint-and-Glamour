package net.tunamods.customglint.module.compat.iceandfire.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.LivingEntity;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.module.compat.iceandfire.client.IceAndFireArmorGlint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hippocampus armor (vanilla HorseArmorItem variants) is drawn by IaF's LayerHippocampusSaddle, not vanilla
 * HorseArmorLayer, so HorseArmorLayerMixin never fires for it. The pieces and the armor's glint and glow are handled
 * as for the hippogryph (LayerHippogryphArmorMixin).
 */
@Pseudo
@Mixin(targets = "com.github.alexthe666.iceandfire.client.render.entity.RenderHippocampus$LayerHippocampusSaddle", remap = false)
public class LayerHippocampusArmorMixin {

    private static final ResourceLocation CG_TEX_IRON =
            new ResourceLocation("iceandfire", "textures/models/hippocampus/armor_iron.png");
    private static final ResourceLocation CG_TEX_GOLD =
            new ResourceLocation("iceandfire", "textures/models/hippocampus/armor_gold.png");
    private static final ResourceLocation CG_TEX_DIAMOND =
            new ResourceLocation("iceandfire", "textures/models/hippocampus/armor_diamond.png");
    // as the layer's constructor builds them (javap of 2.1.13)
    private static final ResourceLocation CG_SADDLE =
            new ResourceLocation("iceandfire", "textures/models/hippocampus/saddle.png");
    private static final ResourceLocation CG_BRIDLE =
            new ResourceLocation("iceandfire", "textures/models/hippocampus/bridle.png");
    private static final ResourceLocation CG_CHEST =
            new ResourceLocation("iceandfire", "textures/models/hippocampus/chest.png");

    // The mount being drawn, for the getBuffer wraps; null outside the layer's render and in the glow capture's
    // re-render. Render thread only.
    private static LivingEntity cg_mount;

    @Inject(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILcom/github/alexthe666/iceandfire/entity/EntityHippocampus;FFFFFF)V",
            at = @At("HEAD"), require = 0)
    private void cg_mount(PoseStack pose, MultiBufferSource buffer, int light,
            @Coerce LivingEntity entity, float a, float b, float c, float d, float e, float f,
            CallbackInfo ci) {
        cg_mount = CustomGlintRenderer.IN_OUTLINE.get() ? null : entity;
    }

    // Dual SRG/named pair because class-level remap=false leaves vanilla method descriptors as written.
    @WrapOperation(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILcom/github/alexthe666/iceandfire/entity/EntityHippocampus;FFFFFF)V",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/client/renderer/MultiBufferSource;m_6299_(Lnet/minecraft/client/renderer/RenderType;)Lcom/mojang/blaze3d/vertex/VertexConsumer;"),
            require = 0)
    private VertexConsumer cg_equipment_srg(MultiBufferSource src, RenderType rt, Operation<VertexConsumer> original) {
        return original.call(EntityGlintRender.unwrap(src), cg_type(src, rt));
    }

    @WrapOperation(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILcom/github/alexthe666/iceandfire/entity/EntityHippocampus;FFFFFF)V",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/client/renderer/MultiBufferSource;getBuffer(Lnet/minecraft/client/renderer/RenderType;)Lcom/mojang/blaze3d/vertex/VertexConsumer;"),
            require = 0)
    private VertexConsumer cg_equipment_named(MultiBufferSource src, RenderType rt, Operation<VertexConsumer> original) {
        return original.call(EntityGlintRender.unwrap(src), cg_type(src, rt));
    }

    private static RenderType cg_type(MultiBufferSource src, RenderType rt) {
        LivingEntity mount = cg_mount;
        if (mount == null) return rt;
        return IceAndFireArmorGlint.equipmentType(mount,
                IceAndFireArmorGlint.tierTexture(mount, CG_TEX_IRON, CG_TEX_GOLD, CG_TEX_DIAMOND),
                CG_SADDLE, CG_BRIDLE, CG_CHEST, src, rt);
    }

    @Inject(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILcom/github/alexthe666/iceandfire/entity/EntityHippocampus;FFFFFF)V",
            at = @At("RETURN"), require = 0)
    private void cg_apply(PoseStack pose, MultiBufferSource buffer, int light,
            @Coerce LivingEntity entity, float a, float b, float c, float d, float e, float f,
            CallbackInfo ci) {
        cg_mount = null;
        IceAndFireArmorGlint.drawTieredMountArmor(this, entity, pose, buffer, light,
                CG_TEX_IRON, CG_TEX_GOLD, CG_TEX_DIAMOND);
    }
}
