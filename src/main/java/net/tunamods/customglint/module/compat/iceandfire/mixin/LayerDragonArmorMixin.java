package net.tunamods.customglint.module.compat.iceandfire.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;
import net.tunamods.customglint.module.compat.iceandfire.client.IceAndFireArmorGlint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * LayerDragonArmor composes one layered texture per dragon type and armor set and draws the dragon model once through
 * entityTranslucent. That call is wrapped to capture the texture and draw through armorCutoutNoCull on the unwrapped
 * buffer instead; at RETURN the model is drawn again with the glint and a ring.
 *
 * <p>The armor is the dragon's own model at the same depth, so a glinted dragon's body glint would fan onto the armor
 * draw and an EQUAL body glint would cover it. armorCutoutNoCull's polygon offset puts the armor in front, and
 * forArmorGlint (EQUAL with the same offset) lands only where the cutout armor wrote depth: the armor texture's alpha
 * is the mask, with no stencil. The first slot with a glint, HEAD to FEET, supplies the glint and the ring colour.
 */
@Pseudo
@Mixin(targets = "com.github.alexthe666.iceandfire.client.render.entity.layer.LayerDragonArmor", remap = false)
public class LayerDragonArmorMixin {

    private static final ThreadLocal<ResourceLocation> CG_TEX = new ThreadLocal<>();
    private static final EquipmentSlot[] CG_SLOTS = {
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
    };

    // Clear any texture left over from a previous render that threw between the capture wrap and the
    // RETURN inject, otherwise the next armorless dragon (whose render never hits the wrap) would read a
    // stale CG_TEX and draw a spurious glint/outline. HEAD always runs before the wrap.
    @Inject(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILcom/github/alexthe666/iceandfire/entity/EntityDragonBase;FFFFFF)V",
            at = @At("HEAD"), require = 0)
    private void cg_clearTex(PoseStack pose, MultiBufferSource buffer, int light,
            @Coerce LivingEntity entity, float a, float b, float c, float d, float e, float f,
            CallbackInfo ci) {
        CG_TEX.set(null);
    }

    // Dual SRG/named pair because class-level remap=false leaves vanilla method descriptors as-written.

    @WrapOperation(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILcom/github/alexthe666/iceandfire/entity/EntityDragonBase;FFFFFF)V",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/client/renderer/RenderType;m_110458_(Lnet/minecraft/resources/ResourceLocation;)Lnet/minecraft/client/renderer/RenderType;"),
            require = 0)
    private RenderType cg_capTex_srg(ResourceLocation loc, Operation<RenderType> original) {
        CG_TEX.set(loc);
        return RenderType.armorCutoutNoCull(loc);
    }

    @WrapOperation(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILcom/github/alexthe666/iceandfire/entity/EntityDragonBase;FFFFFF)V",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/client/renderer/RenderType;entityTranslucent(Lnet/minecraft/resources/ResourceLocation;)Lnet/minecraft/client/renderer/RenderType;"),
            require = 0)
    private RenderType cg_capTex_named(ResourceLocation loc, Operation<RenderType> original) {
        CG_TEX.set(loc);
        return RenderType.armorCutoutNoCull(loc);
    }

    // IaF's base armor draw takes the unwrapped buffer, so the body glint can't fan onto it (see the class doc).

    @WrapOperation(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILcom/github/alexthe666/iceandfire/entity/EntityDragonBase;FFFFFF)V",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/client/renderer/MultiBufferSource;m_6299_(Lnet/minecraft/client/renderer/RenderType;)Lcom/mojang/blaze3d/vertex/VertexConsumer;"),
            require = 0)
    private VertexConsumer cg_unwrapBase_srg(MultiBufferSource buf, RenderType rt,
            Operation<VertexConsumer> original) {
        return original.call(EntityGlintRender.unwrap(buf), rt);
    }

    @WrapOperation(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILcom/github/alexthe666/iceandfire/entity/EntityDragonBase;FFFFFF)V",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/client/renderer/MultiBufferSource;getBuffer(Lnet/minecraft/client/renderer/RenderType;)Lcom/mojang/blaze3d/vertex/VertexConsumer;"),
            require = 0)
    private VertexConsumer cg_unwrapBase_named(MultiBufferSource buf, RenderType rt,
            Operation<VertexConsumer> original) {
        return original.call(EntityGlintRender.unwrap(buf), rt);
    }

    @Inject(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILcom/github/alexthe666/iceandfire/entity/EntityDragonBase;FFFFFF)V",
            at = @At("RETURN"), require = 0)
    private void cg_apply(PoseStack pose, MultiBufferSource buffer, int light,
            @Coerce LivingEntity entity, float a, float b, float c, float d, float e, float f,
            CallbackInfo ci) {
        ResourceLocation tex = CG_TEX.get();
        CG_TEX.set(null);
        // No texture captured: IaF exited early (no armor, or a dragon type it doesn't support).
        if (tex == null) return;
        if (CustomGlintRenderer.isInShadowPass()) return;

        ItemStack active = null;
        CustomGlint.Data glint = null;
        for (EquipmentSlot s : CG_SLOTS) {
            ItemStack stack = entity.getItemBySlot(s);
            CustomGlint.Data dat = CustomGlint.readCached(stack);
            if (dat != null || CustomGlint.isGlowing(stack)) { active = stack; glint = dat; break; }
        }
        if (active == null) return;
        boolean glowing = CustomGlint.isGlowing(active);

        EntityModel<?> model = IceAndFireArmorGlint.parentModel(this);
        if (model == null) return;

        long started = GlintProfiler.begin();
        MultiBufferSource flush = EntityGlintRender.unwrap(buffer);

        if (glint != null) {
            IceAndFireArmorGlint.drawArmorGlint(glint, model, pose, flush, light);
        }

        // Keyed on the dragon, so the armor and the body form one ring. The composed texture's alpha is the armor's
        // shape.
        if (glowing) {
            EntityGlintRender.captureModelSilhouette(entity, model, tex, pose, light,
                    CustomGlintRenderer.resolveGlowColor(active), GlowOutlineRenderer.CAT_ARMOR);
        }
        GlintProfiler.end(GlintProfiler.Stat.COMPAT_ICEANDFIRE, started);
    }
}
