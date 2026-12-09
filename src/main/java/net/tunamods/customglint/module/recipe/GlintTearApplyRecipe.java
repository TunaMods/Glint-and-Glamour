package net.tunamods.customglint.module.recipe;

import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.ModItems;

public class GlintTearApplyRecipe extends AbstractTearRecipe {
    public static final RecipeSerializer<GlintTearApplyRecipe> SERIALIZER = ModRecipes.unitSerializer(new GlintTearApplyRecipe());

    public GlintTearApplyRecipe() {}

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
        if (CustomGlint.read(glinted) == null) return ItemStack.EMPTY;
        ItemStack result = glinted.copyWithCount(1);
        setMode(result, tear.getItem() == ModItems.GLINT_TEAR_SIMULTANEOUS.get());
        return result;
    }

    public static void setMode(ItemStack glinted, boolean simultaneous) {
        CustomGlint.Data data = CustomGlint.read(glinted);
        if (data == null) return;
        CustomGlint.Layer[] src = data.layers();
        CustomGlint.Layer[] layers = new CustomGlint.Layer[src.length];
        for (int i = 0; i < src.length; i++) layers[i] = src[i].withSimultaneous(simultaneous);
        CustomGlint.write(glinted, layers);
    }

    @Override
    public RecipeSerializer<? extends CustomRecipe> getSerializer() {
        return SERIALIZER;
    }
}
