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
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.ModItems;

public class GlintTearApplyRecipe extends AbstractTearRecipe {
    public static final SimpleCraftingRecipeSerializer<GlintTearApplyRecipe> SERIALIZER =
            new SimpleCraftingRecipeSerializer<>(GlintTearApplyRecipe::new);

    public GlintTearApplyRecipe(ResourceLocation id, CraftingBookCategory category) {
        super(id, category);
    }

    @Override
    protected boolean isTear(ItemStack stack) {
        return stack.getItem() == ModItems.GLINT_TEAR_SIMULTANEOUS.get()
                || stack.getItem() == ModItems.GLINT_TEAR_SEQUENTIAL.get();
    }

    // Anything with a glint of its own, except a blank Glint Trim, which has no colors to cycle.
    @Override
    protected boolean isTarget(ItemStack s) {
        return CustomGlint.has(s) && !(s.getItem() instanceof GlintTrimItem && GlintTrimItem.getColors(s).length == 0);
    }

    @Override
    protected ItemStack apply(ItemStack tear, ItemStack glinted) {
        boolean simultaneous = tear.getItem() == ModItems.GLINT_TEAR_SIMULTANEOUS.get();
        CustomGlint.Data data = CustomGlint.read(glinted);
        if (data == null) return ItemStack.EMPTY;
        ItemStack result = glinted.copy();
        result.setCount(1);
        CustomGlint.Layer[] src = data.layers();
        CustomGlint.Layer[] newLayers = new CustomGlint.Layer[src.length];
        for (int i = 0; i < src.length; i++)
            newLayers[i] = new CustomGlint.Layer(src[i].design(), src[i].colors(), src[i].speed(), src[i].interpolate(),
                    src[i].patternScale(), simultaneous, src[i].scrollDir(), src[i].scrollOffset(), src[i].seed());
        CustomGlint.write(result, newLayers);
        return result;
    }

    @Override
    public ItemStack getResultItem(RegistryAccess pRegistryAccess) {
        // Overwrite the preview Data with simultaneous=true so the sample shows the tear's effect.
        ItemStack result = GlintTrimItem.example(CustomGlint.WAVE, 0xFFFF0000, 0xFF0000FF);
        CustomGlint.write(result, CustomGlint.WAVE, new int[]{0xFFFF0000, 0xFF0000FF}, 1.0f, true, 1.0f, true);
        return result;
    }

    @Override
    public NonNullList<Ingredient> getIngredients() {
        NonNullList<Ingredient> list = NonNullList.create();
        list.add(Ingredient.of(
            ModItems.GLINT_TEAR_SIMULTANEOUS.get().getDefaultInstance(),
            ModItems.GLINT_TEAR_SEQUENTIAL.get().getDefaultInstance()
        ));
        list.add(Ingredient.of(
            GlintTrimItem.example(CustomGlint.WAVE, 0xFFFF0000),
            GlintTrimItem.example(CustomGlint.SPARKLE, 0xFF0000FF),
            GlintTrimItem.example(CustomGlint.WAVE, 0xFFFF0000, 0xFF0000FF),
            GlintTrimItem.example(CustomGlint.STARS, 0xFFFFAA00)
        ));
        return list;
    }

    @Override
    public RecipeSerializer<?> getSerializer() {
        return SERIALIZER;
    }
}
