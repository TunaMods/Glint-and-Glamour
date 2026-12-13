package net.tunamods.customglint.common.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.GlintBatch;
import net.tunamods.customglint.common.client.GlintPipelines;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * Keeps the glints of a feature group out of the group's own draws: they are written into a {@link GlintBatch} of
 * the group's and drawn in one render pass when the group has executed, as 26.1.2 draws them through its batch.
 * The batch stages its draws in the frame's own vertex buffer, so they go up with vanilla's one upload.
 *
 * <p>Left in a group, every glint type is a staged draw with its builder and mesh, prepared and executed on its
 * own, and a scene of distinct glints is a type per layer per object: with the pack off the level allocated 390 KB
 * over the plain scene for 48 glinted objects against 159 on 26.1.2 (suites 015148 and 063257, world_glint), 240
 * of it in vanilla's dispatch of those draws.
 *
 * <p>A glint draws after everything else in its group. Its depth test still decides what it lands on.
 *
 * <p>Off while a shader pack renders the level: nothing of ours draws in phase there, and the shader mod has its
 * own hooks on a group's draws. A GUI picture counts as no pack ({@link CustomGlintRenderer#isShaderPackActive}).
 */
@Mixin(RenderTypeFeatureRenderer.class)
public class RenderTypeFeatureRendererMixin {

    // The batch of each group prepared this frame, by group index, null for a group with no glint in it.
    @Unique private final List<GlintBatch> cg_batches = new ArrayList<>();
    // The batch of the group being prepared, made at its first glint.
    @Unique private GlintBatch cg_current;
    // The frame's staged vertex buffer, while a group is being prepared.
    @Unique private StagedVertexBuffer cg_staged;

    @Inject(method = "prepareGroup", at = @At("HEAD"), require = 0)
    private void cg_prepareGroupHead(FeatureFrameContext context, List<?> submits, boolean strictlyOrdered,
                                     CallbackInfo ci) {
        // A group that threw mid-build never reached RETURN.
        if (cg_current != null) GlintBatch.releasePhase(cg_current);
        cg_current = null;
        cg_staged = context.stagedVertexBuffer();
    }

    @WrapMethod(method = "getVertexBuilder", require = 0)
    private VertexConsumer cg_glintBuilder(RenderType renderType, Operation<VertexConsumer> original) {
        if (cg_staged == null || !GlintPipelines.isOwn(renderType.state.pipeline)
                || CustomGlintRenderer.isShaderPackActive()) {
            return original.call(renderType);
        }
        GlintBatch batch = cg_current;
        if (batch == null) cg_current = batch = GlintBatch.obtainPhase(cg_staged);
        return batch.getBuffer(renderType);
    }

    @Inject(method = "prepareGroup", at = @At("RETURN"), require = 0)
    private void cg_prepareGroupReturn(FeatureFrameContext context, List<?> submits, boolean strictlyOrdered,
                                       CallbackInfo ci) {
        // Into the frame's staged buffer before vanilla uploads it.
        if (cg_current != null) cg_current.build();
        cg_batches.add(cg_current);
        cg_current = null;
        cg_staged = null;
    }

    @Inject(method = "executeGroup", at = @At("RETURN"), require = 0)
    private void cg_executeGroupReturn(FeatureFrameContext context, int groupIndex, List<?> submits, boolean strictlyOrdered,
                                       CallbackInfo ci) {
        if (groupIndex < 0 || groupIndex >= cg_batches.size()) return;
        GlintBatch batch = cg_batches.get(groupIndex);
        if (batch != null) batch.flush();
    }

    @Inject(method = "finishExecute", at = @At("HEAD"), require = 0)
    private void cg_finishExecute(FeatureFrameContext context, CallbackInfo ci) {
        for (int i = 0; i < cg_batches.size(); i++) {
            GlintBatch batch = cg_batches.get(i);
            if (batch != null) GlintBatch.releasePhase(batch);
        }
        cg_batches.clear();
    }
}
