package net.tunamods.customglint.module.recipe;

import com.mojang.serialization.MapCodec;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintMobTearItem;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.ModItems;

/** A tear that is already loaded can be loaded again. */
public class GlintMobTearRecipe extends AbstractTearRecipe {
    private static final GlintMobTearRecipe INSTANCE = new GlintMobTearRecipe();
    public static final MapCodec<GlintMobTearRecipe> MAP_CODEC = MapCodec.unit(INSTANCE);
    public static final StreamCodec<RegistryFriendlyByteBuf, GlintMobTearRecipe> STREAM_CODEC = StreamCodec.unit(INSTANCE);
    public static final RecipeSerializer<GlintMobTearRecipe> SERIALIZER = new RecipeSerializer<>(MAP_CODEC, STREAM_CODEC);

    public GlintMobTearRecipe() {}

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
        Identifier pattern = GlintTrimItem.getPattern(trim);
        return GlintTrimItem.getColors(trim).length == 0 && (pattern == null || !CustomGlint.isChromatic(pattern));
    }

    @Override
    protected ItemStack apply(ItemStack tear, ItemStack source) {
        return loaded(source);
    }

    // A glowing trim keeps its glow flag in its trim config, so it is carried over as the trim smithing recipe does.
    public static ItemStack loaded(ItemStack source) {
        ItemStack result = new ItemStack(ModItems.GLINT_MOB_TEAR.get());
        CustomGlint.writeState(result, CustomGlint.readState(source));
        if (source.getItem() instanceof GlintTrimItem && GlintTrimItem.isGlowing(source)) CustomGlint.setGlowing(result, true);
        return GlintMobTearItem.isLoaded(result) ? result : ItemStack.EMPTY;
    }

    @Override
    public RecipeSerializer<? extends CustomRecipe> getSerializer() {
        return SERIALIZER;
    }
}
