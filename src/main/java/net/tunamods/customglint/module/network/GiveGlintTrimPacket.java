package net.tunamods.customglint.module.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.network.NetworkEvent;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.GlintWandItem;
import net.tunamods.customglint.module.item.ModItems;

import java.util.function.Supplier;

/**
 * C→S: the wand editor's "give a trim" button. Mints a Glint Trim carrying the editor's current build and
 * puts it in the sender's inventory. Holding a wand is the gate.
 */
public class GiveGlintTrimPacket {

    public final CustomGlint.Layer[] layers;
    public final boolean glowing;
    public final int[] glowColors;
    public final String trimName;
    public final int trimNameColor;

    public GiveGlintTrimPacket(CustomGlint.Layer[] layers, boolean glowing, int[] glowColors, String trimName, int trimNameColor) {
        this.layers = layers;
        this.glowing = glowing;
        this.glowColors = glowColors;
        this.trimName = trimName;
        this.trimNameColor = trimNameColor;
    }

    public static void encode(GiveGlintTrimPacket pkt, FriendlyByteBuf buf) {
        GlintApplyPacket.writeLayers(buf, pkt.layers);
        buf.writeBoolean(pkt.glowing);
        GlintApplyPacket.writeColors(buf, pkt.glowColors);
        buf.writeUtf(pkt.trimName);
        buf.writeInt(pkt.trimNameColor);
    }

    public static GiveGlintTrimPacket decode(FriendlyByteBuf buf) {
        CustomGlint.Layer[] layers = GlintApplyPacket.readLayers(buf, CustomGlint.MAX_LAYERS);
        boolean glowing = buf.readBoolean();
        int[] glowColors = GlintApplyPacket.readCappedColors(buf, CustomGlint.MAX_COLORS_PER_LAYER);
        String trimName = buf.readUtf(32767);
        int trimNameColor = buf.readInt();
        return new GiveGlintTrimPacket(layers, glowing, glowColors, trimName, trimNameColor);
    }

    public static void handle(GiveGlintTrimPacket pkt, Supplier<NetworkEvent.Context> ctx) {
        NetHandlers.withSender(ctx, player -> {
            // Require the sender to actually hold a wand.
            boolean holdsWand = player.getItemInHand(InteractionHand.MAIN_HAND).getItem() instanceof GlintWandItem
                    || player.getItemInHand(InteractionHand.OFF_HAND).getItem() instanceof GlintWandItem;
            if (!holdsWand) return;

            // The wire packs the name colour as (rgb << 8) | alpha.
            player.addItem(GlintTrimItem.finishedTrim(pkt.layers, pkt.glowing, pkt.glowColors, pkt.trimName,
                    (pkt.trimNameColor >>> 8) & 0xFFFFFF));
        });
    }
}
