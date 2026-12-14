package net.tunamods.customglint.module.recipe;

import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;

/** N redstone set the speed N half-steps above 1x, as N redstone buys at the Glint Table. */
public class GlintTrimSpeedRecipe extends AbstractTrimAmountRecipe {
    public static final RecipeSerializer<GlintTrimSpeedRecipe> SERIALIZER = ModRecipes.unitSerializer(new GlintTrimSpeedRecipe());

    public GlintTrimSpeedRecipe() {}

    @Override
    protected boolean isFiller(ItemStack s) { return s.is(Items.REDSTONE); }

    @Override
    protected ItemStack apply(ItemStack trimCopy, int count) {
        GlintTrimItem.setSpeed(trimCopy, CustomGlint.stepsAbove(count));
        return trimCopy;
    }

    @Override
    public RecipeSerializer<? extends CustomRecipe> getSerializer() {
        return SERIALIZER;
    }
}
