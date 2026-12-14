package net.tunamods.customglint.module.guide;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintGuideItem;
import net.tunamods.customglint.module.item.ModItems;

/** Hands every player the Glint Guide the first time they join a world. Server-safe. */
public final class GlintGuide {
    private GlintGuide() {}

    private static final String GIVEN_KEY = "customglint_guide_given";

    public static void giveOnFirstJoin(ServerPlayer player) {
        // PERSISTED_NBT_TAG is the part of persistent data NeoForge carries over a death, the same place 1.20.1
        // keeps this flag.
        CompoundTag persisted = player.getPersistentData().getCompound(Player.PERSISTED_NBT_TAG);
        if (persisted.getBoolean(GIVEN_KEY)) return;
        persisted.putBoolean(GIVEN_KEY, true);
        player.getPersistentData().put(Player.PERSISTED_NBT_TAG, persisted);
        ItemStack book = create();
        if (!player.getInventory().add(book)) player.drop(book, false);
    }

    // The glint is the item's type-wide one, so a book from /give shows it too; the glow can only live on the stack.
    public static ItemStack create() {
        ItemStack book = new ItemStack(ModItems.GLINT_GUIDE.get());
        CustomGlint.setGlowColors(book, GlintGuideItem.GLOW_COLORS);
        CustomGlint.setGlowAnim(book, 1.0f, true);
        return book;
    }
}