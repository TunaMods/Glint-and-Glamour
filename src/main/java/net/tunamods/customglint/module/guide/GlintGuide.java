package net.tunamods.customglint.module.guide;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.module.item.ModItems;
import net.tunamods.customglint.module.menu.ModAttachments;

/** Hands every player the Glint Guide the first time they join a world. Server-safe. */
public final class GlintGuide {
    private GlintGuide() {}

    public static void giveOnFirstJoin(ServerPlayer player) {
        // A saved player attachment, carried over a death, so the book comes once per player per world.
        if (player.getData(ModAttachments.GUIDE_GIVEN)) return;
        player.setData(ModAttachments.GUIDE_GIVEN, true);
        ItemStack book = create();
        if (!player.getInventory().add(book)) player.drop(book, false);
    }

    public static ItemStack create() {
        return new ItemStack(ModItems.GLINT_GUIDE.get());
    }
}
