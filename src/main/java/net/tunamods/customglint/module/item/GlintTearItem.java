package net.tunamods.customglint.module.item;

import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;
import net.tunamods.customglint.common.CustomGlint;

public class GlintTearItem extends Item {
    private final boolean simultaneous;
    private final CustomGlint.Data typeGlint;

    public GlintTearItem(Properties properties, boolean simultaneous) {
        super(properties);
        this.simultaneous = simultaneous;
        this.typeGlint = ModItemGlints.single(CustomGlint.WAVE,
                new int[]{ 0xFFFF0000, 0xFF00FF00, 0xFF0000FF }, simultaneous);
    }

    public CustomGlint.Data typeGlint() { return typeGlint; }

    @Override
    public void inventoryTick(ItemStack stack, Level level, Entity entity, int slot, boolean selected) {
        ModItemGlints.dropLegacyGlint(stack, level, typeGlint);
    }

    @Override
    public void appendHoverText(ItemStack pStack, Item.TooltipContext pLevel, List<Component> pTooltipComponents, TooltipFlag pIsAdvanced) {
        pTooltipComponents.add(Component.translatable("item.customglint.glint_tear.desc").withStyle(ChatFormatting.GRAY));
        String mode = simultaneous ? "item.customglint.glint_tear_simultaneous" : "item.customglint.glint_tear_sequential";
        pTooltipComponents.add(Component.translatable(mode + ".mode",
                Component.translatable(mode + ".word").withStyle(ChatFormatting.AQUA)).withStyle(ChatFormatting.GRAY));
    }
}
