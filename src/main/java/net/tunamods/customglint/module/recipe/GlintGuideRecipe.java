package net.tunamods.customglint.module.recipe;

import net.minecraft.core.NonNullList;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.CraftingContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.SimpleCraftingRecipeSerializer;
import net.minecraft.world.level.Level;
import net.tunamods.customglint.module.guide.GlintGuide;
import net.tunamods.customglint.module.item.ModItems;

/** Any Glint Trim or Glow Trim with a Book makes a fresh Glint Guide. */
public class GlintGuideRecipe extends CustomRecipe {

    public static final SimpleCraftingRecipeSerializer<GlintGuideRecipe> SERIALIZER =
            new SimpleCraftingRecipeSerializer<>(GlintGuideRecipe::new);

    public GlintGuideRecipe(ResourceLocation id, CraftingBookCategory category) {
        super(id, category);
    }

    private static boolean isTrim(ItemStack s) {
        return s.is(ModItems.GLINT_TRIM.get()) || s.is(ModItems.GLOW_TRIM.get());
    }

    @Override
    public boolean matches(CraftingContainer inv, Level level) {
        int trims = 0, books = 0;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (s.isEmpty()) continue;
            if (isTrim(s)) trims++;
            else if (s.is(Items.BOOK)) books++;
            else return false;
        }
        return trims == 1 && books == 1;
    }

    @Override
    public ItemStack assemble(CraftingContainer inv, RegistryAccess access) {
        return GlintGuide.create();
    }

    @Override
    public ItemStack getResultItem(RegistryAccess access) {
        return GlintGuide.create();
    }

    // Not special, so JEI lists it from the recipe manager like any shapeless recipe.
    @Override
    public boolean isSpecial() {
        return false;
    }

    @Override
    public NonNullList<Ingredient> getIngredients() {
        return NonNullList.of(Ingredient.EMPTY,
                Ingredient.of(ModItems.GLINT_TRIM.get(), ModItems.GLOW_TRIM.get()), Ingredient.of(Items.BOOK));
    }

    @Override
    public boolean canCraftInDimensions(int width, int height) {
        return width * height >= 2;
    }

    @Override
    public RecipeSerializer<?> getSerializer() {
        return SERIALIZER;
    }
}
