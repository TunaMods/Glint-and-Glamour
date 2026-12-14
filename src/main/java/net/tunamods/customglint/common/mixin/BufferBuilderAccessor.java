package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.VertexFormat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(BufferBuilder.class)
public interface BufferBuilderAccessor {
    @Accessor("building") boolean cg$building();
    @Accessor("building") void cg$setBuilding(boolean building);
    @Accessor("buffer") ByteBufferBuilder cg$buffer();
    @Accessor("vertices") int cg$vertices();
    @Accessor("vertices") void cg$setVertices(int vertices);
    @Accessor("vertexPointer") void cg$setVertexPointer(long pointer);
    @Accessor("elementsToFill") void cg$setElementsToFill(int elements);
    @Accessor("format") VertexFormat cg$format();
    @Accessor("mode") VertexFormat.Mode cg$mode();
}
