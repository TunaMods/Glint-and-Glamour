package net.tunamods.customglint.module.compat.mekanism.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.tunamods.customglint.module.compat.mekanism.client.MekanismArmorGlint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Wraps getFoilBufferDirect only while MekanismArmorGlint is armed (inside an ICustomArmor.render), so every other
 * caller is untouched. ItemRendererMixin's HEAD hook returns without cancelling there, since no item is being drawn.
 */
@Mixin(ItemRenderer.class)
public class FoilBufferMixin {

    @Inject(method = "m_115222_", at = @At("RETURN"), require = 0, cancellable = true)
    private static void cg_mekaArmorGlint_srg(MultiBufferSource buffer, RenderType renderType,
            boolean noEntity, boolean withGlint, CallbackInfoReturnable<VertexConsumer> cir) {
        if (!MekanismArmorGlint.isArmed()) return;
        cir.setReturnValue(MekanismArmorGlint.wrap(cir.getReturnValue(), buffer, renderType));
    }

    @Inject(
        method = "getFoilBufferDirect(Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/client/renderer/RenderType;ZZ)Lcom/mojang/blaze3d/vertex/VertexConsumer;",
        at = @At("RETURN"), require = 0, remap = false, cancellable = true
    )
    private static void cg_mekaArmorGlint_named(MultiBufferSource buffer, RenderType renderType,
            boolean noEntity, boolean withGlint, CallbackInfoReturnable<VertexConsumer> cir) {
        if (!MekanismArmorGlint.isArmed()) return;
        cir.setReturnValue(MekanismArmorGlint.wrap(cir.getReturnValue(), buffer, renderType));
    }
}
