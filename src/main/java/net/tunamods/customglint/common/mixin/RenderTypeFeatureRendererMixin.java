package net.tunamods.customglint.common.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.commands.RenderPass;
import net.minecraft.client.renderer.StagedVertexBuffer;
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

/**
 * Draws the glint draws of a feature group through {@link GlintBatch.Run}, which sets only the state the draw
 * before left differently. Since 26.3 a group draws into a render pass vanilla hands it, so the pass per draw
 * that 26.2 paid is gone, and what is left of each {@code drawFromBuffer} is its state calls. A draw of
 * another pipeline goes through vanilla and resets what the run assumes, so the group's order is kept.
 *
 * <p>Off while a shader pack renders: Iris wraps a type's {@code draw} to set up and clear its own state
 * around it for a wrapped type ({@code MixinPreparedRenderType}), which a run would skip. Nothing of ours draws
 * in phase under a pack anyway.
 */
@Mixin(RenderTypeFeatureRenderer.class)
public class RenderTypeFeatureRendererMixin {

    // Set from a group's first glint draw to its end, so the section counts once a group.
    @Unique private static boolean cg_timing;
    @Unique private static long cg_started;
    @Unique private static int cg_query;

    @Inject(method = "executeGroup", at = @At("HEAD"), require = 0)
    private void cg_executeGroupHead(CallbackInfo ci) {
        GlintBatch.Run.begin(); // whatever drew into the pass before this group, nothing set is assumed
        cg_timing = false; // a group that threw mid-run must not leave its section open
    }

    @WrapOperation(method = "executeGroup",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/rendertype/PreparedRenderType;drawFromBuffer(Lnet/minecraft/client/renderer/StagedVertexBuffer$ExecuteInfo;Lcom/mojang/renderpearl/api/commands/RenderPass;)V"),
            require = 0)
    private void cg_runGlintDraws(PreparedRenderType type, StagedVertexBuffer.ExecuteInfo info, RenderPass renderPass,
                                  Operation<Void> original) {
        if (GlintPipelines.isOwn(type.pipeline()) && !CustomGlintRenderer.isShaderPackActive()) {
            if (!cg_timing) {
                cg_timing = true;
                cg_started = GlintProfiler.begin();
                cg_query = GlintGpuTimer.begin();
            }
            GlintBatch.Run.draw(renderPass, type, info);
            return;
        }
        GlintBatch.Run.begin();
        original.call(type, info, renderPass);
    }

    @Inject(method = "executeGroup", at = @At("RETURN"), require = 0)
    private void cg_executeGroupReturn(CallbackInfo ci) {
        GlintBatch.Run.begin();
        if (!cg_timing) return;
        cg_timing = false;
        GlintGpuTimer.end(cg_query, GlintProfiler.Stat.GPU_GLINT_DRAW);
        GlintProfiler.end(GlintProfiler.Stat.GLINT_BATCH, cg_started);
    }
}
