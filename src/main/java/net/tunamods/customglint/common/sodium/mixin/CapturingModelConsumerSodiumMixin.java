package net.tunamods.customglint.common.sodium.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import net.caffeinemc.mods.sodium.api.vertex.buffer.VertexBufferWriter;
import net.tunamods.customglint.common.client.EntityGlintRender;
import org.lwjgl.system.MemoryStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Makes the glow recorder a Sodium bulk writer. Sodium draws a ModelPart through its cuboid writer only when every
 * consumer in the draw is one (VertexMultiConsumer$Double asks both ends), so a recorder teed into a worn piece's
 * draw (WornGlintTee: Mekanism, Artifacts) or the tee fallback sent the whole piece, glint and base, down vanilla's
 * per-vertex Cube.compile. Applied only with Sodium installed (SodiumMixinPlugin).
 */
@Mixin(value = EntityGlintRender.CapturingModelConsumer.class, remap = false)
public abstract class CapturingModelConsumerSodiumMixin implements VertexBufferWriter {

    @Shadow public VertexConsumer delegate;
    @Shadow public boolean chainEnd;

    @Shadow public abstract void recordPushed(long ptr, int count, int stride, int posOffset, int uvOffset);

    @Override
    public void sodium$push(MemoryStack stack, long ptr, int count, VertexFormat format) {
        recordPushed(ptr, count, format.getVertexSize(), format.getOffset(VertexFormatElement.POSITION),
                format.getOffset(VertexFormatElement.UV0));
        if (delegate != null) VertexBufferWriter.copyInto(VertexBufferWriter.of(delegate), stack, ptr, count, format);
    }

    // Bulk only when a real draw rides along: teed (its delegate decides) or the end of a chain that draws. A
    // record-only re-render has no pipeline to match, and Sodium's item path would run its full vertex encoder into
    // it where our putBulkData records position and uv alone (a backpack's glow capture went 0.64 to 1.10 ms).
    @Override
    public boolean sodium$canUseIntrinsics() {
        return delegate != null ? VertexBufferWriter.tryOf(delegate) != null : chainEnd;
    }

    @Override
    public boolean sodium$canUseIntrinsics(VertexFormat format) {
        if (!format.contains(VertexFormatElement.POSITION) || !format.contains(VertexFormatElement.UV0)) return false;
        return delegate != null ? VertexBufferWriter.tryOf(delegate, format) != null : chainEnd;
    }
}
