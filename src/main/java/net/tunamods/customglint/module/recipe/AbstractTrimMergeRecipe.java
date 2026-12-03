package net.tunamods.customglint.module.recipe;

import net.minecraft.core.NonNullList;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.CraftingContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.level.Level;
import net.tunamods.customglint.common.CustomGlint;

import java.util.ArrayList;
import java.util.List;

public abstract class AbstractTrimMergeRecipe extends CustomRecipe {

    protected AbstractTrimMergeRecipe(ResourceLocation id, CraftingBookCategory category) {
        super(id, category);
    }

    protected abstract boolean accepts(ItemStack stack);

    // into with from's colors appended, as a new stack of one.
    protected abstract ItemStack merge(ItemStack into, ItemStack from);

    protected abstract ItemStack sampleFirst();

    protected abstract ItemStack sampleSecond();

    protected abstract ItemStack sampleResult();

    // The trims in the grid, read once for matches and assemble alike. Null when the grid holds anything else or
    // fewer than two.
    private List<ItemStack> read(CraftingContainer inv) {
        List<ItemStack> trims = new ArrayList<>();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (s.isEmpty()) continue;
            if (!accepts(s)) return null;
            trims.add(s);
        }
        return trims.size() >= 2 ? trims : null;
    }

    @Override
    public boolean matches(CraftingContainer inv, Level level) {
        return read(inv) != null;
    }

    @Override
    public ItemStack assemble(CraftingContainer inv, RegistryAccess registryAccess) {
        List<ItemStack> trims = read(inv);
        if (trims == null) return ItemStack.EMPTY;
        ItemStack result = trims.get(0);
        for (int i = 1; i < trims.size(); i++) result = merge(result, trims.get(i));
        return result;
    }

    @Override
    public ItemStack getResultItem(RegistryAccess registryAccess) {
        return sampleResult();
    }

    @Override
    public boolean isSpecial() { return true; }

    @Override
    public NonNullList<Ingredient> getIngredients() {
        NonNullList<Ingredient> list = NonNullList.create();
        list.add(Ingredient.of(sampleFirst()));
        list.add(Ingredient.of(sampleSecond()));
        return list;
    }

    @Override
    public boolean canCraftInDimensions(int width, int height) {
        return width * height >= 2;
    }
}
