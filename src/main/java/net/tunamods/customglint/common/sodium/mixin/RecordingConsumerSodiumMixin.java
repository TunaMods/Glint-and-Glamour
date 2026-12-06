package net.tunamods.customglint.common.sodium.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import net.caffeinemc.mods.sodium.api.vertex.buffer.VertexBufferWriter;
import org.lwjgl.system.MemoryStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * The special-item glow recorder (trident, shield, any BEWLR item re-rendered for its silhouette) as a Sodium bulk
 * writer, so the model parts it records or tees take Sodium's cuboid writer; see
 * {@link CapturingModelConsumerSodiumMixin}. Applied only with Sodium installed (SodiumMixinPlugin).
 */
@Mixin(targets = "net.tunamods.customglint.common.client.GlowOutlineRenderer$CapturingBufferSource$RecordingConsumer",
        remap = false)
public abstract class RecordingConsumerSodiumMixin implements VertexBufferWriter {

    @Shadow private VertexConsumer d;

    @Shadow abstract void recordPushed(long ptr, int count, int stride, int posOffset, int uvOffset);

    @Override
    public void sodium$push(MemoryStack stack, long ptr, int count, VertexFormat format) {
        recordPushed(ptr, count, format.getVertexSize(), format.getOffset(VertexFormatElement.POSITION),
                format.getOffset(VertexFormatElement.UV0));
        if (d != null) VertexBufferWriter.copyInto(VertexBufferWriter.of(d), stack, ptr, count, format);
    }

    // Bulk only when it tees a real draw; record-only declines (see CapturingModelConsumerSodiumMixin).
    @Override
    public boolean sodium$canUseIntrinsics() {
        return d != null && VertexBufferWriter.tryOf(d) != null;
    }

    @Override
    public boolean sodium$canUseIntrinsics(VertexFormat format) {
        return d != null && format.contains(VertexFormatElement.POSITION) && format.contains(VertexFormatElement.UV0)
                && VertexBufferWriter.tryOf(d, format) != null;
    }
}
