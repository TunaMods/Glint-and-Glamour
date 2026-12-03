package net.tunamods.customglint.module.item;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;

import net.tunamods.customglint.module.recipe.TrimPowderRecipe;

import javax.annotation.Nullable;
import java.util.List;

public class TrimPowderItem extends Item {
    public TrimPowderItem(Properties properties) {
        super(properties);
    }

    @Override
    public void appendHoverText(ItemStack stack, @Nullable Level level, List<Component> tooltip, TooltipFlag flag) {
        tooltip.add(Component.translatable("item.customglint.trim_powder.desc").withStyle(ChatFormatting.GRAY));
    }
}
