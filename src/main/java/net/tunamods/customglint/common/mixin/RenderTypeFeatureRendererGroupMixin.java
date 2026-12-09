package net.tunamods.customglint.common.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.tunamods.customglint.common.client.GlintPipelines;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;

/**
 * Keeps a glint draw out of a reorderable group's search for an equal earlier draw, so it gets one draw per
 * submit as it does without ImmediatelyFast. That mod makes every group reorderable and gives
 * {@code ScissorState} an equals, which turns the search on: each new draw's prepared type is compared with
 * every draw before it, texture list first. The scenes hold a few hundred glint types that differ by texture,
 * so nearly every search walks the whole list and fails: 15% of the render thread in world_trims_both, 6% in
 * world_glint (JFR jfr-20261208-041025, ImmediatelyFast 1.16.5). Consecutive geometry of one type still
 * shares a draw, which the group checks by identity before it gets here.
 */
@Mixin(targets = "net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer$Group")
public class RenderTypeFeatureRendererGroupMixin {

    @WrapOperation(method = "getOrAddDraw",
            at = @At(value = "INVOKE", target = "Ljava/util/List;indexOf(Ljava/lang/Object;)I"),
            require = 0)
    private int cg_skipGlintSearch(List<?> prepared, Object type, Operation<Integer> original) {
        if (type instanceof PreparedRenderType p && GlintPipelines.isOwn(p.pipeline())) return -1;
        return original.call(prepared, type);
    }
}
