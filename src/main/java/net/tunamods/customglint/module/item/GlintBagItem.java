package net.tunamods.customglint.module.item;

import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.DyeItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.TooltipDisplay;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.items.ComponentItemHandler;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.block.ModBlocks;
import net.tunamods.customglint.module.menu.GlintBagMenu;
import net.tunamods.customglint.module.menu.GlintTableMenu;

import org.jetbrains.annotations.NotNull;

import java.util.function.Consumer;

/** Contents live in the stack's {@code minecraft:container} component, so they travel with the bag. */
public class GlintBagItem extends Item {
    public static final int ROWS = 6;
    public static final int COLS = 9;
    public static final int SIZE = ROWS * COLS;

    private static final int SCAN_INTERVAL_TICKS = 10;

    public GlintBagItem(Properties properties) {
        super(properties);
    }

    public static IItemHandler createHandler(ItemStack stack) {
        return new BagItemHandler(stack);
    }

    public static boolean isAutoCollect(ItemStack stack) {
        return stack.getOrDefault(ModComponents.BAG_AUTO_COLLECT.get(), Boolean.TRUE);
    }

    // The golden glint and glow are the on/off indicator.
    public static void setAutoCollect(ItemStack stack, boolean on) {
        stack.set(ModComponents.BAG_AUTO_COLLECT.get(), on);
        if (on) {
            applyGoldenGlint(stack);
        } else {
            CustomGlint.remove(stack); // the glow goes with it
        }
    }

    public static void applyGoldenGlint(ItemStack stack) {
        CustomGlint.write(stack, new CustomGlint.Layer[]{
                new CustomGlint.Layer(CustomGlint.SOLID, new int[]{0xFFFFD940}, 0.25f, true, 1.0f, false, CustomGlint.SCROLL_E, 0.0f),
                new CustomGlint.Layer(CustomGlint.SHIMMER, new int[]{0xFFFFE890}, 1.0f, false, 0.5f, false, CustomGlint.SCROLL_E, 0.0f)
        });
        CustomGlint.setGlowing(stack, true);
    }

    @Override
    public ItemStack getDefaultInstance() {
        ItemStack stack = new ItemStack(this);
        applyGoldenGlint(stack);
        return stack;
    }

    // The mod's own loot only. Table materials can be stored, but are never pulled in.
    public static boolean isAutoCollectable(ItemStack stack) {
        Item item = stack.getItem();
        return item instanceof GlintTrimItem
                || item instanceof GlowTrimItem
                || item instanceof GlintTearItem
                || item instanceof GlintLayerTearItem
                || item instanceof GlintBlackTearItem
                || item instanceof GlintMobTearItem
                || item instanceof RainbowDyeItem;
    }

    public static boolean canStore(ItemStack stack) {
        if (isAutoCollectable(stack)) return true;
        if (stack.getItem() instanceof DyeItem) return true;
        return stack.is(Items.REDSTONE) || stack.is(Items.SLIME_BALL) || stack.is(Items.GLASS)
                || stack.is(Items.GLOWSTONE_DUST) || stack.is(Items.NAME_TAG);
    }

    @Override
    public InteractionResult useOn(UseOnContext context) {
        Level level = context.getLevel();
        BlockState state = level.getBlockState(context.getClickedPos());
        if (!state.is(ModBlocks.GLINT_TABLE_BLOCK.get())) return InteractionResult.PASS;
        Player player = context.getPlayer();
        if (player == null || !player.isShiftKeyDown()) return InteractionResult.PASS; // let the block open the table
        if (!level.isClientSide() && player instanceof ServerPlayer sp) {
            GlintTableMenu.depositBagContents(sp, context.getItemInHand());
            level.playSound(null, context.getClickedPos(), SoundEvents.BUNDLE_INSERT, SoundSource.PLAYERS, 0.8f, 1.0f);
        }
        return level.isClientSide() ? InteractionResult.SUCCESS : InteractionResult.SUCCESS_SERVER;
    }

    @Override
    public InteractionResult use(Level level, Player player, InteractionHand hand) {
        ItemStack stack = player.getItemInHand(hand);
        if (player.isShiftKeyDown()) {
            if (!level.isClientSide() && player instanceof ServerPlayer sp) {
                boolean on = !isAutoCollect(stack);
                setAutoCollect(stack, on);
                sp.sendSystemMessage(autoCollectLine(on, ChatFormatting.GRAY), true);
            }
            return level.isClientSide() ? InteractionResult.SUCCESS : InteractionResult.SUCCESS_SERVER;
        }
        if (!level.isClientSide() && player instanceof ServerPlayer sp) {
            boolean mainHand = hand == InteractionHand.MAIN_HAND;
            MenuProvider provider = new SimpleMenuProvider(
                    (id, inv, p) -> new GlintBagMenu(id, inv, hand), stack.getHoverName());
            sp.openMenu(provider, buf -> buf.writeBoolean(mainHand));
        }
        return level.isClientSide() ? InteractionResult.SUCCESS : InteractionResult.SUCCESS_SERVER;
    }

    // The pickup hook catches items before they land. This sweep catches the rest: dragged out of a loot chest,
    // shift-clicked in, given.
    @Override
    public void inventoryTick(ItemStack stack, ServerLevel level, Entity entity, EquipmentSlot slot) {
        if (!(entity instanceof Player player)) return;
        if (!isAutoCollect(stack)) return;
        if (level.getGameTime() % SCAN_INTERVAL_TICKS != 0) return;

        IItemHandler handler = createHandler(stack);
        Inventory inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (s.isEmpty() || !isAutoCollectable(s)) continue;
            inv.setItem(i, ItemHandlerHelper.insertItemStacked(handler, s, false));
        }
    }

    @Override
    public void appendHoverText(ItemStack stack, Item.TooltipContext context, TooltipDisplay display,
                                Consumer<Component> tooltip, TooltipFlag flag) {
        tooltip.accept(Component.translatable("item.customglint.glint_bag.desc").withStyle(ChatFormatting.GRAY));
        tooltip.accept(autoCollectLine(isAutoCollect(stack), ChatFormatting.DARK_GRAY));
        tooltip.accept(Component.translatable("item.customglint.glint_bag.toggle_hint").withStyle(ChatFormatting.DARK_GRAY));
        tooltip.accept(Component.translatable("item.customglint.glint_bag.unload_hint").withStyle(ChatFormatting.DARK_GRAY));
    }

    private static Component autoCollectLine(boolean on, ChatFormatting style) {
        return Component.translatable("item.customglint.glint_bag.auto_collect",
                Component.translatable(on ? "item.customglint.glint_bag.on" : "item.customglint.glint_bag.off")
                        .withStyle(on ? ChatFormatting.GREEN : ChatFormatting.RED)).withStyle(style);
    }

    private static final class BagItemHandler extends ComponentItemHandler {
        BagItemHandler(ItemStack bag) {
            super(bag, DataComponents.CONTAINER, SIZE);
        }

        @Override
        public boolean isItemValid(int slot, @NotNull ItemStack stack) {
            // Must accept the empty stack: ComponentItemHandler.setStackInSlot throws on an invalid stack, and
            // the menu clears slots by setting them empty (AbstractContainerMenu.initializeContents). Only
            // reject real, non-storable items.
            return stack.isEmpty() || canStore(stack);
        }
    }
}
