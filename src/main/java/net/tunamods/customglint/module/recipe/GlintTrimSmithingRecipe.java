package net.tunamods.customglint.module.recipe;

import net.tunamods.customglint.module.item.ModItems;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import com.mojang.serialization.MapCodec;
import java.util.Optional;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.SimpleSmithingRecipe;
import net.minecraft.world.item.crafting.SmithingRecipeInput;

public class GlintTrimSmithingRecipe extends AbstractTrimSmithingRecipe {
    public static final MapCodec<GlintTrimSmithingRecipe> MAP_CODEC =
            Recipe.CommonInfo.MAP_CODEC.xmap(GlintTrimSmithingRecipe::new, r -> r.commonInfo);
    public static final StreamCodec<RegistryFriendlyByteBuf, GlintTrimSmithingRecipe> STREAM_CODEC =
            Recipe.CommonInfo.STREAM_CODEC.map(GlintTrimSmithingRecipe::new, r -> r.commonInfo);
    public static final RecipeSerializer<GlintTrimSmithingRecipe> SERIALIZER = new RecipeSerializer<>(MAP_CODEC, STREAM_CODEC);

    public GlintTrimSmithingRecipe() { this(new Recipe.CommonInfo(false)); }
    public GlintTrimSmithingRecipe(Recipe.CommonInfo commonInfo) { super(commonInfo); }

    @Override
    protected boolean isTemplateIngredient(ItemStack stack) {
        return stack.getItem() instanceof GlintTrimItem
                && GlintTrimItem.getPattern(stack) != null
                && GlintTrimItem.getColors(stack).length > 0;
    }

    @Override
    public ItemStack assemble(SmithingRecipeInput pInput) {
        ItemStack template = pInput.getItem(0);
        ItemStack base     = pInput.getItem(1);
        Identifier pattern = GlintTrimItem.getPattern(template);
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
    public Optional<Ingredient> templateIngredient() {
        return Optional.of(Ingredient.of(ModItems.GLINT_TRIM.get()));
    }

    @Override
    public RecipeSerializer<? extends SimpleSmithingRecipe> getSerializer() {
        return SERIALIZER;
    }
}
