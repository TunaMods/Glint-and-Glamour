package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.logging.LogUtils;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import org.slf4j.Logger;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.SequencedMap;

/**
 * Hands out glint-layer buffers that can't be closed under the item that is still writing to them.
 *
 * A glint layer is drawn next to the item's base RenderType through one VertexMultiConsumer, so every glint
 * RenderType needs its own fixed buffer in the BufferSource being drawn into. A non-fixed RenderType goes on the
 * shared buffer, and vanilla's getBuffer() ends the previous shared type on the next request (the next layer, or
 * the base item), so the multi-consumer then writes into an ended BufferBuilder and the game crashes with
 * "IllegalStateException: Not building!".
 *
 * {@link CustomGlintRenderer} registers glint RenderTypes in the main BufferSource's map, but that silently does
 * nothing when the map can't take them, and the item may be drawn into a different source. This makes sure the
 * RenderType is fixed in the source actually being used, and if that's impossible the glint for that draw is
 * skipped (logged once) instead of crashing.
 */
public final class GlintBufferGuard {
    private static final Logger LOGGER = LogUtils.getLogger();
    /** Per BufferSource class: does it use vanilla's getBuffer() (and so vanilla's shared-buffer hand-off)? */
    private static final Map<Class<?>, Boolean> VANILLA_GET_BUFFER = new IdentityHashMap<>();
    private static boolean loggedRegister;
    private static boolean loggedSkip;

    private GlintBufferGuard() {}

    public static VertexConsumer glintBuffer(MultiBufferSource source, RenderType rt) {
        if (source instanceof MultiBufferSource.BufferSource bs && usesVanillaGetBuffer(bs)) {
            SequencedMap<RenderType, ByteBufferBuilder> fixed = bs.fixedBuffers;
            if (fixed == null) return skip(bs, null);
            if (!fixed.containsKey(rt)) {
                try {
                    fixed.put(rt, new ByteBufferBuilder(rt.bufferSize()));
                    if (!loggedRegister) {
                        loggedRegister = true;
                        LOGGER.warn("Glint RenderType was missing from {}'s fixed buffers; registered it there",
                                bs.getClass().getName());
                    }
                } catch (Throwable t) {
                    return skip(bs, t);
                }
            }
        }
        return source.getBuffer(rt);
    }

    private static VertexConsumer skip(Object bs, Throwable t) {
        if (!loggedSkip) {
            loggedSkip = true;
            LOGGER.warn("Can't give glint RenderTypes a fixed buffer in {}; skipping those glints instead of crashing: {}",
                    bs.getClass().getName(), String.valueOf(t));
        }
        return NoopVertexConsumer.INSTANCE;
    }

    /** Only vanilla's getBuffer() ends the previous shared-buffer type. Sources that override it (ImmediatelyFast's
     *  batching sources, for example) keep a builder per RenderType, so they are left alone. */
    private static boolean usesVanillaGetBuffer(MultiBufferSource.BufferSource bs) {
        return VANILLA_GET_BUFFER.computeIfAbsent(bs.getClass(), c -> {
            try {
                return c.getMethod("getBuffer", RenderType.class).getDeclaringClass() == MultiBufferSource.BufferSource.class;
            } catch (Throwable t) {
                return false;
            }
        });
    }

    /** Swallows vertices: the glint for that one draw just isn't shown. */
    private static final class NoopVertexConsumer implements VertexConsumer {
        static final NoopVertexConsumer INSTANCE = new NoopVertexConsumer();
        @Override public VertexConsumer addVertex(float x, float y, float z) { return this; }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { return this; }
        @Override public VertexConsumer setUv(float u, float v) { return this; }
        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
    }
}
