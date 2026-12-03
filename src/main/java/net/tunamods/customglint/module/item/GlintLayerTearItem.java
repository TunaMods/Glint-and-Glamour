package net.tunamods.customglint.module.item;

import net.tunamods.customglint.common.CustomGlint;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;

import javax.annotation.Nullable;
import java.util.List;

public class GlintLayerTearItem extends Item {

    static final CustomGlint.Data TYPE_GLINT = ModItemGlints.single(CustomGlint.SOLID,
            new int[]{ CustomGlint.YELLOW, CustomGlint.BLACK }, false);

    public GlintLayerTearItem(Properties properties) {
        super(properties);
    }

    @Override
    public void inventoryTick(ItemStack stack, Level level, Entity entity, int slot, boolean selected) {
        ModItemGlints.dropLegacyGlint(stack, level, TYPE_GLINT);
    }

    @Override
    public void appendHoverText(ItemStack pStack, @Nullable Level pLevel, List<Component> pTooltipComponents, TooltipFlag pIsAdvanced) {
        pTooltipComponents.add(Component.translatable("item.customglint.glint_layer_tear.desc").withStyle(ChatFormatting.GRAY));
        pTooltipComponents.add(Component.translatable("item.customglint.glint_layer_tear.desc2").withStyle(ChatFormatting.GRAY));
    }
}
