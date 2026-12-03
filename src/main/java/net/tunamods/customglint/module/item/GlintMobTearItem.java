package net.tunamods.customglint.module.item;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.entity.EntityGlintEvents;

import javax.annotation.Nullable;
import java.util.List;

/**
 * Carries a glint to a mob. Crafted with a colored Glint Trim or any glinted item ({@code GlintMobTearRecipe}), it
 * takes that glint and glow into its own NBT and shows it; right-clicking a mob then replaces the mob's glint and
 * glow with it, as the wand does, and uses the tear up. A blank tear shows {@link #TYPE_GLINT} and does nothing.
 */
public class GlintMobTearItem extends Item {

    static final CustomGlint.Data TYPE_GLINT = new CustomGlint.Data(new CustomGlint.Layer[]{
            new CustomGlint.Layer(CustomGlint.SOLID, new int[]{ 0xFF60FF20, 0xFFFF30E0 }, 1.0f, false, 1.0f, false) });

    public GlintMobTearItem(Properties properties) {
        super(properties);
    }

    // True once crafted with a glint: the tear carries one of its own in NBT (layers, glow or both), not just the
    // type-wide look. Unlike the older tears it needs no inventoryTick cleanup: no version ever wrote
    // TYPE_GLINT into a stack, and stripping a loaded glint that happened to match it would empty the
    // tear.
    public static boolean isLoaded(ItemStack stack) {
        return CustomGlint.has(stack);
    }

    // PASS on a blank tear, so it survives and other handlers still run.
    @Override
    public InteractionResult interactLivingEntity(ItemStack stack, Player player, LivingEntity entity, InteractionHand hand) {
        if (!isLoaded(stack)) return InteractionResult.PASS;
        if (player.level().isClientSide) return InteractionResult.SUCCESS;
        CustomGlint.writeEntityTag(entity, CustomGlint.itemGlintTag(stack));
        EntityGlintEvents.broadcast(entity);
        if (!player.getAbilities().instabuild) stack.shrink(1);
        return InteractionResult.CONSUME;
    }

    @Override
    public void appendHoverText(ItemStack stack, @Nullable Level level, List<Component> tooltip, TooltipFlag flag) {
        if (isLoaded(stack)) {
            tooltip.add(Component.translatable("item.customglint.glint_mob_tear.loaded").withStyle(ChatFormatting.GRAY));
        } else {
            tooltip.add(Component.translatable("item.customglint.glint_mob_tear.desc").withStyle(ChatFormatting.GRAY));
            tooltip.add(Component.translatable("item.customglint.glint_mob_tear.desc2").withStyle(ChatFormatting.GRAY));
        }
    }
}
