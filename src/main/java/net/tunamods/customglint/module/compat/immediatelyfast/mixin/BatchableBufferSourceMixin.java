package net.tunamods.customglint.module.compat.immediatelyfast.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.ArrayDeque;
import java.util.Map;
import java.util.function.Function;

/**
 * ImmediatelyFast 1.6.15's batching source, which without a shader mod is the source the world's entities draw into.
 * Its getBuffer gives every type that starts a batch a new ReferenceLinkedOpenHashSet of builders
 * (pendingBuffers.computeIfAbsent), and drawDirect takes that set out of the map and drops it once the batch is
 * drawn: one set per type per batch, about 100 KB a frame for 24 glinted mobs and 24 items (JFR, no Iris). A drawn
 * set is cleared and handed to the next batch instead. 1.20.1's compat targets IF 1.5.5's end-of-batch singleton,
 * which 1.6.15 no longer has.
 *
 * <p>drawDirect only draws, so it never runs inside itself, and the set it took is done with by the time the next
 * drawDirect takes one: that is when it is cleared and kept. No callback is injected, since one would allocate on
 * every call, and endBatch() runs drawDirect for every fixed type.
 */
@Pseudo
@Mixin(targets = "net.raphimc.immediatelyfast.feature.core.BatchableBufferSource", remap = false)
public abstract class BatchableBufferSourceMixin {

    // Cleared sets for the next batch, and the set the last drawDirect took. Render thread only.
    @Unique private static final ArrayDeque<ReferenceLinkedOpenHashSet<Object>> CG_SPARE = new ArrayDeque<>();
    @Unique private static final int CG_SPARE_CAP = 512;
    @Unique private static Object cg_drawn;

    @WrapOperation(method = "getBuffer",
            at = @At(value = "INVOKE",
                     target = "Ljava/util/Map;computeIfAbsent(Ljava/lang/Object;Ljava/util/function/Function;)Ljava/lang/Object;"),
            require = 0)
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
    // endBatch(), which only the JIT's inlining removes. On 1.20.1 one run left it in, 24 bytes for every icon times
    // every glint type on screen: 1.6 MB a frame for 90 icons of 8 layers (2026-12-10).
    @SuppressWarnings("unchecked")
    @Redirect(method = "drawDirect",
            at = @At(value = "INVOKE", target = "Ljava/util/Map;remove(Ljava/lang/Object;)Ljava/lang/Object;"),
            require = 0)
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
