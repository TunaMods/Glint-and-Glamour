package net.caffeinemc.mods.sodium.api.vertex.buffer;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import org.lwjgl.system.MemoryStack;

/**
 * The signatures of Sodium's bulk writer interface that common/sodium/mixin compiles against, so the build needs no
 * Sodium jar. Compile only: this source set is in no jar, and the game resolves the name to Sodium's own class.
 * As of Sodium 0.9.4 for 26.3, which prefixed every member with {@code sodium$}.
 */
public interface VertexBufferWriter {
    static VertexBufferWriter sodium$of(VertexConsumer consumer) { throw new AssertionError(); }
    static VertexBufferWriter sodium$tryOf(VertexConsumer consumer) { throw new AssertionError(); }
    void sodium$push(MemoryStack stack, long ptr, int count, VertexFormat format);
    default boolean sodium$canUseIntrinsics() { return true; }
}
