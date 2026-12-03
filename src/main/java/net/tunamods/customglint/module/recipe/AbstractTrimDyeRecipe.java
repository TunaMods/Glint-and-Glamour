package net.tunamods.customglint.module.recipe;

import net.minecraft.core.NonNullList;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.CraftingContainer;
import net.minecraft.world.item.DyeItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.level.Level;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.menu.GlintTableMenu;

public abstract class AbstractTrimDyeRecipe extends CustomRecipe {

    protected AbstractTrimDyeRecipe(ResourceLocation id, CraftingBookCategory category) {
        super(id, category);
    }

    protected abstract boolean acceptsTrim(ItemStack stack);

    protected abstract int colorCount(ItemStack trim);

    protected abstract void addColor(ItemStack trim, int argb);

    protected abstract ItemStack sampleTrim();

    // The grid read once, for matches and assemble alike. Null when it holds anything but one trim and one dye.
    private record Grid(ItemStack trim, DyeItem dye) {}

    private Grid read(CraftingContainer inv) {
        ItemStack trim = ItemStack.EMPTY;
        DyeItem dye = null;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (s.isEmpty()) continue;
            if (acceptsTrim(s)) {
                if (!trim.isEmpty()) return null;
                trim = s;
            } else if (s.getItem() instanceof DyeItem d) {
                if (dye != null) return null;
                dye = d;
            } else {
                return null;
            }
        }
        if (trim.isEmpty() || dye == null) return null;
        return colorCount(trim) < CustomGlint.MAX_COLORS_PER_LAYER ? new Grid(trim, dye) : null;
    }

    @Override
    public boolean matches(CraftingContainer inv, Level level) {
        return read(inv) != null;
    }

    @Override
    public ItemStack assemble(CraftingContainer inv, RegistryAccess registryAccess) {
        Grid grid = read(inv);
        if (grid == null) return ItemStack.EMPTY;
        ItemStack result = grid.trim().copy();
        result.setCount(1);
        addColor(result, GlintTrimItem.DYE_COLORS[grid.dye().getDyeColor().ordinal()]);
        return result;
    }

    @Override
    public ItemStack getResultItem(RegistryAccess registryAccess) {
        ItemStack result = sampleTrim();
        if (colorCount(result) == 0) addColor(result, 0xFFFF0000);
        return result;
    }

    @Override
    public boolean isSpecial() { return true; }

    @Override
    public NonNullList<Ingredient> getIngredients() {
        NonNullList<Ingredient> list = NonNullList.create();
        list.add(Ingredient.of(sampleTrim()));
        list.add(Ingredient.of(GlintTableMenu.DYE_ITEMS));
        return list;
    }

    @Override
    public boolean canCraftInDimensions(int width, int height) {
        return width * height >= 2;
    }
}
