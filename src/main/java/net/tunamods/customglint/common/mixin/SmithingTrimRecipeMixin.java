package net.tunamods.customglint.common.mixin;

import net.minecraft.core.RegistryAccess;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.SmithingTrimRecipe;
import net.tunamods.customglint.common.CustomGlint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// Vanilla's armor trim recipe: a glinted template puts its glint on the new trim alone (the trim glint),
// and a plain one leaves the new trim plain, since a trim glint belongs to the trim it was put on.
// Two targets the way CraftingMenuMixin has them, SRG for the built jar and the name for dev runs.
@Mixin(SmithingTrimRecipe.class)
public class SmithingTrimRecipeMixin {

    @Inject(method = "m_5874_", at = @At("RETURN"), require = 0)
    private void cg_trimGlint_srg(Container container, RegistryAccess access, CallbackInfoReturnable<ItemStack> cir) {
        cg_trimGlint(container, cir.getReturnValue());
    }

    @Inject(method = "assemble(Lnet/minecraft/world/Container;Lnet/minecraft/core/RegistryAccess;)Lnet/minecraft/world/item/ItemStack;",
            at = @At("RETURN"), require = 0, remap = false)
    private void cg_trimGlint_named(Container container, RegistryAccess access, CallbackInfoReturnable<ItemStack> cir) {
        cg_trimGlint(container, cir.getReturnValue());
    }

    private static void cg_trimGlint(Container container, ItemStack result) {
        // A template with no trim to give hands back the shared ItemStack.EMPTY, which must not be written to.
        if (result.isEmpty()) return;
        CustomGlint.Data glint = CustomGlint.read(container.getItem(0));
        if (glint != null && glint.layers().length > 0) CustomGlint.writeTrim(result, glint.layers());
        else CustomGlint.removeTrim(result);
    }
}
