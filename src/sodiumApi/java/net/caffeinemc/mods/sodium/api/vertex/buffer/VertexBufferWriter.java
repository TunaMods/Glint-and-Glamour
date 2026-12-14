package net.caffeinemc.mods.sodium.api.vertex.buffer;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import org.lwjgl.system.MemoryStack;

/**
 * The signatures of Sodium's bulk writer interface that common/sodium/mixin compiles against, so the build needs no
 * Sodium jar. Compile only: this source set is in no jar, and the game resolves the name to Sodium's own class.
 * As of Sodium 0.8.12 for 26.1.2.
 */
public interface VertexBufferWriter {
    static VertexBufferWriter of(VertexConsumer consumer) { throw new AssertionError(); }

    static VertexBufferWriter tryOf(VertexConsumer consumer) { throw new AssertionError(); }

    void push(MemoryStack stack, long ptr, int count, VertexFormat format);

    default boolean canUseIntrinsics() { return true; }
}
