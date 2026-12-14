package net.tunamods.customglint.module.recipe;

import javax.annotation.Nullable;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.level.Level;

/** One Glint Trim and 1 to 8 of a filler item give the same trim with one modifier set. */
public abstract class AbstractTrimAmountRecipe extends CustomRecipe {

    // The 3x3 slots left once the trim takes one.
    protected static final int MAX_FILLER = 8;

    protected AbstractTrimAmountRecipe() {}

    protected abstract boolean isFiller(ItemStack s);

    // trimCopy is a stack of one. EMPTY when the count can't be applied.
    protected abstract ItemStack apply(ItemStack trimCopy, int count);

    protected boolean trimQualifies(ItemStack trim) { return true; }

    private record Grid(ItemStack trim, int count) {}

    @Nullable
    private Grid read(CraftingInput pInv) {
        ItemStack trim = ItemStack.EMPTY;
        int count = 0;
        for (int i = 0; i < pInv.size(); i++) {
            ItemStack s = pInv.getItem(i);
            if (s.isEmpty()) continue;
            if (s.getItem() instanceof GlintTrimItem && GlintTrimItem.getPattern(s) != null) {
                if (!trim.isEmpty()) return null;
                trim = s;
            } else if (isFiller(s)) {
                count++;
            } else {
                return null;
            }
        }
        if (trim.isEmpty() || count < 1 || count > MAX_FILLER) return null;
        // A multi-layer trim keeps each layer's own value; see GlintTrimItem.isMultiLayer.
        return !GlintTrimItem.isMultiLayer(trim) && trimQualifies(trim) ? new Grid(trim, count) : null;
    }

    @Override
    public boolean matches(CraftingInput pInv, Level pLevel) {
        return read(pInv) != null;
    }

    @Override
    public ItemStack assemble(CraftingInput pInv) {
        Grid grid = read(pInv);
        if (grid == null) return ItemStack.EMPTY;
        return apply(grid.trim().copyWithCount(1), grid.count());
    }

    @Override
    public boolean isSpecial() { return true; }
}
