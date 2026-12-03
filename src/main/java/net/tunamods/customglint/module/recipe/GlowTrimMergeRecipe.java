package net.tunamods.customglint.module.recipe;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.SimpleCraftingRecipeSerializer;
import net.tunamods.customglint.module.item.GlowTrimItem;
import net.tunamods.customglint.module.item.ModItems;

public class GlowTrimMergeRecipe extends AbstractTrimMergeRecipe {
    public static final SimpleCraftingRecipeSerializer<GlowTrimMergeRecipe> SERIALIZER =
            new SimpleCraftingRecipeSerializer<>(GlowTrimMergeRecipe::new);

    public GlowTrimMergeRecipe(ResourceLocation id, CraftingBookCategory category) {
        super(id, category);
    }

    @Override
    protected boolean accepts(ItemStack s) {
        return s.getItem() instanceof GlowTrimItem && GlowTrimItem.getColors(s).length > 0;
    }

    @Override
    protected ItemStack merge(ItemStack into, ItemStack from) {
        return GlowTrimItem.mergeColors(into, from);
    }

    private static ItemStack glowTrim(int... colors) {
        ItemStack trim = new ItemStack(ModItems.GLOW_TRIM.get());
        for (int c : colors) GlowTrimItem.addColor(trim, c);
        return trim;
    }

    @Override protected ItemStack sampleFirst() { return glowTrim(0xFFFF0000); }

    @Override protected ItemStack sampleSecond() { return glowTrim(0xFF00AAFF); }

    @Override protected ItemStack sampleResult() { return glowTrim(0xFFFF0000, 0xFF00AAFF); }

    @Override
    public RecipeSerializer<?> getSerializer() {
        return SERIALIZER;
    }
}
