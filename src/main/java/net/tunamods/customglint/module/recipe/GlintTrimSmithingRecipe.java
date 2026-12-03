package net.tunamods.customglint.module.recipe;

import net.minecraft.core.NonNullList;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;

/** Smithing: Glint Trim (template) + base item + Glowstone Dust → the base item carrying the trim's glint. */
public class GlintTrimSmithingRecipe extends AbstractTrimSmithingRecipe {
    public static final RecipeSerializer<GlintTrimSmithingRecipe> SERIALIZER =
            new SimpleSmithingSerializer<>(GlintTrimSmithingRecipe::new);

    public GlintTrimSmithingRecipe(ResourceLocation id) {
        super(id);
    }

    @Override
    public boolean isTemplateIngredient(ItemStack stack) {
        if (!(stack.getItem() instanceof GlintTrimItem)) return false;
        ResourceLocation pattern = GlintTrimItem.getPattern(stack);
        // Chromatic trims render from a procedural palette and are valid with zero colors.
        return pattern != null
                && (GlintTrimItem.getColors(stack).length > 0 || CustomGlint.isChromatic(pattern));
    }

    @Override
    public ItemStack assemble(Container pContainer, RegistryAccess pRegistryAccess) {
        ItemStack template = pContainer.getItem(0);
        ItemStack base     = pContainer.getItem(1);
        ResourceLocation pattern = GlintTrimItem.getPattern(template);
        int[] colors             = GlintTrimItem.getColors(template);
        if (pattern == null || (colors.length == 0 && !CustomGlint.isChromatic(pattern))) return ItemStack.EMPTY;
        ItemStack result = base.copy();
        result.setCount(1);
        // The trim's own layers as they stand, one or many: its scroll direction and offset, its chromatic
        // seed, and whether each layer blends and cycles. Rebuilding one layer from a handful of those lost
        // the rest, so a static or directional trim scrolled east on the item and every smithed chromatic
        // item shared one slick.
        CustomGlint.Data preview = CustomGlint.read(template);
        if (preview != null) {
            CustomGlint.write(result, preview.layers());
        } else {
            CustomGlint.write(result, pattern, colors, GlintTrimItem.getSpeed(template), true,
                    GlintTrimItem.getScale(template), false, GlintTrimItem.getScrollDir(template),
                    GlintTrimItem.getScrollOffset(template), GlintTrimItem.getSeed(template));
        }
        // write() kept whatever glow the base item already had (a Glow Trim applied earlier). A glowing trim
        // replaces it with its own: the colors a table print gave it, or none for a glow that follows the
        // glint, and its cycle speed and blend.
        if (GlintTrimItem.isGlowing(template) || CustomGlint.isGlowing(template)) {
            CustomGlint.clearGlowColors(result);
            int[] glowColors = CustomGlint.getGlowColors(template);
            if (glowColors.length > 0) CustomGlint.setGlowColors(result, glowColors);
            CustomGlint.setGlowing(result, true);
            CustomGlint.setGlowAnim(result, CustomGlint.getGlowSpeed(template), CustomGlint.getGlowInterpolate(template));
        }
        return result;
    }

    @Override
    public NonNullList<Ingredient> getIngredients() {
        return ingredientsWithTemplate(GlintTrimItem.example(CustomGlint.WAVE, 0xFFFF0000));
    }

    @Override
    public ItemStack getResultItem(RegistryAccess pRegistryAccess) {
        return CustomGlint.glinted(Items.DIAMOND_SWORD, CustomGlint.WAVE, new int[]{0xFFFF0000});
    }

    @Override
    public RecipeSerializer<?> getSerializer() {
        return SERIALIZER;
    }
}
