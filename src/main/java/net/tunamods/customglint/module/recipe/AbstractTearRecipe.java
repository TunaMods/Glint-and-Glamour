package net.tunamods.customglint.module.recipe;

import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.CraftingContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.level.Level;
import net.tunamods.customglint.module.item.ModItemGlints;

public abstract class AbstractTearRecipe extends CustomRecipe {

    protected AbstractTearRecipe(ResourceLocation id, CraftingBookCategory category) {
        super(id, category);
    }

    protected abstract boolean isTear(ItemStack stack);

    // An item that keeps its own look (ModItemGlints.keepsOwnLook) is refused on top of this, for every tear.
    protected abstract boolean isTarget(ItemStack stack);

    // Built from a copy of target, or EMPTY when it can't be.
    protected abstract ItemStack apply(ItemStack tear, ItemStack target);

    // The grid read once, for matches and assemble alike. Null unless it holds exactly one tear and one target.
    private record Grid(ItemStack tear, ItemStack target) {}

    private Grid read(CraftingContainer inv) {
        ItemStack tear = ItemStack.EMPTY, target = ItemStack.EMPTY;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (s.isEmpty()) continue;
            if (isTear(s)) {
                if (!tear.isEmpty()) return null;
                tear = s;
            } else if (isTarget(s) && !ModItemGlints.keepsOwnLook(s)) {
                if (!target.isEmpty()) return null;
                target = s;
            } else {
                return null;
            }
        }
        return tear.isEmpty() || target.isEmpty() ? null : new Grid(tear, target);
    }

    @Override
    public boolean matches(CraftingContainer inv, Level level) {
        return read(inv) != null;
    }

    @Override
    public ItemStack assemble(CraftingContainer inv, RegistryAccess registryAccess) {
        Grid grid = read(inv);
        return grid == null ? ItemStack.EMPTY : apply(grid.tear(), grid.target());
    }

    @Override
    public boolean isSpecial() { return true; }

    @Override
    public boolean canCraftInDimensions(int width, int height) {
        return width * height >= 2;
    }
}
