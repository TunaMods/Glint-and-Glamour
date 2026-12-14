package net.tunamods.customglint.module.blueprint;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.network.PacketDistributor;
import net.tunamods.customglint.module.item.GlintBagItem;
import net.tunamods.customglint.module.network.GlintTreasuresSyncPacket;
import net.tunamods.customglint.module.network.ModNetworking;

import javax.annotation.Nullable;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Which treasure trims each player has found, for the guide's treasure log. A drop is marked with its name
 * (BuiltinTrims.rollTreasure) and counts as found once it is in the player's inventory, a carried Glint Bag or their
 * table library. Kept in the persistent data Forge carries over a death. Server-safe.
 */
public final class FoundTreasures {
    private FoundTreasures() {}

    private static final String MARK_TAG = "customglint_treasure";
    private static final String FOUND_KEY = "customglint_treasures_found";
    private static final int SCAN_TICKS = 20;

    // the local player's finds, as the server last sent them
    private static volatile Set<String> clientFound = Set.of();

    public static void mark(ItemStack stack, String name) {
        stack.getOrCreateTag().putString(MARK_TAG, name);
    }

    @Nullable
    public static String treasureOf(ItemStack stack) {
        CompoundTag tag = stack.getTag();
        return tag != null && tag.contains(MARK_TAG, Tag.TAG_STRING) ? tag.getString(MARK_TAG) : null;
    }

    // In the guide grid's order: T4 then T5, each by element.
    public static List<BuiltinTrims.Entry> treasures() {
        return BuiltinTrims.all().stream().filter(e -> e.tier() >= 4).toList();
    }

    public static Set<String> found(Player player) {
        ListTag list = persisted(player).getList(FOUND_KEY, Tag.TAG_STRING);
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; i < list.size(); i++) out.add(list.getString(i));
        return out;
    }

    public static void note(ServerPlayer player, ItemStack stack) {
        String name = treasureOf(stack);
        if (name == null) return;
        // The scan runs this for every stack each second, so the common "already logged" case must not copy.
        ListTag logged = persisted(player).getList(FOUND_KEY, Tag.TAG_STRING);
        for (int i = 0; i < logged.size(); i++) if (logged.getString(i).equals(name)) return;
        if (BuiltinTrims.get(name) == null) return;
        Set<String> found = found(player);
        found.add(name);
        ListTag list = new ListTag();
        for (String n : found) list.add(StringTag.valueOf(n));
        CompoundTag persisted = persisted(player);
        persisted.put(FOUND_KEY, list);
        player.getPersistentData().put(Player.PERSISTED_NBT_TAG, persisted);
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
                IItemHandler bag = stack.getCapability(ForgeCapabilities.ITEM_HANDLER).orElse(null);
                if (bag != null) for (int s = 0; s < bag.getSlots(); s++) note(player, bag.getStackInSlot(s));
            }
        }
    }

    public static void syncTo(ServerPlayer player) {
        ModNetworking.CHANNEL.send(PacketDistributor.PLAYER.with(() -> player),
                new GlintTreasuresSyncPacket(List.copyOf(found(player))));
    }

    public static Set<String> clientFound() {
        return clientFound;
    }

    public static void setClientFound(Set<String> found) {
        clientFound = Set.copyOf(found);
    }

    private static CompoundTag persisted(Player player) {
        return player.getPersistentData().getCompound(Player.PERSISTED_NBT_TAG);
    }
}
