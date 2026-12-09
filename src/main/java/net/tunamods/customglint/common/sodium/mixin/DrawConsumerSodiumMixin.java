package net.tunamods.customglint.common.sodium.mixin;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import net.caffeinemc.mods.sodium.api.vertex.buffer.VertexBufferWriter;
import org.lwjgl.system.MemoryStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * The batch's draw consumer as a Sodium bulk writer, see {@link MaskConsumerSodiumMixin}: a glint overlay's color
 * override wraps it. A consumer that writes its vertices directly takes the push itself; one on a builder hands
 * it to Sodium's writer for that builder. Applied only with Sodium installed (SodiumMixinPlugin).
 */
@Mixin(targets = "net.tunamods.customglint.common.client.GlintBatch$DrawConsumer", remap = false)
public abstract class DrawConsumerSodiumMixin implements VertexBufferWriter {

    @Shadow private BufferBuilder builder() { throw new AssertionError(); }
    @Shadow private boolean take(MemoryStack stack, long ptr, int count, VertexFormat source) { throw new AssertionError(); }

    @Override
    public void sodium$push(MemoryStack stack, long ptr, int count, VertexFormat format) {
        if (!take(stack, ptr, count, format)) VertexBufferWriter.sodium$of(builder()).sodium$push(stack, ptr, count, format);
    }
}
