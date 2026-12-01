package net.tunamods.customglint.module.guide;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Prediction;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.module.item.ModItems;
import net.tunamods.customglint.module.menu.ModAttachments;

/** Hands every player the Glint Guide the first time they join a world. Server-safe. */
public final class GlintGuide {
    private GlintGuide() {}

    public static void giveOnFirstJoin(ServerPlayer player) {
        // An attachment copied over death, so a player gets the book once.
        if (player.getData(ModAttachments.GUIDE_GIVEN.get())) return;
        player.setData(ModAttachments.GUIDE_GIVEN.get(), Boolean.TRUE);
        ItemStack book = create();
        if (!player.getInventory().add(book)) player.drop(book, false, Prediction.SERVER_ONLY);
    }

    public static ItemStack create() {
        return new ItemStack(ModItems.GLINT_GUIDE.get());
    }
}
