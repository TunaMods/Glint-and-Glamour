package net.tunamods.customglint.common.mixin;

import net.minecraft.core.HolderLookup;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.SmithingRecipeInput;
import net.minecraft.world.item.crafting.SmithingTrimRecipe;
import net.tunamods.customglint.common.CustomGlint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// Vanilla's armor trim recipe: a glinted template puts its glint on the new trim alone (the trim glint), and a
// plain one leaves the new trim plain, since a trim glint belongs to the trim it was put on.
@Mixin(SmithingTrimRecipe.class)
public class SmithingTrimRecipeMixin {

    @Inject(method = "assemble(Lnet/minecraft/world/item/crafting/SmithingRecipeInput;Lnet/minecraft/core/HolderLookup$Provider;)Lnet/minecraft/world/item/ItemStack;",
            at = @At("RETURN"), require = 0, remap = false)
    private void cg_trimGlint(SmithingRecipeInput input, HolderLookup.Provider registries,
            CallbackInfoReturnable<ItemStack> cir) {
        ItemStack result = cir.getReturnValue();
        // A template with no trim to give hands back the shared ItemStack.EMPTY, which must not be written to.
        if (result.isEmpty()) return;
        CustomGlint.Data glint = CustomGlint.read(input.template());
        if (glint != null && glint.layers().length > 0) CustomGlint.writeTrim(result, glint.layers());
        else CustomGlint.removeTrim(result);
    }
}
