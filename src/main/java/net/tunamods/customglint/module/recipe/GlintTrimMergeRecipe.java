package net.tunamods.customglint.module.recipe;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.SimpleCraftingRecipeSerializer;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;

public class GlintTrimMergeRecipe extends AbstractTrimMergeRecipe {
    public static final SimpleCraftingRecipeSerializer<GlintTrimMergeRecipe> SERIALIZER =
            new SimpleCraftingRecipeSerializer<>(GlintTrimMergeRecipe::new);

    public GlintTrimMergeRecipe(ResourceLocation id, CraftingBookCategory category) {
        super(id, category);
    }

    @Override
    protected boolean accepts(ItemStack s) {
        // Merging pools the flat colors, which a multi-layer trim does not draw from (GlintTrimItem.isMultiLayer).
        return s.getItem() instanceof GlintTrimItem && GlintTrimItem.getPattern(s) != null
                && GlintTrimItem.getColors(s).length > 0 && !GlintTrimItem.isMultiLayer(s);
    }

    @Override
    protected ItemStack merge(ItemStack into, ItemStack from) {
        return GlintTrimItem.mergeColors(into, from);
    }

    @Override protected ItemStack sampleFirst() { return GlintTrimItem.example(CustomGlint.WAVE, 0xFFFF0000); }

    @Override protected ItemStack sampleSecond() { return GlintTrimItem.example(CustomGlint.SPARKLE, 0xFF00AAFF); }

    @Override protected ItemStack sampleResult() { return GlintTrimItem.example(CustomGlint.WAVE, 0xFFFF0000, 0xFF00AAFF); }

    @Override
    public RecipeSerializer<?> getSerializer() {
        return SERIALIZER;
    }
}
