package net.tunamods.customglint.module.recipe;

import com.mojang.serialization.MapCodec;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.ModItems;

/** Black Tear + any glinted item gives the item with its glint and glow stripped. A Glint Trim keeps its design so
 *  it stays a usable blank. */
public class GlintBlackTearRecipe extends AbstractTearRecipe {
    private static final GlintBlackTearRecipe INSTANCE = new GlintBlackTearRecipe();
    public static final MapCodec<GlintBlackTearRecipe> MAP_CODEC = MapCodec.unit(INSTANCE);
    public static final StreamCodec<RegistryFriendlyByteBuf, GlintBlackTearRecipe> STREAM_CODEC = StreamCodec.unit(INSTANCE);
    public static final RecipeSerializer<GlintBlackTearRecipe> SERIALIZER = new RecipeSerializer<>(MAP_CODEC, STREAM_CODEC);

    public GlintBlackTearRecipe() {}

    @Override
    protected boolean isTear(ItemStack stack) {
        return stack.getItem() == ModItems.GLINT_BLACK_TEAR.get();
    }

    // The piece's own glint, or the one on its armor trim.
    @Override
    protected boolean isTarget(ItemStack stack) {
        return CustomGlint.has(stack) || CustomGlint.hasTrim(stack);
    }

    @Override
    protected ItemStack apply(ItemStack tear, ItemStack glinted) {
        ItemStack result = glinted.copy();
        result.setCount(1);
        if (result.getItem() instanceof GlintTrimItem) {
            Identifier pattern = GlintTrimItem.getPattern(result);
            if (pattern == null) {
                CustomGlint.Data data = CustomGlint.read(result);
                if (data != null && data.layers().length > 0) pattern = data.layers()[0].design();
            }
            GlintTrimItem.clear(result);
            CustomGlint.remove(result);
            if (pattern != null) GlintTrimItem.setPattern(result, pattern);
        } else {
            CustomGlint.remove(result);
            CustomGlint.removeTrim(result);
        }
        return result;
    }

    @Override
    public RecipeSerializer<? extends CustomRecipe> getSerializer() {
        return SERIALIZER;
    }
}
