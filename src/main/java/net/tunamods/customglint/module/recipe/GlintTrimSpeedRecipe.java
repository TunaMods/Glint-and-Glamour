package net.tunamods.customglint.module.recipe;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.SimpleCraftingRecipeSerializer;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;

/** N redstone set the speed N half-steps above 1x, as N redstone buys at the Glint Table. */
public class GlintTrimSpeedRecipe extends AbstractTrimModifierRecipe {
    public static final SimpleCraftingRecipeSerializer<GlintTrimSpeedRecipe> SERIALIZER =
            new SimpleCraftingRecipeSerializer<>(GlintTrimSpeedRecipe::new);

    public GlintTrimSpeedRecipe(ResourceLocation id, CraftingBookCategory category) {
        super(id, category);
    }

    @Override protected Item modifier() { return Items.REDSTONE; }

    @Override protected void apply(ItemStack result, int count) {
        GlintTrimItem.setSpeed(result, CustomGlint.stepsAbove(count));
    }

    @Override protected void decorateResult(ItemStack result) {
        GlintTrimItem.setSpeed(result, 4.0f);
    }

    @Override
    public RecipeSerializer<?> getSerializer() {
        return SERIALIZER;
    }
}
