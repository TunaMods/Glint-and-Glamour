package net.tunamods.customglint.module.compat.epicknights.mixin;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.compat.epicknights.EpicKnightsDecorations;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Epic Knights stores an attached decoration as the compound its getCompoundTag(ItemStack) builds (name, dyeable,
 * color), which drops the item's NBT, so the glint tag is added to that compound. The decoration layer draws with it
 * and DecorationRemoveRecipeMixin hands it back. Each of the four decoration item classes builds the compound itself,
 * without calling up, so all four are targeted. Both sides: the attach is a crafting recipe.
 */
@Pseudo
@Mixin(targets = {
        "com.magistuarmory.item.ArmorDecorationItem",
        "com.magistuarmory.item.DyeableArmorDecorationItem",
        "com.magistuarmory.item.armor.WearableArmorDecorationItem",
        "com.magistuarmory.item.armor.DyeableWearableArmorDecorationItem"
}, remap = false)
public class ArmorDecorationGlintMixin {

    @Inject(method = "getCompoundTag(Lnet/minecraft/world/item/ItemStack;)Lnet/minecraft/nbt/CompoundTag;",
            at = @At("RETURN"), require = 0)
    private void cg_keepGlint(ItemStack decoration, CallbackInfoReturnable<CompoundTag> cir) {
        CompoundTag stored = cir.getReturnValue();
        if (stored == null) return;
        CompoundTag glint = CustomGlint.itemGlintTag(decoration);
        if (!glint.isEmpty()) stored.put(EpicKnightsDecorations.GLINT_KEY, glint);
    }
}
