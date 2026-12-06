package net.caffeinemc.mods.sodium.api.vertex.buffer;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import org.lwjgl.system.MemoryStack;

/**
 * The signatures of Sodium's bulk writer interface that common/sodium/mixin compiles against, so the build needs no
 * Sodium jar. Compile only: this source set is in no jar, and the game resolves the name to Sodium's own class.
 */
public interface VertexBufferWriter {
    static VertexBufferWriter of(VertexConsumer consumer) { throw new AssertionError(); }

    static VertexBufferWriter tryOf(VertexConsumer consumer) { throw new AssertionError(); }

    static VertexBufferWriter tryOf(VertexConsumer consumer, VertexFormat format) { throw new AssertionError(); }

    void sodium$push(MemoryStack stack, long ptr, int count, VertexFormat format);

    default boolean sodium$canUseIntrinsics() { return false; }

    default boolean sodium$canUseIntrinsics(VertexFormat format) { return false; }

    static void copyInto(VertexBufferWriter writer, MemoryStack stack, long ptr, int count, VertexFormat format) {
        throw new AssertionError();
    }
}
