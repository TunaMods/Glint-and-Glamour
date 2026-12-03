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
 * Ice and Fire's dragons, troll weapons and their armor are Citadel models, whose {@code doRender} allocates the
 * way vanilla's cube does (see {@code ModelCubeMixin}): a new Vector3f per face and Vector4f per vertex. The
 * dragon armor glint and glow re-render those models every frame, about 100 KB a dragon. Same fix: the two
 * {@code new}s hand back {@link ModelVectors}. It reaches every Citadel model, not only Ice and Fire's.
 */
@Pseudo
@Mixin(targets = {
        "com.github.alexthe666.citadel.client.model.AdvancedModelBox",
        "com.github.alexthe666.citadel.client.model.basic.BasicModelPart"
}, remap = false)
public class CitadelModelBoxMixin {

    private static final String DO_RENDER =
            "doRender(Lcom/mojang/blaze3d/vertex/PoseStack$Pose;Lcom/mojang/blaze3d/vertex/VertexConsumer;IIFFFF)V";

    @Redirect(method = DO_RENDER, at = @At(value = "NEW", target = "org/joml/Vector4f"), require = 0, remap = false)
    private Vector4f cg_pos(float x, float y, float z, float w) {
        return ModelVectors.pos(x, y, z, w);
    }

    @Redirect(method = DO_RENDER, at = @At(value = "NEW", target = "org/joml/Vector3f"), require = 0, remap = false)
    private Vector3f cg_normal(Vector3fc normal) {
        return ModelVectors.normal(normal);
    }
}
