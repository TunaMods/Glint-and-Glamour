package net.tunamods.customglint.module.recipe;

import com.mojang.serialization.MapCodec;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;

public class GlintTrimDyeRecipe extends AbstractTrimDyeRecipe {
    private static final GlintTrimDyeRecipe INSTANCE = new GlintTrimDyeRecipe();
    public static final MapCodec<GlintTrimDyeRecipe> MAP_CODEC = MapCodec.unit(INSTANCE);
    public static final StreamCodec<RegistryFriendlyByteBuf, GlintTrimDyeRecipe> STREAM_CODEC = StreamCodec.unit(INSTANCE);
    public static final RecipeSerializer<GlintTrimDyeRecipe> SERIALIZER = new RecipeSerializer<>(MAP_CODEC, STREAM_CODEC);

    public GlintTrimDyeRecipe() {}

    // Not a multi-layer trim: its layers keep their own colors (see GlintTrimItem.isMultiLayer), so the dye
    // would be spent on a config nothing draws from.
    @Override
    protected boolean isTrim(ItemStack s) {
        return s.getItem() instanceof GlintTrimItem && GlintTrimItem.getPattern(s) != null
                && !GlintTrimItem.isMultiLayer(s);
    }

    @Override
    protected boolean trimQualifies(ItemStack trim) {
        return GlintTrimItem.getColors(trim).length < CustomGlint.MAX_COLORS_PER_LAYER;
    }

    @Override
    protected ItemStack applyDye(ItemStack trimCopy, DyeColor dye) {
        GlintTrimItem.addColor(trimCopy, GlintTrimItem.DYE_COLORS[dye.ordinal()]);
        return trimCopy;
    }

    @Override
    public RecipeSerializer<? extends CustomRecipe> getSerializer() {
        return SERIALIZER;
    }
}
