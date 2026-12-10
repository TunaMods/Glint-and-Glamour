package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.vertex.BufferBuilder;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.tunamods.customglint.common.client.NoShrinkSet;
import net.tunamods.customglint.common.client.StartedFixedBuffers;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.Set;

/**
 * Vanilla's HashSet makes a node for every builder that starts a batch, so every glint type paid one each time it
 * began (259 KB a frame summed over the Epic Knights glint scenes without Embeddium, JFR 2026-12-05). An open
 * addressing set allocates nothing per add, and NoShrinkSet keeps its table through the removes at each batch end;
 * BufferBuilder has no equals of its own, so identity is what the HashSet compared. Embeddium's own BufferSourceMixin
 * puts a ReferenceOpenHashSet here, and this leaves one it finds alone. The field is declared Set, and no other
 * installed mod reads it (every mod jar searched, Performance included).
 *
 * <p>endBatch() walks the fixed types that have a batch to end, not every fixed type (StartedFixedBuffers).
 */
@Mixin(MultiBufferSource.BufferSource.class)
public class BufferSourceMixin {

    @Shadow(aliases = {"f_109907_"}) @Final @Mutable protected Set<BufferBuilder> startedBuffers;
    @Shadow(aliases = {"f_109904_"}) @Final protected BufferBuilder builder;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void cg_openAddressedStarted(CallbackInfo ci) {
        if (!(startedBuffers instanceof ReferenceOpenHashSet)) startedBuffers = new NoShrinkSet<>();
    }

    @Redirect(method = "m_109911_", at = @At(value = "INVOKE", target = "Ljava/util/Map;keySet()Ljava/util/Set;"),
            require = 0, remap = false)
    private Set<RenderType> cg_startedFixed_srg(Map<RenderType, BufferBuilder> fixed) {
        return StartedFixedBuffers.of(fixed, startedBuffers, builder);
    }

    @Redirect(method = "endBatch()V", at = @At(value = "INVOKE", target = "Ljava/util/Map;keySet()Ljava/util/Set;"),
            require = 0, remap = false)
    private Set<RenderType> cg_startedFixed_named(Map<RenderType, BufferBuilder> fixed) {
        return StartedFixedBuffers.of(fixed, startedBuffers, builder);
    }
}
