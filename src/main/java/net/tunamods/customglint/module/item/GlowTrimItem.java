package net.tunamods.customglint.module.item;

import net.tunamods.customglint.common.CustomGlint;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.TooltipDisplay;

import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/** A colored outline glow with no glint design, applied at a smithing table. */
public class GlowTrimItem extends Item {

    // The Glow Trim's key in the Glint Table's design library. Not the "glow" design in GlintTrimItem.PATTERNS.
    public static final String STORAGE_KEY = "glow_trim";

    public GlowTrimItem(Properties pProperties) {
        super(pProperties);
    }

    public static int[] getColors(ItemStack stack) {
        return TrimColors.toIntArray(stack.getOrDefault(ModComponents.GLOW_TRIM.get(), List.of()));
    }

    public static void setColors(ItemStack stack, int[] colors) {
        stack.set(ModComponents.GLOW_TRIM.get(), TrimColors.toList(colors));
        applyPreview(stack, colors);
    }

    public static boolean addColor(ItemStack stack, int color) {
        int[] current = getColors(stack);
        if (current.length >= CustomGlint.MAX_COLORS_PER_LAYER) return false;
        int[] next = Arrays.copyOf(current, current.length + 1);
        next[current.length] = color;
        setColors(stack, next);
        return true;
    }

    public static ItemStack mergeColors(ItemStack first, ItemStack second) {
        ItemStack result = first.copy();
        result.setCount(1);
        setColors(result, TrimColors.merge(getColors(first), getColors(second), CustomGlint.MAX_COLORS_PER_LAYER));
        return result;
    }

    private static void applyPreview(ItemStack stack, int[] colors) {
        if (colors.length == 0) return;
        CustomGlint.setGlowColors(stack, colors);
    }

    @Override
    public void appendHoverText(ItemStack pStack, Item.TooltipContext pContext, TooltipDisplay pDisplay, Consumer<Component> pTooltipComponents, TooltipFlag pIsAdvanced) {
        int[] colors = getColors(pStack);
        if (colors.length == 0) {
            pTooltipComponents.accept(Component.translatable("item.customglint.trim.no_color"));
            return;
        }
        pTooltipComponents.accept(Component.translatable("item.customglint.glow_trim.desc").withStyle(ChatFormatting.YELLOW));
        pTooltipComponents.accept(GlintTrimItem.colorLine("", colors));
    }
}
