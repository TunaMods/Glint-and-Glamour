package net.tunamods.customglint.common.mixin;

import net.minecraft.client.renderer.MultiBufferSource;
import net.tunamods.customglint.common.client.GlintDrawBatch;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Marks the span of a full {@code endBatch()}, inside which {@link GlintDrawBatch} gathers the glint draws. */
@Mixin(MultiBufferSource.BufferSource.class)
public class BufferSourceMixin {

    @Inject(method = "endBatch()V", at = @At("HEAD"), require = 0)
    private void cg_beginGlintBatch(CallbackInfo ci) {
        GlintDrawBatch.begin();
    }

    @Inject(method = "endBatch()V", at = @At("RETURN"), require = 0)
    private void cg_endGlintBatch(CallbackInfo ci) {
        GlintDrawBatch.end();
    }
}
