package net.tunamods.customglint.module.compat.emi.mixin;

import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Keeps EMI from batching a stack with a custom glint. EMI bakes index and recipe stacks through a buffer source with
 * one builder for every type outside its fixed list, so a glint with two or more layers ended its own first layer
 * ("Not building!"). EMI already skips foil stacks, but ItemStackFoilMixin answers false for a custom glint.
 * Unbatched, the stack draws like a slot and its glint animates.
 */
@Pseudo
@Mixin(targets = "dev.emi.emi.api.stack.ItemEmiStack", remap = false)
public abstract class ItemEmiStackMixin {

    @Shadow public abstract ItemStack getItemStack();

    @Inject(method = "isUnbatchable()Z", at = @At("HEAD"), cancellable = true, require = 0)
    private void cg_unbatchCustomGlint(CallbackInfoReturnable<Boolean> cir) {
        if (CustomGlint.readCached(getItemStack()) != null) cir.setReturnValue(true);
    }
}
