package net.tunamods.customglint.module.recipe;

import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;

public class GlintTrimDyeRecipe extends AbstractTrimDyeRecipe {
    public static final RecipeSerializer<GlintTrimDyeRecipe> SERIALIZER = ModRecipes.unitSerializer(new GlintTrimDyeRecipe());

    public GlintTrimDyeRecipe() {}

    // Not a multi-layer trim: its layers keep their own colors (see GlintTrimItem.isMultiLayer), so the dye
    // would be spent on a config nothing draws from.
    @Override
    protected boolean isTrim(ItemStack s) {
        return s.getItem() instanceof GlintTrimItem && GlintTrimItem.getPattern(s) != null
                && !GlintTrimItem.isMultiLayer(s);
    }

    @Override
    protected boolean trimQualifies(ItemStack trim) {
        return GlintTrimItem.getColors(trim).length < CustomGlint.MAX_COLORS_PER_LAYER;
    }

    @Override
    protected ItemStack applyDye(ItemStack trimCopy, DyeColor dye) {
        GlintTrimItem.addColor(trimCopy, GlintTrimItem.DYE_COLORS[dye.ordinal()]);
        return trimCopy;
    }

    @Override
    public RecipeSerializer<? extends CustomRecipe> getSerializer() {
        return SERIALIZER;
    }
}
