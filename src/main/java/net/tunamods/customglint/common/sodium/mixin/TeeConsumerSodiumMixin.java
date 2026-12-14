package net.tunamods.customglint.common.sodium.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.vertex.VertexFormat;
import net.caffeinemc.mods.sodium.api.vertex.buffer.VertexBufferWriter;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import org.lwjgl.system.MemoryStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * The glowing body's tee as a Sodium bulk writer, see {@link MaskConsumerSodiumMixin}. 26.1.2 tees with vanilla's
 * {@code VertexMultiConsumer}, which Sodium writes itself; 26.2 and later have a tee of their own. The mask end goes first and
 * gets the vertices as they are: it only reads them, and the base end's writer may change them where they lie.
 * Applied only with Sodium installed (SodiumMixinPlugin).
 */
@Mixin(value = CustomGlintRenderer.TeeConsumer.class, remap = false)
public abstract class TeeConsumerSodiumMixin implements VertexBufferWriter {

    @Shadow @Final private VertexConsumer a;
    @Shadow @Final private VertexConsumer b;

    @Override
    public void sodium$push(MemoryStack stack, long ptr, int count, VertexFormat format) {
        VertexBufferWriter.sodium$of(b).sodium$push(stack, ptr, count, format);
        VertexBufferWriter.sodium$of(a).sodium$push(stack, ptr, count, format);
    }

    @Override
    public boolean sodium$canUseIntrinsics() {
        return VertexBufferWriter.sodium$tryOf(a) != null && VertexBufferWriter.sodium$tryOf(b) != null;
    }
}
