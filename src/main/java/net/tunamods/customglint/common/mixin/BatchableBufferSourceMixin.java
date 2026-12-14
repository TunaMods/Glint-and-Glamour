package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.GlintDrawBatch;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;

import javax.annotation.Nullable;

/**
 * Soft-compat with ImmediatelyFast's {@code enhanced_batching}. IF's {@code BatchableBufferSource.getBuffer}
 * batches every render type whose {@link RenderType#canConsolidateConsecutiveGeometry()} is true (i.e. every
 * {@code QUADS} type, all our glint/glow render types) into a reordered, deferred flush, toggling Iris's
 * vertex-format state per type mid-flush. Against the 26.1 {@code GpuDevice} program cache plus Iris that
 * leaves the bound GL program at 0 for our custom render types, so the sampler-uniform upload in
 * {@code GlCommandEncoder.trySetup} fires {@code GL_INVALID_OPERATION: No active program} once per batched
 * draw, nonstop spam whenever glint/glow is on screen.
 *
 * <p>The fix is to disable batching for OUR render types only: we wrap IF's
 * {@code canConsolidateConsecutiveGeometry()} check to return {@code false} for any render type we own, so IF
 * routes ours through its direct (sequential, non-batched) path, exactly as if IF weren't installed, while
 * every other mod's render types keep full {@code enhanced_batching}. {@code @Pseudo} + a soft string target
 * with {@code require = 0}, so this no-ops when IF is absent or its internals move.
 *
 * <p>With no shader pack in use our types never reach IF at all: they go to a {@link GlintDrawBatch.Sink}.
 */
@Pseudo
@Mixin(targets = "net.raphimc.immediatelyfast.feature.core.BatchableBufferSource", remap = false)
public class BatchableBufferSourceMixin implements GlintDrawBatch.Sinking {

    @Unique @Nullable private GlintDrawBatch.Sink customglint$sink;

    @Override
    @Nullable
    public GlintDrawBatch.Sink customglint$sink() {
        return customglint$sink;
    }

    @WrapMethod(method = "getBuffer", require = 0)
    private VertexConsumer customglint$sinkGlintTypes(RenderType rt, Operation<VertexConsumer> original) {
        if (!GlintDrawBatch.sinking()) return original.call(rt);
        if (customglint$sink == null) customglint$sink = new GlintDrawBatch.Sink();
        return CustomGlintRenderer.isOwnedRenderType(rt) ? customglint$sink.buffer(rt) : original.call(rt);
    }

    @WrapOperation(
            method = "getBuffer",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/rendertype/RenderType;canConsolidateConsecutiveGeometry()Z"),
            require = 0)
    private boolean customglint$dontBatchOurRenderTypes(RenderType rt, Operation<Boolean> original) {
        if (CustomGlintRenderer.isOwnedRenderType(rt)) return false; // → IF's direct path, no program-cache desync
        return original.call(rt);
    }

    @Inject(method = "endBatch(Lnet/minecraft/client/renderer/rendertype/RenderType;)V", at = @At("HEAD"), require = 0)
    private void customglint$endGlintType(RenderType rt, CallbackInfo ci) {
        if (customglint$sink != null) customglint$sink.end(rt);
    }

    // IF's endBatch() replaces BufferSource's without calling it, so BufferSourceMixin never sees a flush of
    // this source: with IF installed the level's glints went out one render pass each again (suite 134502,
    // world_glint: 288 draws, no batch). Same span, same batch.
    @Inject(method = "endBatch()V", at = @At("HEAD"), require = 0)
    private void customglint$beginGlintBatch(CallbackInfo ci) {
        GlintDrawBatch.begin();
    }

    @Inject(method = "endBatch()V", at = @At("RETURN"), require = 0)
    private void customglint$endGlintBatch(CallbackInfo ci) {
        if (customglint$sink != null) customglint$sink.endAll();
        GlintDrawBatch.end();
    }
}
