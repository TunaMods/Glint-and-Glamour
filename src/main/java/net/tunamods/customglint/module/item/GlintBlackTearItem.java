package net.tunamods.customglint.module.item;

import java.util.List;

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
import net.tunamods.customglint.common.CustomGlint;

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

    /**
     * Right-click on a mob: strip the entity's own glint + glowing + glowColors (the per-instance
     * data set via {@link CustomGlint#writeEntity}/{@link CustomGlint#setEntityGlowColors}/
     * {@link CustomGlint#setEntityGlowing}). Does not touch the mob's equipment. Consumes one tear
     * per successful cleanup. Returns PASS when nothing was changed so the tear isn't wasted and
     * other interaction handlers can run. Server-side mutates the synced attachment (NeoForge auto-syncs
     * it to trackers); client returns SUCCESS for the swing animation.
     */
    @Override
    public InteractionResult interactLivingEntity(ItemStack stack, Player player, LivingEntity entity, InteractionHand hand) {
        if (player.level().isClientSide) {
            return CustomGlint.hasEntity(entity) ? InteractionResult.SUCCESS : InteractionResult.PASS;
        }
        if (!CustomGlint.hasEntity(entity)) return InteractionResult.PASS;
        CustomGlint.removeEntity(entity);
        if (!player.getAbilities().instabuild) stack.shrink(1);
        return InteractionResult.CONSUME;
    }

    @Override
    public void appendHoverText(ItemStack pStack, Item.TooltipContext pLevel, List<Component> pTooltipComponents, TooltipFlag pIsAdvanced) {
        pTooltipComponents.add(Component.translatable("item.customglint.glint_black_tear.desc").withStyle(ChatFormatting.GRAY));
        pTooltipComponents.add(Component.translatable("item.customglint.glint_black_tear.desc2").withStyle(ChatFormatting.GRAY));
        pTooltipComponents.add(Component.translatable("item.customglint.glint_black_tear.desc3").withStyle(ChatFormatting.GRAY));
    }
}
