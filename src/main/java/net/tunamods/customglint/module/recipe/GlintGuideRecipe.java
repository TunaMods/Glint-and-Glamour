package net.tunamods.customglint.module.recipe;

import com.mojang.serialization.MapCodec;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.level.Level;
import net.tunamods.customglint.module.guide.GlintGuide;
import net.tunamods.customglint.module.item.ModItems;

/** Any Glint Trim or Glow Trim with a Book makes a fresh Glint Guide. JEI shows it through the plugin's own display. */
public class GlintGuideRecipe extends CustomRecipe {

    private static final GlintGuideRecipe INSTANCE = new GlintGuideRecipe();
    public static final MapCodec<GlintGuideRecipe> MAP_CODEC = MapCodec.unit(INSTANCE);
    public static final StreamCodec<RegistryFriendlyByteBuf, GlintGuideRecipe> STREAM_CODEC = StreamCodec.unit(INSTANCE);
    public static final RecipeSerializer<GlintGuideRecipe> SERIALIZER = new RecipeSerializer<>(MAP_CODEC, STREAM_CODEC);

    public GlintGuideRecipe() {}

    private static boolean isTrim(ItemStack s) {
        return s.is(ModItems.GLINT_TRIM.get()) || s.is(ModItems.GLOW_TRIM.get());
    }

    @Override
    public boolean matches(CraftingInput inv, Level level) {
        int trims = 0, books = 0;
        for (int i = 0; i < inv.size(); i++) {
            ItemStack s = inv.getItem(i);
            if (s.isEmpty()) continue;
            if (isTrim(s)) trims++;
            else if (s.is(Items.BOOK)) books++;
            else return false;
        }
        return trims == 1 && books == 1;
    }

    @Override
    public ItemStack assemble(CraftingInput inv) {
        return GlintGuide.create();
    }

    // A custom recipe has no display for the recipe book, like the other trim recipes here.
    @Override
    public boolean isSpecial() {
        return true;
    }

    @Override
    public RecipeSerializer<? extends CustomRecipe> getSerializer() {
        return SERIALIZER;
    }
}
