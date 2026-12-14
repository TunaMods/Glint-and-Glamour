package net.tunamods.customglint.common.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.minecraft.client.renderer.DynamicGpuData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.HashMap;
import java.util.Map;

/**
 * Hands a transform already written this frame its first slice back. Vanilla only reuses the slice of the write
 * just before, and a glint type's texture matrix differs from the plain one, so with glints between them every
 * armor and item type wrote the same plain transform again, each a buffer map and unmap ({@code RenderType.prepare}
 * was 10 to 13% of the render thread in the world glint scenes on 26.2, JFR jfr-20261208-041025). The new slices also
 * stopped ImmediatelyFast merging those vanilla draws, which it does by comparing prepared types.
 *
 * <p>A key whose matrices are changed after the write only misses: the map keeps the hash from the insert.
 */
@Mixin(DynamicGpuData.class)
public class DynamicGpuDataMixin {

    @Unique
    private final Map<DynamicGpuData.Transform, GpuBufferSlice> cg_written = new HashMap<>();

    @WrapMethod(method = "writeTransform(Lnet/minecraft/client/renderer/DynamicGpuData$Transform;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;",
            require = 0)
    private GpuBufferSlice cg_reuseTransform(DynamicGpuData.Transform transform, Operation<GpuBufferSlice> original) {
        GpuBufferSlice slice = cg_written.get(transform);
        if (slice == null) {
            slice = original.call(transform);
            cg_written.put(transform, slice);
        }
        return slice;
    }

    @Inject(method = "reset", at = @At("HEAD"), require = 0)
    private void cg_resetWritten(CallbackInfo ci) {
        cg_written.clear();
    }

    @Inject(method = "close", at = @At("HEAD"), require = 0)
    private void cg_closeWritten(CallbackInfo ci) {
        cg_written.clear();
    }
}
