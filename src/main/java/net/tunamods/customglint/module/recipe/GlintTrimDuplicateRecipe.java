package net.tunamods.customglint.module.recipe;

import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;

public class GlintTrimDuplicateRecipe extends AbstractTrimDuplicateRecipe {
    public static final RecipeSerializer<GlintTrimDuplicateRecipe> SERIALIZER = ModRecipes.unitSerializer(new GlintTrimDuplicateRecipe());

    public GlintTrimDuplicateRecipe() {}

    @Override
    protected boolean centerColorsMatch(int colorCount) { return colorCount != 0; }

    @Override
    public RecipeSerializer<? extends CustomRecipe> getSerializer() {
        return SERIALIZER;
    }
}
