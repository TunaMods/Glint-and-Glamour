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
 * Makes the glow mask's box tracker a Sodium bulk writer. Sodium draws a ModelPart through its cuboid writer only
 * when every consumer in the draw is one (VertexMultiConsumer$Double asks both ends), so a glowing body teed into
 * the mask sent the whole body, base and mask, down vanilla's per-vertex Cube.compile, and Sodium logged the class
 * as unsupported. Applied only with Sodium installed (SodiumMixinPlugin).
 */
@Mixin(value = CustomGlintRenderer.AABBTrackingConsumer.class, remap = false)
public abstract class AABBTrackingConsumerSodiumMixin implements VertexBufferWriter {

    @Shadow @Final private VertexConsumer wrapped;

    @Shadow private void track(float x, float y, float z) {}

    @Override
    public void push(MemoryStack stack, long ptr, int count, VertexFormat format) {
        int stride = format.getVertexSize();
        ByteBuffer vertices = PushedVertices.over(stack, ptr, (long) count * stride);
        int position = PushedVertices.at(ptr) + format.getOffset(VertexFormatElement.POSITION);
        for (int i = 0; i < count; i++, position += stride) {
            track(vertices.getFloat(position), vertices.getFloat(position + 4), vertices.getFloat(position + 8));
        }
        VertexBufferWriter.of(wrapped).push(stack, ptr, count, format);
    }

    @Override
    public boolean canUseIntrinsics() {
        return VertexBufferWriter.tryOf(wrapped) != null;
    }
}
