package net.tunamods.customglint.module.recipe;

import com.mojang.serialization.MapCodec;

import net.minecraft.core.HolderLookup;
import net.minecraft.core.NonNullList;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.SmithingRecipe;
import net.minecraft.world.item.crafting.SmithingRecipeInput;
import net.minecraft.world.level.Level;

import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.ModItemGlints;
import net.tunamods.customglint.module.item.GlowTrimItem;
import net.tunamods.customglint.module.item.ModItems;

/**
 * Smithing: Glint Trim (template) + base item + Glowstone Dust → the base item wearing the trim's glint.
 * The glow-only counterpart is {@link GlowTrimSmithingRecipe}.
 */
public class GlintTrimSmithingRecipe implements SmithingRecipe {
    public static final Serializer SERIALIZER = new Serializer();

    public GlintTrimSmithingRecipe() {}

    @Override
    public boolean isTemplateIngredient(ItemStack stack) {
        return stack.getItem() instanceof GlintTrimItem
                && GlintTrimItem.getPattern(stack) != null
                && GlintTrimItem.getColors(stack).length > 0;
    }

    @Override
    public boolean isBaseIngredient(ItemStack stack) {
        // Glowstone is the addition, never the base. Excluding it here lets the smithing menu's shift-click
        // router fall through to the addition slot instead of short-circuiting on the (occupied) base slot.
        return !stack.isEmpty()
                && !stack.is(Items.GLOWSTONE_DUST)
                && !(stack.getItem() instanceof GlintTrimItem)
                && !ModItemGlints.keepsOwnLook(stack)
                && !(stack.getItem() instanceof GlowTrimItem);
    }

    @Override
    public boolean isAdditionIngredient(ItemStack stack) {
        return stack.is(Items.GLOWSTONE_DUST);
    }

    @Override
    public boolean matches(SmithingRecipeInput pInput, Level pLevel) {
        return isTemplateIngredient(pInput.getItem(0))
                && isBaseIngredient(pInput.getItem(1))
                && isAdditionIngredient(pInput.getItem(2));
    }

    @Override
    public ItemStack assemble(SmithingRecipeInput pInput, HolderLookup.Provider pRegistryAccess) {
        ItemStack template = pInput.getItem(0);
        ItemStack base     = pInput.getItem(1);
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
            CustomGlint.write(result, CustomGlint.ensureChromaticSeeds(preview.layers()));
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
        NonNullList<Ingredient> list = NonNullList.create();
        list.add(Ingredient.of(GlintTrimItem.example(CustomGlint.WAVE, 0xFFFF0000)));
        list.add(Ingredient.of(Items.DIAMOND_SWORD, Items.DIAMOND_CHESTPLATE, Items.BOW, Items.BOOK, Items.ELYTRA));
        list.add(Ingredient.of(Items.GLOWSTONE_DUST));
        return list;
    }

    @Override
    public NonNullList<ItemStack> getRemainingItems(SmithingRecipeInput pInput) {
        return NonNullList.withSize(pInput.size(), ItemStack.EMPTY);
    }

    @Override
    public ItemStack getResultItem(HolderLookup.Provider pRegistryAccess) {
        return CustomGlint.glinted(Items.DIAMOND_SWORD, CustomGlint.WAVE, new int[]{0xFFFF0000});
    }

    @Override
    public RecipeSerializer<?> getSerializer() {
        return SERIALIZER;
    }

    public static class Serializer implements RecipeSerializer<GlintTrimSmithingRecipe> {
        // Stateless recipe: share ONE instance between both codecs. StreamCodec.unit validates on encode that
        // the value == the captured instance (identity, no equals override), so the map codec must decode that
        // SAME singleton, not a fresh `new` each load; otherwise recipe sync throws "Can't encode ...".
        private static final GlintTrimSmithingRecipe INSTANCE = new GlintTrimSmithingRecipe();
        private static final MapCodec<GlintTrimSmithingRecipe> CODEC =
                MapCodec.unit(INSTANCE);
        private static final StreamCodec<RegistryFriendlyByteBuf, GlintTrimSmithingRecipe> STREAM_CODEC =
                StreamCodec.unit(INSTANCE);

        @Override
        public MapCodec<GlintTrimSmithingRecipe> codec() {
            return CODEC;
        }

        @Override
        public StreamCodec<RegistryFriendlyByteBuf, GlintTrimSmithingRecipe> streamCodec() {
            return STREAM_CODEC;
        }
    }
}
