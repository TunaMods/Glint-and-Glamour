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
        NetworkCodecs.writeLayers(buf, pkt.layers);
        buf.writeBoolean(pkt.glowing);
        NetworkCodecs.writeColors(buf, pkt.glowColors);
        buf.writeUtf(pkt.trimName);
        buf.writeInt(pkt.trimNameColor);
    }

    public static GiveGlintTrimPacket decode(FriendlyByteBuf buf) {
        CustomGlint.Layer[] layers = NetworkCodecs.readLayers(buf, NetworkCodecs.MAX_TRIM_LAYERS);
        boolean glowing = buf.readBoolean();
        int[] glowColors = NetworkCodecs.readCappedColors(buf);
        String trimName = buf.readUtf(32767);
        int trimNameColor = buf.readInt();
        return new GiveGlintTrimPacket(layers, glowing, glowColors, trimName, trimNameColor);
    }

    public static void handle(GiveGlintTrimPacket pkt, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer player)) return;
            // Server-authoritative gate. The give-trim button is reached only through the wand editor, and
            // the wand is creative/command-only (no recipe), so holding one is the authorization. The packet
            // is client-sent, so re-verify the player still holds the wand before minting a finished trim.
            // (Mirrors GlintApplyPacket's gate: hold-the-wand only, no game-mode check, so it works in
            // survival too.)
            boolean holdingWand = player.getMainHandItem().getItem() instanceof GlintWandItem
                    || player.getOffhandItem().getItem() instanceof GlintWandItem;
            if (!holdingWand) return;

            // trimNameColor is packed RGBA; drop the low alpha byte to the 0xRRGGBB TextColor expects.
            player.addItem(GlintTrimItem.finishedTrim(pkt.layers, pkt.glowing, pkt.glowColors, pkt.trimName,
                    (pkt.trimNameColor >>> 8) & 0xFFFFFF));
        });
    }
}
