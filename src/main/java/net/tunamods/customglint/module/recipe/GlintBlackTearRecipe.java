package net.tunamods.customglint.module.recipe;

import net.minecraft.core.NonNullList;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.CraftingContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.SimpleCraftingRecipeSerializer;
import net.minecraft.world.level.Level;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.ModItems;

/** Black Tear + any glinted item gives the item with its glint and glow stripped. A Glint Trim keeps its design so
 *  it stays a usable blank; everything else loses the whole tag. */
public class GlintBlackTearRecipe extends AbstractTearRecipe {

    public static final SimpleCraftingRecipeSerializer<GlintBlackTearRecipe> SERIALIZER =
            new SimpleCraftingRecipeSerializer<>(GlintBlackTearRecipe::new);

    public GlintBlackTearRecipe(ResourceLocation id, CraftingBookCategory category) {
        super(id, category);
    }

    @Override
    protected boolean isTear(ItemStack stack) {
        return stack.getItem() == ModItems.GLINT_BLACK_TEAR.get();
    }

    // The piece's own glint, or the one on its armor trim. Either is something to strip.
    @Override
    protected boolean isTarget(ItemStack stack) {
        return CustomGlint.has(stack) || CustomGlint.hasTrim(stack);
    }

    @Override
    protected ItemStack apply(ItemStack tear, ItemStack glinted) {
        ItemStack result = glinted.copy();
        result.setCount(1);
        if (result.getItem() instanceof GlintTrimItem) {
            ResourceLocation pattern = GlintTrimItem.getPattern(result);
            if (pattern == null) {
                CustomGlint.Data data = CustomGlint.read(result);
                if (data != null && data.layers().length > 0) pattern = data.layers()[0].design();
            }
            if (result.hasTag()) {
                result.getTag().remove(GlintTrimItem.COLORS_TAG);
                result.getTag().remove(GlintTrimItem.SPEED_TAG);
                result.getTag().remove(GlintTrimItem.SCALE_TAG);
                result.getTag().remove(GlintTrimItem.GLOWING_TAG);
                // and the rest of what a build leaves behind, or the blank would not stack with a fresh one
                result.getTag().remove(GlintTrimItem.SCROLL_TAG);
                result.getTag().remove(GlintTrimItem.OFFSET_TAG);
                result.getTag().remove(GlintTrimItem.SEED_TAG);
            }
            CustomGlint.remove(result);
            if (pattern != null) GlintTrimItem.setPattern(result, pattern);
        } else {
            CustomGlint.remove(result);
            CustomGlint.removeTrim(result);
        }
        return result;
    }

    @Override
    public ItemStack getResultItem(RegistryAccess pRegistryAccess) {
        return new ItemStack(Items.DIAMOND_SWORD);
    }

    @Override
    public NonNullList<Ingredient> getIngredients() {
        NonNullList<Ingredient> list = NonNullList.create();
        list.add(Ingredient.of(ModItems.GLINT_BLACK_TEAR.get().getDefaultInstance()));
        list.add(Ingredient.of(
            CustomGlint.glinted(Items.DIAMOND_SWORD, CustomGlint.WAVE, new int[]{0xFFFF0000}),
            CustomGlint.glinted(Items.GOLDEN_CHESTPLATE, CustomGlint.SPARKLE, new int[]{0xFF00AAFF}),
            CustomGlint.glinted(Items.BOW, CustomGlint.STARS, new int[]{0xFFFFFF00}),
            CustomGlint.glinted(Items.BOOK, CustomGlint.PULSE, new int[]{0xFF8800CC})
        ));
        return list;
    }

    @Override
    public RecipeSerializer<?> getSerializer() {
        return SERIALIZER;
    }
}
