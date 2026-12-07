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
    public void inventoryTick(ItemStack stack, ServerLevel level, Entity entity, EquipmentSlot slot) {
        ModItemGlints.dropLegacyGlint(stack, typeGlint);
    }

    @Override
    public void appendHoverText(ItemStack stack, Item.TooltipContext context, TooltipDisplay display,
                                Consumer<Component> tooltip, TooltipFlag flag) {
        tooltip.accept(Component.translatable("item.customglint.glint_tear.desc").withStyle(ChatFormatting.GRAY));
        String mode = simultaneous ? "item.customglint.glint_tear_simultaneous" : "item.customglint.glint_tear_sequential";
        tooltip.accept(Component.translatable(mode + ".mode",
                Component.translatable(mode + ".word").withStyle(ChatFormatting.AQUA)).withStyle(ChatFormatting.GRAY));
    }
}
