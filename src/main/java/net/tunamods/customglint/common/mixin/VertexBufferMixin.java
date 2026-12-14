package net.tunamods.customglint.common.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexBuffer;
import net.minecraft.client.renderer.ShaderInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

/**
 * _drawWithShader opens with {@code for (i < 12) shader.setSampler("Sampler" + i, RenderSystem.getShaderTexture(i))},
 * run for every draw call: a new name string and a boxed id each time. Every glint layer is a draw of its own, so
 * without Embeddium it was 12 strings a glint draw (JFR, 2026-12-05). The bound is read once, before the first pass,
 * so its handler makes the same calls with constant names and the unit's last box, and returns 0 to skip the loop.
 * Embeddium replaces the same bound the same way; CoreMixinPlugin drops this when it is installed.
 */
@Mixin(VertexBuffer.class)
public class VertexBufferMixin {

    @Unique
    private static final String[] CG_SAMPLER_NAMES = new String[12];
    @Unique
    private static final Integer[] CG_SAMPLER_IDS = new Integer[12];

    static {
        for (int i = 0; i < 12; i++) CG_SAMPLER_NAMES[i] = "Sampler" + i;
    }

    @ModifyConstant(method = "m_166876_", constant = @Constant(intValue = 12), require = 0, remap = false)
    private int cg_setSamplers_srg(int count, @Local(argsOnly = true) ShaderInstance shader) {
        return cg_setSamplers(shader);
    }

    @ModifyConstant(method = "_drawWithShader", constant = @Constant(intValue = 12), require = 0, remap = false)
    private int cg_setSamplers_named(int count, @Local(argsOnly = true) ShaderInstance shader) {
        return cg_setSamplers(shader);
    }

    @Unique
    private static int cg_setSamplers(ShaderInstance shader) {
        for (int i = 0; i < 12; i++) {
            int tex = RenderSystem.getShaderTexture(i);
            Integer id = CG_SAMPLER_IDS[i];
            if (id == null || id != tex) CG_SAMPLER_IDS[i] = id = tex;
            shader.setSampler(CG_SAMPLER_NAMES[i], id);
        }
        return 0;
    }
}
