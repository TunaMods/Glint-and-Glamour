package net.tunamods.customglint.module.menu;

import net.minecraft.core.NonNullList;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;

import java.util.ArrayList;
import java.util.List;

/**
 * The player's Glint Table data, kept in the ModAttachments attachments, which copy over on death. The lists handed
 * out are copies: a decoded attachment list is immutable, so change a copy and set it back.
 */
public final class GlintTablePlayerData {
    private GlintTablePlayerData() {}

    public static List<String> storedDesigns(Player player) {
        return new ArrayList<>(player.getData(ModAttachments.STORED_DESIGNS.get()));
    }

    public static void setStoredDesigns(Player player, List<String> designs) {
        player.setData(ModAttachments.STORED_DESIGNS.get(), new ArrayList<>(designs));
    }

    public static List<ItemStack> printedTrims(Player player) {
        List<ItemStack> out = new ArrayList<>();
        for (ItemStack s : player.getData(ModAttachments.PRINTED_TRIMS.get())) if (!s.isEmpty()) out.add(s);
        return out;
    }

    public static void setPrintedTrims(Player player, List<ItemStack> trims) {
        List<ItemStack> list = new ArrayList<>();
        for (ItemStack s : trims) if (!s.isEmpty()) list.add(s);
        player.setData(ModAttachments.PRINTED_TRIMS.get(), list);
    }

    public static void loadContents(Player player, SimpleContainer container) {
        NonNullList<ItemStack> items = NonNullList.withSize(container.getContainerSize(), ItemStack.EMPTY);
        player.getData(ModAttachments.GLINT_TABLE_CONTENTS.get()).copyInto(items);
        for (int i = 0; i < items.size(); i++) container.setItem(i, items.get(i));
    }

    public static void saveContents(Player player, Container container) {
        List<ItemStack> items = new ArrayList<>(container.getContainerSize());
        for (int i = 0; i < container.getContainerSize(); i++) items.add(container.getItem(i));
        player.setData(ModAttachments.GLINT_TABLE_CONTENTS.get(), ItemContainerContents.fromItems(items));
    }
}
