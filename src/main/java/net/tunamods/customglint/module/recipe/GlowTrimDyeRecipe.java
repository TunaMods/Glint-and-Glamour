package net.tunamods.customglint.module.recipe;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.SimpleCraftingRecipeSerializer;
import net.tunamods.customglint.module.item.GlowTrimItem;
import net.tunamods.customglint.module.item.ModItems;

public class GlowTrimDyeRecipe extends AbstractTrimDyeRecipe {
    public static final SimpleCraftingRecipeSerializer<GlowTrimDyeRecipe> SERIALIZER =
            new SimpleCraftingRecipeSerializer<>(GlowTrimDyeRecipe::new);

    public GlowTrimDyeRecipe(ResourceLocation id, CraftingBookCategory category) {
        super(id, category);
    }

    @Override
    protected boolean acceptsTrim(ItemStack stack) {
        return stack.getItem() instanceof GlowTrimItem;
    }

    @Override
    protected int colorCount(ItemStack trim) {
        return GlowTrimItem.getColors(trim).length;
    }

    // addColor also writes glowColors, which is what the preview draws from.
    @Override
    protected void addColor(ItemStack trim, int argb) {
        GlowTrimItem.addColor(trim, argb);
    }

    @Override
    protected ItemStack sampleTrim() {
        return new ItemStack(ModItems.GLOW_TRIM.get());
    }

    @Override
    public RecipeSerializer<?> getSerializer() {
        return SERIALIZER;
    }
}
