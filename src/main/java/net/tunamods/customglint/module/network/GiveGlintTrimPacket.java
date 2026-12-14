package net.tunamods.customglint.module.network;

import net.tunamods.customglint.module.item.ModItems;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.GlintWandItem;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.handling.IPayloadContext;

/**
 * C→S: the wand editor's "give trim" button mints a finished {@link GlintTrimItem} carrying the current build.
 * Shares {@link GlintApplyPacket}'s layer + glow-and-name wire format.
 */
public class GiveGlintTrimPacket implements CustomPacketPayload {

    public static final Type<GiveGlintTrimPacket> TYPE =
            new Type<>(CustomGlint.res("give_glint_trim"));

    public static final StreamCodec<FriendlyByteBuf, GiveGlintTrimPacket> STREAM_CODEC =
            StreamCodec.of(GiveGlintTrimPacket::encode, GiveGlintTrimPacket::decode);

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

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void encode(FriendlyByteBuf buf, GiveGlintTrimPacket pkt) {
        GlintApplyPacket.writeLayers(buf, pkt.layers);
        GlintApplyPacket.writeGlowAndName(buf, pkt.glowing, pkt.glowColors, pkt.trimName, pkt.trimNameColor);
    }

    public static GiveGlintTrimPacket decode(FriendlyByteBuf buf) {
        CustomGlint.Layer[] layers = GlintApplyPacket.readLayers(buf, GlintApplyPacket.MAX_LAYERS);
        GlintApplyPacket.GlowName gn = GlintApplyPacket.readGlowAndName(buf);
        return new GiveGlintTrimPacket(layers, gn.glowing(), gn.glowColors(), gn.name(), gn.nameColor());
    }

    public static void handle(GiveGlintTrimPacket pkt, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer player)) return;
            // Holding the wand is the gate (see ModNetworking.holdsWand); without it a modified client could
            // send this with no wand and get free painted trims.
            if (!ModNetworking.holdsWand(player)) return;

            // trimNameColor is packed RGBA; drop the low alpha byte to the 0xRRGGBB TextColor expects.
            ItemStack trim = GlintTrimItem.finishedTrim(pkt.layers, pkt.glowing, pkt.glowColors, pkt.trimName,
                    GlintApplyPacket.nameRgb(pkt.trimNameColor));
            if (!player.addItem(trim)) player.drop(trim, false);
        });
    }
}
