package net.tunamods.customglint.module.compat.epicknights.mixin;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.compat.epicknights.EpicKnightsDecorations;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * Gives a decoration its glint back when it is taken off armor. {@code takeApart} rebuilds each stored
 * decoration as a bare item from its name; the glint {@link ArmorDecorationGlintMixin} stored with it is
 * written back onto that item here.
 *
 * <p>{@code takeApart} returns the banner first when the armor carries one, then the decorations from the last
 * stored to the first, then the stripped armor. It works on a copy, so {@code armor} still holds the stored list.
 */
@Pseudo
@Mixin(targets = "com.magistuarmory.item.crafting.DecorationRemoveRecipe", remap = false)
public class DecorationRemoveRecipeMixin {

    @Inject(method = "takeApart(Lnet/minecraft/world/item/ItemStack;)Ljava/util/List;", at = @At("RETURN"), require = 0)
    private static void cg_restoreGlint(ItemStack armor, CallbackInfoReturnable<List<ItemStack>> cir) {
        CompoundTag decorations = armor.getTagElement(EpicKnightsDecorations.DECORATION_TAG);
        if (decorations == null) return;
        ListTag stored = decorations.getList(EpicKnightsDecorations.ITEMS_KEY, Tag.TAG_COMPOUND);
        int n = stored.size();
        List<ItemStack> out = cir.getReturnValue();
        if (n == 0 || out == null) return;
        int first = out.size() - 1 - n; // the decoration taken off last (stored first)
        if (first < 0) return;
        for (int i = 0; i < n; i++) {
            CompoundTag entry = stored.getCompound(i);
            if (!entry.contains(EpicKnightsDecorations.GLINT_KEY, Tag.TAG_COMPOUND)) continue;
            ItemStack item = out.get(first + (n - 1 - i));
            CustomGlint.writeItemTag(item, entry.getCompound(EpicKnightsDecorations.GLINT_KEY).copy());
        }
    }
}
