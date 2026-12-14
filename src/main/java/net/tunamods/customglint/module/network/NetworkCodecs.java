package net.tunamods.customglint.module.network;

import io.netty.handler.codec.DecoderException;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.resources.Identifier;
import net.tunamods.customglint.common.CustomGlint;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.ToIntFunction;

/**
 * {@code write*} / {@code read*} are the raw buffer halves of one format and are always
 * symmetric; the {@code string} / {@code varInt} / {@code stringList} factories build a whole
 * {@link StreamCodec} out of such a pair.
 *
 * The array reads cap what they KEEP but still drain every element the sender wrote, so the buffer stays
 * aligned for the fields that follow. A count past {@link #MAX_WIRE_COUNT} is rejected outright instead,
 * since draining it is what a hostile sender wants.
 */
final class NetworkCodecs {
    private NetworkCodecs() {}

    // On any count drained in a read loop (colors, layers, shards). Real ones are 16 at most.
    static final int MAX_WIRE_COUNT = 256;

    static final int MAX_TRIM_LAYERS = CustomGlint.MAX_LAYERS;

    // An item id or a design.
    static final int MAX_ID_LENGTH = 256;

    static <T> StreamCodec<FriendlyByteBuf, T> string(Function<T, String> getter, Function<String, T> factory) {
        return StreamCodec.of(
                (buf, pkt) -> buf.writeUtf(getter.apply(pkt)),
                buf -> factory.apply(buf.readUtf()));
    }

    static <T> StreamCodec<FriendlyByteBuf, T> varInt(ToIntFunction<T> getter, IntFunction<T> factory) {
        return StreamCodec.of(
                (buf, pkt) -> buf.writeVarInt(getter.applyAsInt(pkt)),
                buf -> factory.apply(buf.readVarInt()));
    }

    // cap bounds only the list's first allocation, so a bogus count can't size a huge array. The loop still
    // drains the real count.
    static StreamCodec<FriendlyByteBuf, List<String>> stringList(int cap) {
        return StreamCodec.of(
                (buf, list) -> {
                    buf.writeVarInt(list.size());
                    for (String s : list) buf.writeUtf(s);
                },
                buf -> {
                    int count = buf.readVarInt();
                    List<String> list = new ArrayList<>(Math.max(0, Math.min(count, cap)));
                    for (int i = 0; i < count; i++) list.add(buf.readUtf());
                    return list;
                });
    }

    static void writeColors(FriendlyByteBuf buf, int[] colors) {
        buf.writeVarInt(colors.length);
        for (int c : colors) buf.writeInt(c);
    }

    static int[] readCappedColors(FriendlyByteBuf buf) {
        int sent = buf.readVarInt();
        if (sent < 0 || sent > MAX_WIRE_COUNT) throw new DecoderException("Bad color count: " + sent);
        int len = Math.min(sent, CustomGlint.MAX_COLORS_PER_LAYER);
        int[] colors = new int[len];
        for (int j = 0; j < sent; j++) {
            int c = buf.readInt();
            if (j < len) colors[j] = c;
        }
        return colors;
    }

    static void writeLayers(FriendlyByteBuf buf, CustomGlint.Layer[] layers) {
        buf.writeVarInt(layers.length);
        for (CustomGlint.Layer layer : layers) {
            buf.writeUtf(layer.design().toString());
            writeColors(buf, layer.colors());
            buf.writeFloat(layer.speed());
            buf.writeBoolean(layer.interpolate());
            buf.writeFloat(layer.patternScale());
            buf.writeBoolean(layer.simultaneous());
            buf.writeVarInt(layer.scrollDir());
            buf.writeFloat(layer.scrollOffset());
            buf.writeInt(layer.seed());
        }
    }

    // Keeps at most cap layers, each sanitized. A design that does not parse becomes the vanilla glint, so the
    // layers after it keep their index.
    static CustomGlint.Layer[] readLayers(FriendlyByteBuf buf, int cap) {
        int sent = buf.readVarInt();
        if (sent < 0 || sent > MAX_WIRE_COUNT) throw new DecoderException("Bad layer count: " + sent);
        int keep = Math.max(0, Math.min(sent, cap));
        CustomGlint.Layer[] layers = new CustomGlint.Layer[keep];
        for (int i = 0; i < sent; i++) {
            String design = buf.readUtf(MAX_ID_LENGTH);
            int[] colors = readCappedColors(buf);
            float speed = buf.readFloat();
            boolean interp = buf.readBoolean();
            float scale = buf.readFloat();
            boolean simultaneous = buf.readBoolean();
            int scrollDir = buf.readVarInt();
            float scrollOffset = buf.readFloat();
            int seed = buf.readInt();
            if (i >= keep) continue;
            Identifier designRl = Identifier.tryParse(design);
            if (designRl == null) designRl = CustomGlint.VANILLA;
            layers[i] = new CustomGlint.Layer(designRl, colors, speed, interp, scale, simultaneous, scrollDir,
                    scrollOffset, seed).sanitized();
        }
        return layers;
    }

    // Vanilla's readVarIntArray(int) checks only the upper bound, so a negative size throws
    // NegativeArraySizeException there.
    static int[] readCappedVarIntArray(FriendlyByteBuf buf, int cap) {
        int size = buf.readVarInt();
        if (size < 0 || size > cap) throw new DecoderException("Bad array size: " + size);
        int[] out = new int[size];
        for (int i = 0; i < size; i++) out[i] = buf.readVarInt();
        return out;
    }
}
