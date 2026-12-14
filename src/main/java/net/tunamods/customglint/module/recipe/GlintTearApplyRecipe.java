package net.tunamods.customglint.module.recipe;

import com.mojang.serialization.MapCodec;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.ModItems;

public class GlintTearApplyRecipe extends AbstractTearRecipe {
    private static final GlintTearApplyRecipe INSTANCE = new GlintTearApplyRecipe();
    public static final MapCodec<GlintTearApplyRecipe> MAP_CODEC = MapCodec.unit(INSTANCE);
    public static final StreamCodec<RegistryFriendlyByteBuf, GlintTearApplyRecipe> STREAM_CODEC = StreamCodec.unit(INSTANCE);
    public static final RecipeSerializer<GlintTearApplyRecipe> SERIALIZER = new RecipeSerializer<>(MAP_CODEC, STREAM_CODEC);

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
        boolean simultaneous = tear.getItem() == ModItems.GLINT_TEAR_SIMULTANEOUS.get();
        CustomGlint.Data data = CustomGlint.read(glinted);
        if (data == null) return ItemStack.EMPTY;
        ItemStack result = glinted.copy();
        result.setCount(1);
        CustomGlint.Layer[] src = data.layers();
        CustomGlint.Layer[] newLayers = new CustomGlint.Layer[src.length];
        for (int i = 0; i < src.length; i++) newLayers[i] = src[i].withSimultaneous(simultaneous);
        CustomGlint.write(result, newLayers);
        return result;
    }

    @Override
    public RecipeSerializer<? extends CustomRecipe> getSerializer() {
        return SERIALIZER;
    }
}
