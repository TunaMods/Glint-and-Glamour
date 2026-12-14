package net.tunamods.customglint.module.recipe;

import javax.annotation.Nullable;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.DyeItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.level.Level;

/** One trim and one dye give the same trim with that dye's color added. */
public abstract class AbstractTrimDyeRecipe extends CustomRecipe {

    protected AbstractTrimDyeRecipe() {}

    protected abstract boolean isTrim(ItemStack s);

    // False once the trim is at the color cap.
    protected abstract boolean trimQualifies(ItemStack trim);

    // trimCopy is a stack of one.
    protected abstract ItemStack applyDye(ItemStack trimCopy, DyeColor dye);

    private record Grid(ItemStack trim, ItemStack dye) {}

    @Nullable
    private Grid read(CraftingInput pInv) {
        ItemStack trim = ItemStack.EMPTY;
        ItemStack dye  = ItemStack.EMPTY;
        for (int i = 0; i < pInv.size(); i++) {
            ItemStack s = pInv.getItem(i);
            if (s.isEmpty()) continue;
            if (isTrim(s)) {
                if (!trim.isEmpty()) return null;
                trim = s;
            } else if (s.getItem() instanceof DyeItem) {
                if (!dye.isEmpty()) return null;
                dye = s;
            } else {
                return null;
            }
        }
        return !trim.isEmpty() && !dye.isEmpty() && trimQualifies(trim) ? new Grid(trim, dye) : null;
    }

    @Override
    public boolean matches(CraftingInput pInv, Level pLevel) {
        return read(pInv) != null;
    }

    @Override
    public ItemStack assemble(CraftingInput pInv) {
        Grid grid = read(pInv);
        DyeColor dyeColor = grid == null ? null : grid.dye().get(DataComponents.DYE);
        if (dyeColor == null) return ItemStack.EMPTY;
        return applyDye(grid.trim().copyWithCount(1), dyeColor);
    }

    @Override
    public boolean isSpecial() { return true; }
}
