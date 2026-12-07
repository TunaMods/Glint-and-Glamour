package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.vertex.MeshData;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.GlintDrawBatch;
import net.tunamods.customglint.common.client.GlintGpuTimer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hands a glint RenderType's mesh to {@link GlintDrawBatch} while a buffer source ends its whole batch, and times
 * the ones still drawn here for {@code /glintprofile} (glint.draw and gpu.glintDraw).
 * The timing does nothing unless a profile run is on. Also carries the mark of a type the renderer made.
 */
@Mixin(RenderType.class)
public class RenderTypeMixin implements CustomGlintRenderer.OwnedType {

    @Unique private boolean customglint$owned;

    @Override
    public boolean customglint$owned() {
        return customglint$owned;
    }

    @Override
    public void customglint$markOwned() {
        customglint$owned = true;
    }

    // Render thread only, and draw never nests.
    @Unique private static long cg_drawStarted;
    @Unique private static int cg_drawQuery = -1;

    @Inject(method = "draw", at = @At("HEAD"), cancellable = true, require = 0)
    private void cg_profileDrawStart(MeshData mesh, CallbackInfo ci) {
        if (GlintDrawBatch.capture((RenderType) (Object) this, mesh)) {
            ci.cancel();
            return;
        }
        if (!GlintProfiler.isOn() || !customglint$owned) return;
        cg_drawStarted = GlintProfiler.begin();
        cg_drawQuery = GlintGpuTimer.begin();
    }

    @Inject(method = "draw", at = @At("RETURN"), require = 0)
    private void cg_profileDrawEnd(MeshData mesh, CallbackInfo ci) {
        if (cg_drawStarted == 0L) return;
        GlintGpuTimer.end(cg_drawQuery, GlintProfiler.Stat.GPU_GLINT_DRAW);
        GlintProfiler.end(GlintProfiler.Stat.GLINT_DRAW, cg_drawStarted);
        cg_drawStarted = 0L;
        cg_drawQuery = -1;
    }
}
