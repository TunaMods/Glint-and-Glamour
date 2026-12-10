package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.VertexFormat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(BufferBuilder.class)
public interface BufferBuilderAccessor {
    // the format of the batch being built, or of the last one
    @Accessor("format")
    VertexFormat customglint$format();

    // where in the builder's buffer the next vertex starts, between vertices
    @Accessor("nextElementByte")
    int customglint$nextElementByte();

    @Accessor("nextElementByte")
    void customglint$nextElementByte(int at);

    @Accessor("vertices")
    int customglint$vertices();

    @Accessor("vertices")
    void customglint$vertices(int count);

    // grows the buffer until that many bytes fit after nextElementByte
    @Invoker("ensureCapacity")
    void customglint$ensureCapacity(int bytes);
}
