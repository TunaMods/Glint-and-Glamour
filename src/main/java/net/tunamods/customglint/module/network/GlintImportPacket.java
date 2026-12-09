package net.tunamods.customglint.module.network;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.menu.GlintTableMenu;

/**
 * The imported trim goes into the printed library locked (dimmed, not withdrawable) until the player prints a
 * matching one, so importing hands out a build target and no free finished trim.
 */
public record GlintImportPacket(CustomGlint.Layer[] layers, boolean glowing, int[] glowColors,
                                String name, int nameColor) implements CustomPacketPayload {

    public static final Type<GlintImportPacket> TYPE = new Type<>(CustomGlint.res("glint_import"));

    public static final StreamCodec<FriendlyByteBuf, GlintImportPacket> STREAM_CODEC =
            StreamCodec.of(GlintImportPacket::encode, GlintImportPacket::decode);

    private static void encode(FriendlyByteBuf buf, GlintImportPacket pkt) {
        NetworkCodecs.writeLayers(buf, pkt.layers);
        buf.writeBoolean(pkt.glowing);
        NetworkCodecs.writeColors(buf, pkt.glowColors);
        buf.writeUtf(pkt.name);
        buf.writeInt(pkt.nameColor);
    }

    private static GlintImportPacket decode(FriendlyByteBuf buf) {
        CustomGlint.Layer[] layers = NetworkCodecs.readLayers(buf, NetworkCodecs.MAX_TRIM_LAYERS);
        boolean glowing = buf.readBoolean();
        int[] glowColors = NetworkCodecs.readCappedColors(buf);
        String name = buf.readUtf(GlintApplyPacket.MAX_NAME_LENGTH);
        int nameColor = buf.readInt();
        return new GlintImportPacket(layers, glowing, glowColors, name, nameColor);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void handle(GlintImportPacket pkt, IPayloadContext ctx) {
        GlintTableMenu.withOpenMenu(ctx, (sp, m) ->
                m.importTrim(pkt.layers, pkt.glowing, pkt.glowColors, pkt.name, pkt.nameColor));
    }
}
