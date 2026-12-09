package net.tunamods.customglint.module.recipe;

import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.GlowTrimItem;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;

public class GlowTrimDyeRecipe extends AbstractTrimDyeRecipe {
    public static final RecipeSerializer<GlowTrimDyeRecipe> SERIALIZER = ModRecipes.unitSerializer(new GlowTrimDyeRecipe());

    public GlowTrimDyeRecipe() {}

    @Override
    protected boolean isTrim(ItemStack s) {
        return s.getItem() instanceof GlowTrimItem;
    }

    @Override
    protected boolean trimQualifies(ItemStack trim) {
        return GlowTrimItem.getColors(trim).length < CustomGlint.MAX_COLORS_PER_LAYER;
    }

    @Override
    protected ItemStack applyDye(ItemStack trimCopy, DyeColor dye) {
        GlowTrimItem.addColor(trimCopy, GlintTrimItem.DYE_COLORS[dye.ordinal()]);
        return trimCopy;
    }

    @Override
    public RecipeSerializer<? extends CustomRecipe> getSerializer() {
        return SERIALIZER;
    }
}
