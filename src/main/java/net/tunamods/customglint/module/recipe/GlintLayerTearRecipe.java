package net.tunamods.customglint.module.recipe;

import net.minecraft.core.NonNullList;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.CraftingContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.SimpleCraftingRecipeSerializer;
import net.minecraft.world.level.Level;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintLayerTearItem;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.ModItems;

/** Layer Tear + two colored trims → the first trim carrying both trims' layers stacked, capped at MAX_LAYERS. */
public class GlintLayerTearRecipe extends CustomRecipe {

    public static final SimpleCraftingRecipeSerializer<GlintLayerTearRecipe> SERIALIZER =
            new SimpleCraftingRecipeSerializer<>(GlintLayerTearRecipe::new);

    public GlintLayerTearRecipe(ResourceLocation id, CraftingBookCategory category) {
        super(id, category);
    }

    // The grid read once, for matches and assemble alike: one layer tear and two colored Glint Trims, in grid
    // order, or null.
    private record Grid(ItemStack first, ItemStack second) {}

    private static Grid read(CraftingContainer inv) {
        boolean hasTear = false;
        ItemStack glint1 = ItemStack.EMPTY, glint2 = ItemStack.EMPTY;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (s.isEmpty()) continue;
            if (s.getItem() instanceof GlintLayerTearItem) {
                if (hasTear) return null;
                hasTear = true;
            } else if (s.getItem() instanceof GlintTrimItem && CustomGlint.has(s) && GlintTrimItem.getColors(s).length > 0) {
                if (glint1.isEmpty()) glint1 = s;
                else if (glint2.isEmpty()) glint2 = s;
                else return null;
            } else {
                return null;
            }
        }
        return hasTear && !glint2.isEmpty() ? new Grid(glint1, glint2) : null;
    }

    @Override
    public boolean matches(CraftingContainer pInv, Level pLevel) {
        return read(pInv) != null;
    }

    @Override
    public ItemStack assemble(CraftingContainer pInv, RegistryAccess pRegistryAccess) {
        Grid grid = read(pInv);
        if (grid == null) return ItemStack.EMPTY;
        ItemStack glint1 = grid.first();
        CustomGlint.Data d1 = CustomGlint.read(glint1);
        CustomGlint.Data d2 = CustomGlint.read(grid.second());
        if (d1 == null || d2 == null) return ItemStack.EMPTY;
        // Overflow past the layer cap is trimmed, not rejected: the first trim's layers win.
        int total = Math.min(d1.layers().length + d2.layers().length, CustomGlint.MAX_LAYERS);
        CustomGlint.Layer[] combined = new CustomGlint.Layer[total];
        int fromD1 = Math.min(d1.layers().length, total);
        System.arraycopy(d1.layers(), 0, combined, 0, fromD1);
        int fromD2 = total - fromD1;
        if (fromD2 > 0) System.arraycopy(d2.layers(), 0, combined, fromD1, fromD2);
        ItemStack result = glint1.copy();
        result.setCount(1);
        CustomGlint.write(result, combined);
        return result;
    }

    @Override
    public ItemStack getResultItem(RegistryAccess pRegistryAccess) {
        // Overwrite the preview Data with two layers so the sample shows the layer-tear's effect.
        ItemStack result = GlintTrimItem.example(CustomGlint.WAVE, 0xFFFF0000);
        CustomGlint.Layer layer1 = new CustomGlint.Layer(CustomGlint.WAVE, new int[]{0xFFFF0000}, 1.0f, true, 1.0f, false);
        CustomGlint.Layer layer2 = new CustomGlint.Layer(CustomGlint.SPARKLE, new int[]{0xFF00AAFF}, 1.0f, true, 1.0f, false);
        CustomGlint.write(result, new CustomGlint.Layer[]{layer1, layer2});
        return result;
    }

    @Override
    public boolean isSpecial() { return true; }

    @Override
    public NonNullList<Ingredient> getIngredients() {
        NonNullList<Ingredient> list = NonNullList.create();
        list.add(Ingredient.of(ModItems.GLINT_LAYER_TEAR.get().getDefaultInstance()));
        list.add(Ingredient.of(GlintTrimItem.example(CustomGlint.WAVE, 0xFFFF0000)));
        list.add(Ingredient.of(GlintTrimItem.example(CustomGlint.SPARKLE, 0xFF00AAFF)));
        return list;
    }

    @Override
    public boolean canCraftInDimensions(int pWidth, int pHeight) {
        return pWidth * pHeight >= 3;
    }

    @Override
    public RecipeSerializer<?> getSerializer() {
        return SERIALIZER;
    }
}
