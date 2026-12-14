package net.tunamods.customglint.module.recipe;

import net.minecraft.core.NonNullList;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.SimpleCraftingRecipeSerializer;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintMobTearItem;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.ModItems;

/** A tear that is already loaded can be loaded again. */
public class GlintMobTearRecipe extends AbstractTearRecipe {

    public static final SimpleCraftingRecipeSerializer<GlintMobTearRecipe> SERIALIZER =
            new SimpleCraftingRecipeSerializer<>(GlintMobTearRecipe::new);

    public GlintMobTearRecipe(ResourceLocation id, CraftingBookCategory category) {
        super(id, category);
    }

    @Override
    protected boolean isTear(ItemStack stack) {
        return stack.getItem() == ModItems.GLINT_MOB_TEAR.get();
    }

    // Anything with a glint or glow of its own, except a blank Glint Trim, which has nothing to give.
    @Override
    protected boolean isTarget(ItemStack s) {
        if (!CustomGlint.has(s)) return false;
        return !(s.getItem() instanceof GlintTrimItem) || !isBlankTrim(s);
    }

    private static boolean isBlankTrim(ItemStack trim) {
        ResourceLocation pattern = GlintTrimItem.getPattern(trim);
        return GlintTrimItem.getColors(trim).length == 0 && (pattern == null || !CustomGlint.isChromatic(pattern));
    }

    @Override
    protected ItemStack apply(ItemStack tear, ItemStack source) {
        return loaded(source);
    }

    // A glowing trim keeps its glow flag outside the glint sub-tag, so it is carried over as the trim smithing
    // recipe does.
    public static ItemStack loaded(ItemStack source) {
        ItemStack result = new ItemStack(ModItems.GLINT_MOB_TEAR.get());
        CustomGlint.writeItemTag(result, CustomGlint.itemGlintTag(source));
        if (source.getItem() instanceof GlintTrimItem && GlintTrimItem.isGlowing(source)) CustomGlint.setGlowing(result, true);
        return GlintMobTearItem.isLoaded(result) ? result : ItemStack.EMPTY;
    }

    @Override
    public ItemStack getResultItem(RegistryAccess registryAccess) {
        return loaded(GlintTrimItem.example(CustomGlint.WAVE, 0xFFFF0000, 0xFF0000FF));
    }

    @Override
    public NonNullList<Ingredient> getIngredients() {
        NonNullList<Ingredient> list = NonNullList.create();
        list.add(Ingredient.of(ModItems.GLINT_MOB_TEAR.get().getDefaultInstance()));
        list.add(Ingredient.of(
            GlintTrimItem.example(CustomGlint.WAVE, 0xFFFF0000, 0xFF0000FF),
            GlintTrimItem.example(CustomGlint.SPARKLE, 0xFF00AAFF),
            CustomGlint.glinted(Items.DIAMOND_SWORD, CustomGlint.STARS, new int[]{0xFFFFAA00})
        ));
        return list;
    }

    @Override
    public RecipeSerializer<?> getSerializer() {
        return SERIALIZER;
    }
}
