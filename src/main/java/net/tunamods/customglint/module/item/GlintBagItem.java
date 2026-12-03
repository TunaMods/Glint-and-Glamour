package net.tunamods.customglint.module.item;

import net.minecraft.ChatFormatting;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.DyeItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.tunamods.customglint.CustomGlintMod;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.block.ModBlocks;
import net.tunamods.customglint.module.menu.GlintTableMenu;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.common.capabilities.ICapabilityProvider;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemHandlerHelper;
import net.minecraftforge.items.ItemStackHandler;
import net.minecraftforge.network.NetworkHooks;
import net.tunamods.customglint.module.menu.GlintBagMenu;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/** Contents live in the stack's own Inventory NBT through an item-handler capability, so they travel with the bag. */
public class GlintBagItem extends Item {
    public static final int ROWS = 6;
    public static final int COLS = 9;
    public static final int SIZE = ROWS * COLS;

    private static final String INVENTORY_TAG = "Inventory";
    // Absent means on.
    private static final String AUTO_COLLECT_TAG = "AutoCollect";
    // Ticks between inventory scans. Ground pickups go in at once through the pickup hook.
    private static final int SCAN_INTERVAL = 10;

    public GlintBagItem(Properties properties) {
        super(properties);
    }

    public static boolean isAutoCollect(ItemStack stack) {
        CompoundTag tag = stack.getTag();
        return tag == null || !tag.contains(AUTO_COLLECT_TAG) || tag.getBoolean(AUTO_COLLECT_TAG);
    }

    // The golden glint and glow show the on state, so they come off with it.
    public static void setAutoCollect(ItemStack stack, boolean on) {
        stack.getOrCreateTag().putBoolean(AUTO_COLLECT_TAG, on);
        if (on) {
            applyGoldenGlint(stack);
        } else {
            CustomGlint.remove(stack);
            CustomGlint.setGlowing(stack, false);
            CustomGlint.clearGlowColors(stack);
        }
    }

    // The Golden glow trim's look (config/glint-and-glamour/trims/Golden.json).
    public static void applyGoldenGlint(ItemStack stack) {
        CustomGlint.write(stack, new CustomGlint.Layer[]{
                new CustomGlint.Layer(CustomGlint.SOLID, new int[]{0xFFFFD940}, 0.25f, true, 1.0f, false),
                new CustomGlint.Layer(CustomGlint.SHIMMER, new int[]{0xFFFFE890}, 1.0f, false, 0.5f, false)
        });
        CustomGlint.setGlowing(stack, true);
    }

    @Override
    public ItemStack getDefaultInstance() {
        ItemStack stack = new ItemStack(this);
        applyGoldenGlint(stack);
        return stack;
    }

    // The only items auto-collect moves.
    public static boolean isGlintLoot(ItemStack stack) {
        Item item = stack.getItem();
        return item instanceof GlintTrimItem
                || item instanceof GlowTrimItem
                || item instanceof GlintTearItem
                || item instanceof GlintLayerTearItem
                || item instanceof GlintBlackTearItem
                || item instanceof GlintMobTearItem
                || item instanceof RainbowDyeItem;
    }

    // The table materials are here so shift-right-clicking a Glint Table can stock it from the bag.
    public static boolean canStore(ItemStack stack) {
        if (isGlintLoot(stack)) return true;
        if (stack.getItem() instanceof DyeItem) return true;
        return stack.is(Items.REDSTONE) || stack.is(Items.SLIME_BALL) || stack.is(Items.GLASS)
                || stack.is(Items.GLOWSTONE_DUST) || stack.is(Items.NAME_TAG);
    }

