package net.tunamods.customglint.common.sodium.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import net.caffeinemc.mods.sodium.api.vertex.buffer.VertexBufferWriter;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.PushedVertices;
import org.lwjgl.system.MemoryStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.nio.ByteBuffer;

/**
 * The color override as a Sodium bulk writer, see {@link MaskConsumerSodiumMixin}. It recolors the pushed vertices
 * where they lie, as Sodium's own writer for vanilla's outline generator does, so it must not be an end of a tee
 * ({@link TeeConsumerSodiumMixin}). Applied only with Sodium installed (SodiumMixinPlugin).
 */
@Mixin(value = CustomGlintRenderer.FullColorOverrideConsumer.class, remap = false)
public abstract class FullColorOverrideConsumerSodiumMixin implements VertexBufferWriter {

    @Shadow @Final private VertexConsumer wrapped;
    @Shadow @Final private int argb;

    @Override
    public void push(MemoryStack stack, long ptr, int count, VertexFormat format) {
        VertexFormatElement element = format.getElement("Color");
        if (element != null) {
            // Vertex colors are the bytes R, G, B, A in memory order.
            int abgr = (argb & 0xFF00FF00) | ((argb >> 16) & 0xFF) | ((argb & 0xFF) << 16);
            int stride = format.getVertexSize();
            ByteBuffer vertices = PushedVertices.over(stack, ptr, (long) count * stride);
            int color = PushedVertices.at(ptr) + element.offset();
            for (int i = 0; i < count; i++, color += stride) vertices.putInt(color, abgr);
        }
        VertexBufferWriter.of(wrapped).push(stack, ptr, count, format);
    }

    @Override
    public boolean canUseIntrinsics() {
        return VertexBufferWriter.tryOf(wrapped) != null;
    }
}
