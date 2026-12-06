package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.vertex.BufferBuilder;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.client.renderer.MultiBufferSource;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;

/**
 * Vanilla's HashSet makes a node for every builder that starts a batch, so every glint type paid one each time it
 * began (259 KB a frame summed over the Epic Knights glint scenes without Embeddium, JFR 2026-12-05). An open
 * addressing set allocates nothing per add; BufferBuilder has no equals of its own, so identity is what the HashSet
 * compared. Embeddium's own BufferSourceMixin puts the same set here, and this leaves one it finds alone. The field is
 * declared Set, and no other installed mod reads it (every mod jar searched, Performance included).
 */
@Mixin(MultiBufferSource.BufferSource.class)
public class BufferSourceMixin {

    @Shadow(aliases = {"f_109907_"}) @Final @Mutable protected Set<BufferBuilder> startedBuffers;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void cg_openAddressedStarted(CallbackInfo ci) {
        if (!(startedBuffers instanceof ReferenceOpenHashSet)) startedBuffers = new ReferenceOpenHashSet<>();
    }
}
