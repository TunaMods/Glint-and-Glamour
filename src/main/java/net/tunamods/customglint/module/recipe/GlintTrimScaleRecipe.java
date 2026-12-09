package net.tunamods.customglint.module.recipe;

import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;

/** N slime balls set the size N half-steps above 1x, as N slime balls buy at the Glint Table. */
public class GlintTrimScaleRecipe extends AbstractTrimAmountRecipe {
    public static final RecipeSerializer<GlintTrimScaleRecipe> SERIALIZER = ModRecipes.unitSerializer(new GlintTrimScaleRecipe());

    public GlintTrimScaleRecipe() {}

    @Override
    protected boolean isFiller(ItemStack s) { return s.is(Items.SLIME_BALL); }

    @Override
    protected ItemStack apply(ItemStack trimCopy, int count) {
        GlintTrimItem.setScale(trimCopy, CustomGlint.stepsAbove(count));
        return trimCopy;
    }

    @Override
    public RecipeSerializer<? extends CustomRecipe> getSerializer() {
        return SERIALIZER;
    }
}
