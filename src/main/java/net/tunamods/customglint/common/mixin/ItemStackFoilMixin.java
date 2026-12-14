package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Hides vanilla's foil on a stack with a custom glint. Vanilla draws foil outside ItemRendererMixin's path too
 * (HumanoidArmorLayer.renderGlint, the elytra's getArmorFoilBuffer, compasses, shield banners, modded renderers
 * such as GeckoLib's), and all of them ask hasFoil() first.
 *
 * <p>Render thread only: ThrownTrident copies hasFoil() into synced data on the server, which on an integrated
 * server runs on the server thread, so it keeps its real answer.
 */
@Mixin(ItemStack.class)
public class ItemStackFoilMixin {

    @Inject(method = "m_41790_", at = @At("HEAD"), cancellable = true, require = 0)
    private void cg_hideVanillaFoil_srg(CallbackInfoReturnable<Boolean> cir) {
        cg_hideVanillaFoil((ItemStack) (Object) this, cir);
    }

    @Inject(method = "hasFoil()Z", at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private void cg_hideVanillaFoil_named(CallbackInfoReturnable<Boolean> cir) {
        cg_hideVanillaFoil((ItemStack) (Object) this, cir);
    }

    private static void cg_hideVanillaFoil(ItemStack stack, CallbackInfoReturnable<Boolean> cir) {
        if (RenderSystem.isOnRenderThread() && CustomGlint.readCached(stack) != null) cir.setReturnValue(false);
    }
}
