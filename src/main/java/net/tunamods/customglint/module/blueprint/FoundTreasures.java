package net.tunamods.customglint.module.blueprint;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.network.PacketDistributor;
import net.tunamods.customglint.module.item.GlintBagItem;
import net.tunamods.customglint.module.item.ModComponents;
import net.tunamods.customglint.module.menu.ModAttachments;
import net.tunamods.customglint.module.network.GlintTreasuresSyncPacket;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Which treasure trims each player has found, for the guide's treasure log. A drop is marked with its name
 * (BuiltinTrims.rollTreasure) and counts as found once it is in the player's inventory, a carried Glint Bag or their
 * table library. Kept in an attachment that is copied over a death. Server-safe.
 */
public final class FoundTreasures {
    private FoundTreasures() {}

    private static final int SCAN_TICKS = 20;

    // the local player's finds, as the server last sent them
    private static volatile Set<String> clientFound = Set.of();

    public static void mark(ItemStack stack, String name) {
        stack.set(ModComponents.TREASURE.get(), name);
    }

    @Nullable
    public static String treasureOf(ItemStack stack) {
        return stack.get(ModComponents.TREASURE.get());
    }

    // In the guide grid's order: T4 then T5, each by element.
    public static List<BuiltinTrims.Entry> treasures() {
        return BuiltinTrims.all().stream().filter(e -> e.tier() >= 4).toList();
    }

    public static Set<String> found(Player player) {
        return new LinkedHashSet<>(player.getData(ModAttachments.FOUND_TREASURES.get()));
    }

    public static void note(ServerPlayer player, ItemStack stack) {
        String name = treasureOf(stack);
        if (name == null) return;
        // The scan runs this for every stack each second, so the common "already logged" case must not copy.
        if (player.getData(ModAttachments.FOUND_TREASURES.get()).contains(name) || BuiltinTrims.get(name) == null) return;
        Set<String> found = found(player);
        found.add(name);
        player.setData(ModAttachments.FOUND_TREASURES.get(), new ArrayList<>(found));
        syncTo(player);
    }

    // Called every player tick, runs once a second: the inventory (armor and offhand too) and every Glint Bag in it.
    public static void scan(ServerPlayer player) {
        if (player.tickCount % SCAN_TICKS != 0) return;
        Inventory inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (stack.isEmpty()) continue;
            note(player, stack);
            if (stack.getItem() instanceof GlintBagItem) {
                IItemHandler bag = stack.getCapability(Capabilities.ItemHandler.ITEM);
                if (bag != null) for (int s = 0; s < bag.getSlots(); s++) note(player, bag.getStackInSlot(s));
            }
        }
    }

    public static void syncTo(ServerPlayer player) {
        PacketDistributor.sendToPlayer(player, new GlintTreasuresSyncPacket(List.copyOf(found(player))));
    }

    public static Set<String> clientFound() {
        return clientFound;
    }

    public static void setClientFound(Set<String> found) {
        clientFound = Set.copyOf(found);
    }
}
