package net.tunamods.customglint.module.recipe;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.SimpleCraftingRecipeSerializer;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;

public class GlintTrimDyeRecipe extends AbstractTrimDyeRecipe {
    public static final SimpleCraftingRecipeSerializer<GlintTrimDyeRecipe> SERIALIZER =
            new SimpleCraftingRecipeSerializer<>(GlintTrimDyeRecipe::new);

    public GlintTrimDyeRecipe(ResourceLocation id, CraftingBookCategory category) {
        super(id, category);
    }

    // Not a multi-layer trim: its layers keep their own colors (see GlintTrimItem.isMultiLayer), so the dye
    // would be spent on a tag nothing draws from.
    @Override
    protected boolean acceptsTrim(ItemStack stack) {
        return stack.getItem() instanceof GlintTrimItem && GlintTrimItem.getPattern(stack) != null
                && !GlintTrimItem.isMultiLayer(stack);
    }

    @Override
    protected int colorCount(ItemStack trim) {
        return GlintTrimItem.getColors(trim).length;
    }

    @Override
    protected void addColor(ItemStack trim, int argb) {
        GlintTrimItem.addColor(trim, argb);
    }

    @Override
    protected ItemStack sampleTrim() {
        return GlintTrimItem.example(CustomGlint.WAVE, 0xFFFF0000);
    }

    @Override
    public RecipeSerializer<?> getSerializer() {
        return SERIALIZER;
    }
}
