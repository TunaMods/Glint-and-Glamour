package net.tunamods.customglint.module.item;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.TooltipDisplay;
import net.tunamods.customglint.common.CustomGlint;

import java.util.function.Consumer;

public class GlintBlackTearItem extends Item {

    static final CustomGlint.Data TYPE_GLINT = ModItemGlints.single(CustomGlint.SOLID,
            new int[]{ CustomGlint.BLACK, CustomGlint.WHITE }, false);

    public GlintBlackTearItem(Properties properties) {
        super(properties);
    }

    @Override
    public void inventoryTick(ItemStack stack, ServerLevel level, Entity entity, EquipmentSlot slot) {
        ModItemGlints.dropLegacyGlint(stack, TYPE_GLINT);
    }

    // Strips the mob's own glint and glow, never its equipment. PASS when it has none, so the tear isn't spent
    // and other handlers still run.
    @Override
    public InteractionResult interactLivingEntity(ItemStack stack, Player player, LivingEntity entity, InteractionHand hand) {
        if (player.level().isClientSide()) {
            return CustomGlint.hasEntity(entity) ? InteractionResult.SUCCESS : InteractionResult.PASS;
        }
        if (!CustomGlint.hasEntity(entity)) return InteractionResult.PASS;
        CustomGlint.removeEntity(entity);
        if (!player.getAbilities().instabuild) stack.shrink(1);
        return InteractionResult.CONSUME;
    }

    @Override
    public void appendHoverText(ItemStack stack, Item.TooltipContext context, TooltipDisplay display,
                                Consumer<Component> tooltip, TooltipFlag flag) {
        tooltip.accept(Component.translatable("item.customglint.glint_black_tear.desc").withStyle(ChatFormatting.GRAY));
        tooltip.accept(Component.translatable("item.customglint.glint_black_tear.desc2").withStyle(ChatFormatting.GRAY));
        tooltip.accept(Component.translatable("item.customglint.glint_black_tear.desc3").withStyle(ChatFormatting.GRAY));
    }
}
