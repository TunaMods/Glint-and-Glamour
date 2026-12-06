package net.tunamods.customglint.module.compat.iceandfire.mixin;

import net.tunamods.customglint.common.client.ModelVectors;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Uranus (Ice and Fire's model library on 1.21.1, in place of Citadel) draws every model box through a doRender that
 * makes a new Vector3f per face and a new Vector4f per vertex and reads them straight back. A glinted or glowing
 * dragon walks its model again for each glint pass and capture, so that was most of the frame's garbage: 3.2 MB a
 * frame for six plain dragons, 5.3 MB glinted (JFR). Same fix as 1.20.1's CitadelModelBoxMixin. All three model-part
 * classes share the method.
 */
@Pseudo
@Mixin(targets = {
        "com.iafenvoy.uranus.client.model.AdvancedModelBox",
        "com.iafenvoy.uranus.client.model.basic.BasicModelPart",
        "com.iafenvoy.uranus.client.model.tools.BasicModelRenderer"
}, remap = false)
public class UranusModelBoxMixin {

    private static final String DO_RENDER =
            "doRender(Lcom/mojang/blaze3d/vertex/PoseStack$Pose;Lcom/mojang/blaze3d/vertex/VertexConsumer;III)V";

    @Redirect(method = DO_RENDER, at = @At(value = "NEW", target = "org/joml/Vector4f"), require = 0, remap = false)
    private Vector4f cg_pos(float x, float y, float z, float w) {
        return ModelVectors.pos(x, y, z, w);
    }

    @Redirect(method = DO_RENDER, at = @At(value = "NEW", target = "org/joml/Vector3f"), require = 0, remap = false)
    private Vector3f cg_normal(Vector3fc normal) {
        return ModelVectors.normal(normal);
    }
}
