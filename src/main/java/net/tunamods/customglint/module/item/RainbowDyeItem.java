package net.tunamods.customglint.module.item;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.TooltipDisplay;
import net.tunamods.customglint.common.CustomGlint;

import java.util.function.Consumer;

/** The Glint Table's custom-hex dye: one is used up per printed custom color. */
public class RainbowDyeItem extends Item {
    private static final int[] RAINBOW = {
        0xFFFF0000, 0xFFFF8000, 0xFFFFFF00, 0xFF00FF00, 0xFF00FFFF, 0xFF0000FF, 0xFF8800FF
    };
    static final CustomGlint.Data TYPE_GLINT = ModItemGlints.single(CustomGlint.SOLID, RAINBOW, false);

    public RainbowDyeItem(Properties properties) {
        super(properties);
    }

    @Override
    public void inventoryTick(ItemStack stack, ServerLevel level, Entity entity, EquipmentSlot slot) {
        ModItemGlints.dropLegacyGlint(stack, TYPE_GLINT);
    }

    @Override
    public void appendHoverText(ItemStack stack, Item.TooltipContext context, TooltipDisplay display,
                                Consumer<Component> tooltip, TooltipFlag flag) {
        tooltip.accept(Component.translatable("item.customglint.rainbow_dye.desc").withStyle(ChatFormatting.GRAY));
    }
}
