package net.tunamods.customglint.module.item;

import java.util.List;

import javax.annotation.Nullable;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;
import net.tunamods.customglint.common.CustomGlint;

/** At the Glint Table it sets a colour shard to any custom hex; one is used per printed custom colour. */
public class RainbowDyeItem extends Item {

    private static final int[] RAINBOW = {
        0xFFFF0000, 0xFFFF8000, 0xFFFFFF00, 0xFF00FF00, 0xFF00FFFF, 0xFF0000FF, 0xFF8800FF
    };

    static final CustomGlint.Data TYPE_GLINT = ModItemGlints.single(CustomGlint.SOLID, RAINBOW, false);

    public RainbowDyeItem(Properties properties) {
        super(properties);
    }

    @Override
    public void inventoryTick(ItemStack stack, Level level, Entity entity, int slot, boolean selected) {
        ModItemGlints.dropLegacyGlint(stack, level, TYPE_GLINT);
    }

    @Override
    public void appendHoverText(ItemStack pStack, @Nullable Level pLevel, List<Component> pTooltipComponents, TooltipFlag pIsAdvanced) {
        pTooltipComponents.add(Component.translatable("item.customglint.rainbow_dye.desc").withStyle(ChatFormatting.GRAY));
    }
}