    // Only reached while sneaking: a plain click on the table is taken by the block, which opens it.
    @Override
    public InteractionResult useOn(UseOnContext context) {
        Level level = context.getLevel();
        BlockState state = level.getBlockState(context.getClickedPos());
        if (!state.is(ModBlocks.GLINT_TABLE_BLOCK.get())) return InteractionResult.PASS;
        if (!level.isClientSide && context.getPlayer() instanceof ServerPlayer sp) {
            GlintTableMenu.depositBagContents(sp, context.getItemInHand());
            level.playSound(null, context.getClickedPos(), SoundEvents.BUNDLE_INSERT, SoundSource.PLAYERS, 0.8f, 1.0f);
        }
        return InteractionResult.sidedSuccess(level.isClientSide);
    }

    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        ItemStack stack = player.getItemInHand(hand);
        if (player.isShiftKeyDown()) {
            if (!level.isClientSide) {
                boolean on = !isAutoCollect(stack);
                setAutoCollect(stack, on);
                player.displayClientMessage(autoCollectLine(on, ChatFormatting.GRAY), true);
            }
            return InteractionResultHolder.sidedSuccess(stack, level.isClientSide);
        }
        if (!level.isClientSide && player instanceof ServerPlayer sp) {
            boolean mainHand = hand == InteractionHand.MAIN_HAND;
            MenuProvider provider = new SimpleMenuProvider(
                    (id, inv, p) -> new GlintBagMenu(id, inv, hand), stack.getHoverName());
            NetworkHooks.openScreen(sp, provider, buf -> buf.writeBoolean(mainHand));
        }
        return InteractionResultHolder.sidedSuccess(stack, level.isClientSide);
    }

    // While carried with auto-collect on, sweep the player inventory and pull loose Glint loot (trims, tears,
    // rainbow dye) into the bag. Not the table materials the bag can also hold: a sweep that took redstone,
    // glass, slime, glowstone and dyes out of the hotbar every half second made those impossible to hold or
    // build with while carrying a bag. The pickup hook catches items before they land; this catches the rest
    // (taken from a chest, shift-clicked in, given).
    @Override
    public void inventoryTick(ItemStack stack, Level level, Entity entity, int slotId, boolean isSelected) {
        if (level.isClientSide || !(entity instanceof Player player)) return;
        if (!isAutoCollect(stack)) return;
        if (level.getGameTime() % SCAN_INTERVAL != 0) return;

        IItemHandler handler = stack.getCapability(ForgeCapabilities.ITEM_HANDLER).orElse(null);
        if (handler == null) return;
        Inventory inv = player.getInventory();
        for (int i = 0; i < inv.items.size(); i++) {
            ItemStack s = inv.items.get(i);
            if (s.isEmpty() || !isGlintLoot(s)) continue;
            inv.items.set(i, ItemHandlerHelper.insertItemStacked(handler, s, false));
        }
    }

    @Override
    public void appendHoverText(ItemStack stack, @Nullable Level level, List<Component> tooltip, TooltipFlag flag) {
        tooltip.add(Component.translatable("item.customglint.glint_bag.desc").withStyle(ChatFormatting.GRAY));
        tooltip.add(autoCollectLine(isAutoCollect(stack), ChatFormatting.DARK_GRAY));
        tooltip.add(Component.translatable("item.customglint.glint_bag.toggle_hint").withStyle(ChatFormatting.DARK_GRAY));
        tooltip.add(Component.translatable("item.customglint.glint_bag.unload_hint").withStyle(ChatFormatting.DARK_GRAY));
    }

    // "Auto-collect: ON" with the state green or red.
    private static Component autoCollectLine(boolean on, ChatFormatting style) {
        return Component.translatable("item.customglint.glint_bag.auto_collect",
                Component.translatable(on ? "item.customglint.glint_bag.on" : "item.customglint.glint_bag.off")
                        .withStyle(on ? ChatFormatting.GREEN : ChatFormatting.RED)).withStyle(style);
    }

    @Nullable
    @Override
    public ICapabilityProvider initCapabilities(ItemStack stack, @Nullable CompoundTag nbt) {
        return new BagInventoryProvider(stack);
    }

    private static final class BagInventoryProvider implements ICapabilityProvider {
        private final LazyOptional<IItemHandler> optional;

        BagInventoryProvider(ItemStack stack) {
            this.optional = LazyOptional.of(() -> new BagItemHandler(stack));
        }

        @NotNull
        @Override
        public <T> LazyOptional<T> getCapability(@NotNull Capability<T> cap, @Nullable Direction side) {
            return ForgeCapabilities.ITEM_HANDLER.orEmpty(cap, optional);
        }
    }

    private static final class BagItemHandler extends ItemStackHandler {
        private final ItemStack bag;

        BagItemHandler(ItemStack bag) {
            super(SIZE);
            this.bag = bag;
            CompoundTag tag = bag.getTagElement(INVENTORY_TAG);
            if (tag != null) deserializeNBT(tag);
        }

        @Override
        public boolean isItemValid(int slot, @NotNull ItemStack stack) {
            return canStore(stack);
        }

        @Override
        protected void onContentsChanged(int slot) {
            bag.getOrCreateTag().put(INVENTORY_TAG, serializeNBT());
        }
    }
}
