package net.tunamods.customglint.common.sodium.mixin;

import com.mojang.renderpearl.api.vertex.VertexFormat;
import net.caffeinemc.mods.sodium.api.vertex.buffer.VertexBufferWriter;
import org.lwjgl.system.MemoryStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * The glow mask's consumer as a Sodium bulk writer: why it has to be one is on the class itself. Applied only with
 * Sodium installed (SodiumMixinPlugin).
 */
@Mixin(targets = "net.tunamods.customglint.common.client.GlintBatch$MaskConsumer", remap = false)
public abstract class MaskConsumerSodiumMixin implements VertexBufferWriter {

    @Shadow private void take(MemoryStack stack, long ptr, int count, VertexFormat source) { throw new AssertionError(); }

    @Override
    public void sodium$push(MemoryStack stack, long ptr, int count, VertexFormat format) {
        take(stack, ptr, count, format);
    }
}
