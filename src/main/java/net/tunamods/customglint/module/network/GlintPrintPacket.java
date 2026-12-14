package net.tunamods.customglint.module.network;

import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.menu.GlintTableMenu;

import java.util.function.Supplier;

public class GlintPrintPacket {

    // Only bounds what decode allocates; print refuses more than MAX_LAYERS in total.
    private static final int MAX_EXTRA_LAYERS = 16;

    private static final int MAX_SHARDS = CustomGlint.MAX_COLORS_PER_LAYER;

    public final String design;
    public final float speed, scale, scrollOffset;
    public final int opacity, scrollDir, nameHex;
    public final boolean glow, glowAuto, named, simultaneous, interpolate;
    public final String name;
    public final int[][] shardDyes;
    // Empty when glow is off or auto. A Glow Trim print sends its colours in shardDyes instead.
    public final int[][] glowShardDyes;
    public final CustomGlint.Layer[] belowLayers, aboveLayers;
    // A Glow Trim print: the server ignores the glint-only fields and reads shardDyes as glow colours.
    public final boolean glowBase;

    public GlintPrintPacket(String design, float speed, float scale, int opacity,
                            boolean glow, boolean glowAuto, boolean named, String name,
                            boolean simultaneous, int scrollDir, float scrollOffset, boolean interpolate,
                            int nameHex, int[][] shardDyes, CustomGlint.Layer[] belowLayers, CustomGlint.Layer[] aboveLayers,
                            boolean glowBase, int[][] glowShardDyes) {
        this.design = design; this.speed = speed; this.scale = scale; this.opacity = opacity;
        this.glow = glow; this.glowAuto = glowAuto; this.named = named; this.name = name;
        this.simultaneous = simultaneous; this.scrollDir = scrollDir; this.scrollOffset = scrollOffset;
        this.interpolate = interpolate; this.nameHex = nameHex; this.shardDyes = shardDyes;
        this.belowLayers = belowLayers; this.aboveLayers = aboveLayers;
        this.glowBase = glowBase; this.glowShardDyes = glowShardDyes;
    }

    public static void encode(GlintPrintPacket pkt, FriendlyByteBuf buf) {
        buf.writeUtf(pkt.design);
        buf.writeFloat(pkt.speed);
        buf.writeFloat(pkt.scale);
        buf.writeVarInt(pkt.opacity);
        buf.writeBoolean(pkt.glow);
        buf.writeBoolean(pkt.glowAuto);
        buf.writeBoolean(pkt.named);
        buf.writeUtf(pkt.name);
        buf.writeBoolean(pkt.simultaneous);
        buf.writeVarInt(pkt.scrollDir);
        buf.writeFloat(pkt.scrollOffset);
        buf.writeBoolean(pkt.interpolate);
        buf.writeInt(pkt.nameHex);
        buf.writeVarInt(pkt.shardDyes.length);
        for (int[] shard : pkt.shardDyes) buf.writeVarIntArray(shard);
        GlintApplyPacket.writeLayers(buf, pkt.belowLayers);
        GlintApplyPacket.writeLayers(buf, pkt.aboveLayers);
        buf.writeBoolean(pkt.glowBase);
        buf.writeVarInt(pkt.glowShardDyes.length);
        for (int[] shard : pkt.glowShardDyes) buf.writeVarIntArray(shard);
    }

    public static GlintPrintPacket decode(FriendlyByteBuf buf) {
        return new GlintPrintPacket(buf.readUtf(), buf.readFloat(), buf.readFloat(), buf.readVarInt(),
                buf.readBoolean(), buf.readBoolean(), buf.readBoolean(), buf.readUtf(GlintApplyPacket.MAX_NAME_LENGTH), buf.readBoolean(),
                buf.readVarInt(), buf.readFloat(), buf.readBoolean(),
                buf.readInt(), readShardDyes(buf),
                GlintApplyPacket.readLayers(buf, MAX_EXTRA_LAYERS),
                GlintApplyPacket.readLayers(buf, MAX_EXTRA_LAYERS), buf.readBoolean(),
                readShardDyes(buf));
    }

    private static int[][] readShardDyes(FriendlyByteBuf buf) {
        int sent = buf.readVarInt();
        if (sent < 0 || sent > GlintApplyPacket.MAX_WIRE_COUNT) throw new DecoderException("Bad shard count: " + sent);
        int keep = Math.min(sent, MAX_SHARDS);
        int[][] shards = new int[keep][];
        for (int i = 0; i < sent; i++) {
            int[] shard = readCappedVarIntArray(buf, MAX_SHARDS);
            if (i < keep) shards[i] = shard;
        }
        return shards;
    }

    private static int[] readCappedVarIntArray(FriendlyByteBuf buf, int cap) {
        int size = buf.readVarInt();
        if (size < 0 || size > cap) throw new DecoderException("Bad array size: " + size);
        int[] out = new int[size];
        for (int i = 0; i < size; i++) out[i] = buf.readVarInt();
        return out;
    }

    public static void handle(GlintPrintPacket pkt, Supplier<NetworkEvent.Context> ctx) {
        NetHandlers.withTableMenu(ctx, (sp, m) -> {
            if (pkt.glowBase) {
                m.printGlow(pkt.shardDyes, pkt.speed, pkt.interpolate, pkt.named, pkt.name, pkt.nameHex);
            } else {
                m.print(pkt.design, pkt.speed, pkt.scale, pkt.opacity, pkt.glow, pkt.glowAuto, pkt.named, pkt.name,
                        pkt.simultaneous, pkt.scrollDir, pkt.scrollOffset, pkt.interpolate, pkt.nameHex,
                        pkt.shardDyes, pkt.belowLayers, pkt.aboveLayers, pkt.glowShardDyes);
            }
        });
    }
}
