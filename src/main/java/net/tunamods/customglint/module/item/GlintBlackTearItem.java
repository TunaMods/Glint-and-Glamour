package net.tunamods.customglint.module.item;

import net.tunamods.customglint.common.CustomGlint;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;
import net.tunamods.customglint.common.entity.EntityGlintEvents;

import javax.annotation.Nullable;
import java.util.List;

public class GlintBlackTearItem extends Item {

    static final CustomGlint.Data TYPE_GLINT = ModItemGlints.single(CustomGlint.SOLID,
            new int[]{ CustomGlint.BLACK, CustomGlint.WHITE }, false);

    public GlintBlackTearItem(Properties properties) {
        super(properties);
    }

    @Override
    public void inventoryTick(ItemStack stack, Level level, Entity entity, int slot, boolean selected) {
        ModItemGlints.dropLegacyGlint(stack, level, TYPE_GLINT);
    }

    // Never touches the mob's equipment. PASS when there is nothing to clear, so the tear survives.
    @Override
    public InteractionResult interactLivingEntity(ItemStack stack, Player player, LivingEntity entity, InteractionHand hand) {
        if (player.level().isClientSide) {
            return CustomGlint.hasEntity(entity) ? InteractionResult.SUCCESS : InteractionResult.PASS;
        }
        if (!CustomGlint.hasEntity(entity)) return InteractionResult.PASS;
        CustomGlint.removeEntity(entity);
        EntityGlintEvents.broadcast(entity);
        if (!player.getAbilities().instabuild) stack.shrink(1);
        return InteractionResult.CONSUME;
    }

    @Override
    public void appendHoverText(ItemStack pStack, @Nullable Level pLevel, List<Component> pTooltipComponents, TooltipFlag pIsAdvanced) {
        pTooltipComponents.add(Component.translatable("item.customglint.glint_black_tear.desc").withStyle(ChatFormatting.GRAY));
        pTooltipComponents.add(Component.translatable("item.customglint.glint_black_tear.desc2").withStyle(ChatFormatting.GRAY));
        pTooltipComponents.add(Component.translatable("item.customglint.glint_black_tear.desc3").withStyle(ChatFormatting.GRAY));
    }
}
