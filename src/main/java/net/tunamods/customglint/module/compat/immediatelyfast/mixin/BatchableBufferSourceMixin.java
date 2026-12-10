package net.tunamods.customglint.module.compat.immediatelyfast.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.BufferBuilder;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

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

    // Without a shader mod this source is also the world's (IF overwrites MultiBufferSource.immediateWithBuffers).
    // addNewFallbackBuffer gives every type that starts a batch a new ReferenceLinkedOpenHashSet of builders
    // (fallbackBuffers.computeIfAbsent), and endBatch(RenderType) takes that set out of the map and drops it once the
    // batch is drawn: one set per type per batch, about 100 KB a frame for 24 glinted mobs and 24 items on 1.21.1
    // (JFR, IF 1.6.15, which has the same code). A drawn set is cleared and handed to the next batch instead.
    //
    // endBatch(RenderType) has iterated its set before it removes it, and a nested endBatch runs before the outer
    // one's iteration, so the set the last remove took is done with by the time the next remove runs: that is when it
    // is cleared and kept. No callback is injected, since one would allocate on every call, and endBatch() runs
    // endBatch(RenderType) for every fixed type. Render thread only.
    @Unique private static final ArrayDeque<ReferenceLinkedOpenHashSet<Object>> CG_SPARE = new ArrayDeque<>();
    @Unique private static final int CG_SPARE_CAP = 512;
    @Unique private static Object cg_drawn;

    @WrapOperation(method = "addNewFallbackBuffer",
            at = @At(value = "INVOKE",
                     target = "Ljava/util/Map;computeIfAbsent(Ljava/lang/Object;Ljava/util/function/Function;)Ljava/lang/Object;"),
            require = 0, remap = false)
    private Object cg_reuseSet(Map<Object, Object> pending, Object type, Function<Object, Object> make,
                               Operation<Object> original) {
        Object set = pending.get(type);
        if (set != null) return set;
        ReferenceLinkedOpenHashSet<Object> spare = CG_SPARE.poll();
        if (spare == null) return original.call(pending, type, make);
        pending.put(type, spare);
        return spare;
    }

    // A redirect, not a wrapped operation: Operation.call takes its arguments as an array, one per fixed type per
    // endBatch(), which only the JIT's inlining removes. With Oculus installed one run left it in, 24 bytes for every
    // icon times every glint type on screen: 1.6 MB a frame for 90 icons of 8 layers (suite 100451, 2026-12-10).
    @SuppressWarnings("unchecked")
    @Redirect(method = {"m_109912_", "endBatch(Lnet/minecraft/client/renderer/RenderType;)V"},
            at = @At(value = "INVOKE", target = "Ljava/util/Map;remove(Ljava/lang/Object;)Ljava/lang/Object;"),
            require = 0, remap = false)
    private Object cg_takeSet(Map<Object, Object> pending, Object type) {
        Object done = cg_drawn;
        if (done instanceof ReferenceLinkedOpenHashSet<?> set && CG_SPARE.size() < CG_SPARE_CAP) {
            set.clear();
            CG_SPARE.push((ReferenceLinkedOpenHashSet<Object>) set);
        }
        Object taken = pending.remove(type);
        cg_drawn = taken;
        return taken;
    }
}
