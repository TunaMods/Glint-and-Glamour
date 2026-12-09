package net.tunamods.customglint.module.recipe;

import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.level.Level;

/** Crafting: GlintTrimItem (center, with a pattern and at least one color) surrounded by 8 Glowstone Dust
 *  -> the same trim with glowing=true. */
public class GlintGlowTrimRecipe extends CustomRecipe {
    /** 3x3 grid index of the middle slot, where the trim goes. */
    private static final int CENTER = 4;

    public static final RecipeSerializer<GlintGlowTrimRecipe> SERIALIZER = ModRecipes.unitSerializer(new GlintGlowTrimRecipe());

    public GlintGlowTrimRecipe() {}

    @Override
    public boolean matches(CraftingInput pInv, Level pLevel) {
        if (pInv.width() != 3 || pInv.height() != 3) return false;
        for (int i = 0; i < 9; i++) {
            ItemStack s = pInv.getItem(i);
            if (i == CENTER) {
                if (!(s.getItem() instanceof GlintTrimItem)) return false;
                if (GlintTrimItem.getPattern(s) == null) return false;
                if (GlintTrimItem.getColors(s).length == 0) return false;
            } else {
                if (!s.is(Items.GLOWSTONE_DUST)) return false;
            }
        }
        return true;
    }

    @Override
    public ItemStack assemble(CraftingInput pInv) {
        ItemStack trim = pInv.getItem(CENTER);
        if (trim.isEmpty() || !(trim.getItem() instanceof GlintTrimItem)) return ItemStack.EMPTY;
        ItemStack result = trim.copy();
        result.setCount(1);
        GlintTrimItem.setGlowing(result, true);
        CustomGlint.setGlowing(result, true);
        return result;
    }

    @Override
    public boolean isSpecial() { return true; }

    @Override
    public RecipeSerializer<? extends CustomRecipe> getSerializer() {
        return SERIALIZER;
    }
}
