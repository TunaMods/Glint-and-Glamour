package net.tunamods.customglint.module.compat.geckolib.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.module.compat.geckolib.client.GeckoArmorGlint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * GeckoLib armor skips HumanoidArmorLayer's geometry: GeoArmorRenderer.renderToBuffer hands its own foil buffer to
 * actuallyRender, which draws the bone mesh. prepForRender, run by vanilla's getHumanoidArmorModel just before, gives
 * the stack and wearer, and actuallyRender's VertexConsumer is wrapped so the same draw feeds the glint types, as
 * GeckoLib layers vanilla foil. Vanilla types only, so no GeckoLib dep.
 *
 * <p>actuallyRender is spelled with its full descriptor to bind the real overload, not the synthetic bridge (the
 * animatable erases to Item).
 */
@Pseudo
@Mixin(targets = "software.bernie.geckolib.renderer.GeoArmorRenderer", remap = false)
public class GeoArmorRendererMixin {

    private static final String PREP_FOR_RENDER =
            "prepForRender(Lnet/minecraft/world/entity/Entity;"
            + "Lnet/minecraft/world/item/ItemStack;"
            + "Lnet/minecraft/world/entity/EquipmentSlot;"
            + "Lnet/minecraft/client/model/HumanoidModel;)V";

    private static final String ACTUALLY_RENDER =
            "actuallyRender(Lcom/mojang/blaze3d/vertex/PoseStack;"
            + "Lnet/minecraft/world/item/Item;"
            + "Lsoftware/bernie/geckolib/cache/object/BakedGeoModel;"
            + "Lnet/minecraft/client/renderer/RenderType;"
            + "Lnet/minecraft/client/renderer/MultiBufferSource;"
            + "Lcom/mojang/blaze3d/vertex/VertexConsumer;ZFIIFFFF)V";

    @Inject(method = PREP_FOR_RENDER, at = @At("HEAD"), require = 0, remap = false)
    private void cg_captureStack(Entity entity, ItemStack stack, EquipmentSlot slot, HumanoidModel baseModel,
            CallbackInfo ci) {
        GeckoArmorGlint.stash(entity, stack);
    }

    @ModifyVariable(method = ACTUALLY_RENDER, at = @At("HEAD"), argsOnly = true, ordinal = 0,
            require = 0, remap = false)
    private RenderType cg_stashArmorTexture(RenderType renderType) {
        return GeckoArmorGlint.stashTexture(renderType);
    }

    // Before cg_wrapGlintBuffer, which hands its buffer back through this source (HEAD handlers run in this order).
    @ModifyVariable(method = ACTUALLY_RENDER, at = @At("HEAD"), argsOnly = true, ordinal = 0,
            require = 0, remap = false)
    private MultiBufferSource cg_stashBufferSource(MultiBufferSource bufferSource) {
        return GeckoArmorGlint.stashBufferSource(bufferSource);
    }

    @ModifyVariable(method = ACTUALLY_RENDER, at = @At("HEAD"), argsOnly = true, ordinal = 0,
            require = 0, remap = false)
    private VertexConsumer cg_wrapGlintBuffer(VertexConsumer buffer) {
        return GeckoArmorGlint.wrapGlint(buffer);
    }

    @Inject(method = ACTUALLY_RENDER, at = @At("RETURN"), require = 0, remap = false)
    private void cg_flushArmorGlow(CallbackInfo ci) {
        GeckoArmorGlint.flush();
    }
}
