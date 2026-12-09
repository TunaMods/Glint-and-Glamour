package net.tunamods.customglint.common.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.GlintBatch;
import net.tunamods.customglint.common.client.GlintGpuTimer;
import net.tunamods.customglint.common.client.GlintPipelines;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * Draws each run of consecutive glint draws in a feature group through one render pass ({@link GlintBatch.Run}).
 * A draw of another pipeline ends the run before it draws, so the group's order is kept.
 *
 * <p>Off while a shader pack renders: Iris wraps {@code drawFromBuffer} to set up and clear its own state
 * around a wrapped type's draw ({@code MixinPreparedRenderType}, Iris 1.11.4), which a run would skip. Nothing
 * of ours draws in phase under a pack anyway.
 */
@Mixin(RenderTypeFeatureRenderer.class)
public class RenderTypeFeatureRendererMixin {

    @Inject(method = "executeGroup", at = @At("HEAD"), require = 0)
    private void cg_executeGroupHead(FeatureFrameContext context, int groupIndex, List<?> submits, boolean strictlyOrdered,
                                     CallbackInfo ci) {
        GlintBatch.Run.discard(); // a group that threw mid-run must not leak its draws into this one
    }

    @WrapOperation(method = "executeGroup",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/rendertype/PreparedRenderType;drawFromBuffer(Lnet/minecraft/client/renderer/StagedVertexBuffer$ExecuteInfo;)V"),
            require = 0)
    private void cg_runGlintDraws(PreparedRenderType type, StagedVertexBuffer.ExecuteInfo info, Operation<Void> original) {
        if (GlintPipelines.isOwn(type.pipeline()) && !CustomGlintRenderer.isShaderPackActive()) {
            GlintBatch.Run.add(type, info);
            return;
        }
        cg_flushRun();
        original.call(type, info);
    }

    @Inject(method = "executeGroup", at = @At("RETURN"), require = 0)
    private void cg_executeGroupReturn(FeatureFrameContext context, int groupIndex, List<?> submits, boolean strictlyOrdered,
                                       CallbackInfo ci) {
        cg_flushRun();
    }

    @Unique
    private static void cg_flushRun() {
        if (GlintBatch.Run.isEmpty()) return;
        long started = GlintProfiler.begin();
        int query = GlintGpuTimer.begin();
        try {
            GlintBatch.Run.flush();
        } finally {
            GlintGpuTimer.end(query, GlintProfiler.Stat.GPU_GLINT_DRAW);
            GlintProfiler.end(GlintProfiler.Stat.GLINT_BATCH, started);
        }
    }
}
