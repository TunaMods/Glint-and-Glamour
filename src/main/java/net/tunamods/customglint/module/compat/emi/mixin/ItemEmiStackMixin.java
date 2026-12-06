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
 * Standalone-only compat: keeps EMI from batching an item that renders a custom glint. EMI bakes the stacks in its
 * index and recipe lists into cached vertex buffers through StackBatcher's own buffer source, which holds one
 * builder for every type outside its fixed list and ends it whenever the next such type is asked for. A glint
 * with two or more layers asks for several, so the first layer's builder was ended under it: "Not building!".
 * EMI already leaves foil stacks unbatched for this reason, but ItemStackFoilMixin answers false for a custom
 * glint (so vanilla's own foil never draws over it), so EMI took ours for plain items. Unbatched, EMI draws the
 * stack through GuiGraphics.renderItem like any slot, and the glint animates instead of being baked once.
 */
@Pseudo
@Mixin(targets = "dev.emi.emi.api.stack.ItemEmiStack", remap = false)
public abstract class ItemEmiStackMixin {

    @Shadow public abstract ItemStack getItemStack();

    @Inject(method = "isUnbatchable()Z", at = @At("HEAD"), cancellable = true, require = 0)
    private void cg_unbatchCustomGlint(CallbackInfoReturnable<Boolean> cir) {
        if (CustomGlint.readForRender(getItemStack()) != null) cir.setReturnValue(true);
    }
}
