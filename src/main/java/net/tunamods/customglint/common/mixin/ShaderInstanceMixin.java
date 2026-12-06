package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.ShaderInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;

/**
 * setDefaultUniforms opens with {@code for (i < 12) setSampler("Sampler" + i, RenderSystem.getShaderTexture(i))}, run
 * for every draw call: a new name string and, for a texture id past the Integer cache, a new box each time. Every glint
 * layer is a draw of its own, so a screen of 8x8 glinted icons made 578 KB a frame of it (JFR, glint.draw). The same
 * calls are made here first, with constant names and a kept box per texture id, and the loop is skipped.
 */
@Mixin(ShaderInstance.class)
public class ShaderInstanceMixin {

    @Unique
    private static final String[] CG_SAMPLER_NAMES = new String[12];
    // One box per texture id, by id. A box per slot was made again whenever the slot's texture changed, which is every
    // draw while the glow drain or a glint batch goes from one texture to the next (Integer.valueOf, JFR).
    @Unique
    private static Integer[] cg_idBoxes = new Integer[1024];

    static {
        for (int i = 0; i < 12; i++) CG_SAMPLER_NAMES[i] = "Sampler" + i;
    }

    @Unique
    private static Integer cg_box(int tex) {
        if (tex < 0 || tex >= 1 << 16) return tex;
        if (tex >= cg_idBoxes.length) cg_idBoxes = Arrays.copyOf(cg_idBoxes, Math.max(tex + 1, cg_idBoxes.length * 2));
        Integer box = cg_idBoxes[tex];
        if (box == null) cg_idBoxes[tex] = box = tex;
        return box;
    }

    @Inject(method = "setDefaultUniforms", at = @At("HEAD"))
    private void cg_setSamplers(CallbackInfo ci) {
        ShaderInstance self = (ShaderInstance) (Object) this;
        for (int i = 0; i < 12; i++) {
            self.setSampler(CG_SAMPLER_NAMES[i], cg_box(RenderSystem.getShaderTexture(i)));
        }
    }

    @ModifyConstant(method = "setDefaultUniforms", constant = @Constant(intValue = 12))
    private int cg_skipSamplerLoop(int count) {
        return 0;
    }
}
