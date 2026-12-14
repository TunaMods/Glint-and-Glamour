package net.tunamods.customglint.module.item;

import net.tunamods.customglint.common.CustomGlint;
import net.minecraft.ChatFormatting;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;

import javax.annotation.Nullable;
import java.util.Arrays;
import java.util.List;

/**
 * Carries outline glow colours only, no glint design. Smithing puts them on the target as its glow. Dyed and
 * merged like a Glint Trim, up to {@link CustomGlint#MAX_COLORS_PER_LAYER} colours.
 */
public class GlowTrimItem extends Item {
    public static final String COLORS_TAG = "colors";

    // The Glint Table's design library stores a Glow Trim under this name, since it has no design.
    public static final String STORAGE_KEY = "glow_trim";

    public GlowTrimItem(Properties pProperties) {
        super(pProperties);
    }

    public static int[] getColors(ItemStack stack) {
        if (!stack.hasTag() || !stack.getTag().contains(COLORS_TAG)) return new int[0];
        return stack.getTag().getIntArray(COLORS_TAG);
    }

    public static boolean addColor(ItemStack stack, int color) {
        int[] current = getColors(stack);
        if (current.length >= CustomGlint.MAX_COLORS_PER_LAYER) return false;
        int[] next = Arrays.copyOf(current, current.length + 1);
        next[current.length] = color;
        stack.getOrCreateTag().put(COLORS_TAG, new IntArrayTag(next));
        applyPreview(stack, next);
        return true;
    }

    // A display Glow Trim for recipe results and ingredients and the recipe viewers.
    public static ItemStack example(int... colors) {
        ItemStack stack = new ItemStack(ModItems.GLOW_TRIM.get());
        for (int c : colors) addColor(stack, c);
        return stack;
    }

    public static ItemStack mergeColors(ItemStack first, ItemStack second) {
        ItemStack result = first.copy();
        result.setCount(1);
        int[] merged = GlintTrimItem.mergedColors(getColors(first), getColors(second));
        result.getOrCreateTag().put(COLORS_TAG, new IntArrayTag(merged));
        applyPreview(result, merged);
        return result;
    }

    private static void applyPreview(ItemStack stack, int[] colors) {
        if (colors.length == 0) return;
        CustomGlint.setGlowColors(stack, colors);
    }

    @Override
    public void appendHoverText(ItemStack pStack, @Nullable Level pLevel, List<Component> pTooltipComponents, TooltipFlag pIsAdvanced) {
        int[] colors = getColors(pStack);
        if (colors.length == 0) {
            pTooltipComponents.add(Component.translatable("item.customglint.trim.no_color"));
            return;
        }
        pTooltipComponents.add(Component.translatable("item.customglint.glow_trim.desc").withStyle(ChatFormatting.YELLOW));
        pTooltipComponents.add(GlintTrimItem.colorLine("", colors));
    }
}
