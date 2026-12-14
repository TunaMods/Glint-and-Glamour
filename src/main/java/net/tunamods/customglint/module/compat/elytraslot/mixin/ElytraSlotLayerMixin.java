package net.tunamods.customglint.module.compat.elytraslot.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.model.ElytraModel;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.MultiBufferSource;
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
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * ElytraSlot draws a Curios-slot elytra through its own ElytraSlotLayer, which ElytraLayerMixin never sees. Injected
 * at TAIL of lambda$render$0, the per-elytra body, which has popped its (0, 0, 0.125) translate, so the offset is
 * applied again; elytraModel keeps its setupAnim state. ElytraRenderResult is reached through @Coerce Object and
 * reflection, so there is no ElytraSlot dep.
 */
@Pseudo
@Mixin(targets = "com.illusivesoulworks.elytraslot.client.ElytraSlotLayer", remap = false)
public class ElytraSlotLayerMixin {

    @Shadow private ElytraModel<?> elytraModel;

    private static volatile Method CG_STACK_M;
    private static volatile Method CG_TEXTURE_M;
    // Method.invoke's varargs, made once: a bare invoke(result) builds an empty array on every call.
    private static final Object[] CG_NO_ARGS = new Object[0];

    @Inject(method = "lambda$render$0", at = @At("TAIL"), require = 0, remap = false)
    private void cg_elytraSlotGlint(LivingEntity entity, PoseStack poseStack,
            float limbSwing, float limbSwingAmount, float partialTick,
            float ageInTicks, float netHeadYaw,
            MultiBufferSource buffer, int packedLight,
            @Coerce Object result, CallbackInfo ci) {
        if (result == null || CustomGlintRenderer.isInShadowPass()) return;
        ItemStack stack;
        ResourceLocation tex;
        try {
            Method sm = CG_STACK_M;
            if (sm == null) { sm = result.getClass().getMethod("stack"); CG_STACK_M = sm; }
            stack = (ItemStack) sm.invoke(result, CG_NO_ARGS);
            Method tm = CG_TEXTURE_M;
            if (tm == null) { tm = result.getClass().getMethod("texture"); CG_TEXTURE_M = tm; }
            tex = (ResourceLocation) tm.invoke(result, CG_NO_ARGS);
        } catch (Throwable t) {
            return;
        }
        if (stack == null || stack.isEmpty()) return;
        if (CustomGlint.readCached(stack) == null && !CustomGlint.isGlowing(stack)) return;

        long started = GlintProfiler.begin();
        try {
            // The texture ElytraSlot resolved, since a Curios elytra may have its own.
            EntityGlintRender.renderElytra(stack, (Model) elytraModel, tex, poseStack, buffer, packedLight);
        } finally {
            GlintProfiler.end(GlintProfiler.Stat.COMPAT_ELYTRASLOT, started);
        }
    }
}
