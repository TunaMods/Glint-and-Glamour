package net.tunamods.customglint.module.compat.immediatelyfast.mixin;

import com.mojang.blaze3d.vertex.BufferBuilder;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.Collections;
import java.util.Set;

/**
 * ImmediatelyFast's batching ends every fixed type on each endBatch(), wrapping each builder in a new
 * Collections.singleton whether it was drawn into or not, and a GUI ends the batch after every item: 2.7 MB a frame
 * for 90 icons with 8 layers each (JFR). An idle glint type gets the shared empty set instead. A redirect rather than
 * a cancellable inject, which allocates its callback on every call.
 */
@Pseudo
@Mixin(targets = "net.raphimc.immediatelyfast.feature.core.BatchableBufferSource", remap = false)
public abstract class BatchableBufferSourceMixin extends MultiBufferSource.BufferSource {

    // never runs: a mixin's constructor is not merged into the target
    protected BatchableBufferSourceMixin() {
        super(null, null);
    }

    @Shadow(remap = false)
    protected abstract Set<BufferBuilder> getBufferBuilder(RenderType type);

    @Redirect(method = {"m_109912_", "endBatch(Lnet/minecraft/client/renderer/RenderType;)V"},
            at = @At(value = "INVOKE",
                    target = "Lnet/raphimc/immediatelyfast/feature/core/BatchableBufferSource;getBufferBuilder(Lnet/minecraft/client/renderer/RenderType;)Ljava/util/Set;",
                    remap = false),
            require = 0, remap = false)
    private Set<BufferBuilder> cg_skipIdleGlint(@Coerce MultiBufferSource.BufferSource self, RenderType type) {
        if (CustomGlintRenderer.isIdleGlintBuilder(this.fixedBuffers, type)) return Collections.emptySet();
        return getBufferBuilder(type);
    }
}
