package net.tunamods.customglint.module.guide;

import net.minecraft.util.Prediction;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintGuideItem;
import net.tunamods.customglint.module.item.ModItems;
import net.tunamods.customglint.module.menu.ModAttachments;

/** Hands every player the Glint Guide the first time they join a world. Server-safe. */
public final class GlintGuide {
    private GlintGuide() {}

    public static void giveOnFirstJoin(ServerPlayer player) {
        // An attachment copied over a death, so a player gets the book once per world.
        if (player.getData(ModAttachments.GUIDE_GIVEN)) return;
        player.setData(ModAttachments.GUIDE_GIVEN, true);
        ItemStack book = create();
        if (!player.getInventory().add(book)) player.drop(book, false, Prediction.SERVER_ONLY);
    }

    // The glint is the item's type-wide one, so a book from /give shows it too; the glow can only live on the stack.
    public static ItemStack create() {
        ItemStack book = new ItemStack(ModItems.GLINT_GUIDE.get());
        CustomGlint.setGlowColors(book, GlintGuideItem.GLOW_COLORS);
        CustomGlint.setGlowAnim(book, 1.0f, true);
        return book;
    }
}