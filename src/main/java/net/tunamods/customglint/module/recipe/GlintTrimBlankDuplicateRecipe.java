package net.tunamods.customglint.module.recipe;

import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;

public class GlintTrimBlankDuplicateRecipe extends AbstractTrimDuplicateRecipe {
    public static final RecipeSerializer<GlintTrimBlankDuplicateRecipe> SERIALIZER = ModRecipes.unitSerializer(new GlintTrimBlankDuplicateRecipe());

    public GlintTrimBlankDuplicateRecipe() {}

    @Override
    protected boolean centerColorsMatch(int colorCount) { return colorCount == 0; }

    @Override
    public RecipeSerializer<? extends CustomRecipe> getSerializer() {
        return SERIALIZER;
    }
}
