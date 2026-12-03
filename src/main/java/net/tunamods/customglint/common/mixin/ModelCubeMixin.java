package net.tunamods.customglint.common.mixin;

import net.minecraft.client.model.geom.ModelPart;
import net.tunamods.customglint.common.client.ModelVectors;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.joml.Vector4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Vanilla's {@code ModelPart.Cube.compile} makes a new Vector3f for every face normal and a new Vector4f for every
 * vertex, and reads each once, straight away. Embeddium skips that method for its own buffer writers, but every
 * glint fan-out and glow capture walks a model into a consumer it can't write (a multi with a recorder in it), so
 * each of those walks ran vanilla's: about 0.9 KB a cube. The two {@code new}s hand back {@link ModelVectors}
 * instead. The method is otherwise untouched, so anything else hooking it still runs.
 */
@Mixin(ModelPart.Cube.class)
public class ModelCubeMixin {

    @Redirect(method = "m_171332_", at = @At(value = "NEW", target = "org/joml/Vector4f"), require = 0)
    private Vector4f cg_pos_srg(float x, float y, float z, float w) {
        return ModelVectors.pos(x, y, z, w);
    }

    @Redirect(method = "compile(Lcom/mojang/blaze3d/vertex/PoseStack$Pose;Lcom/mojang/blaze3d/vertex/VertexConsumer;IIFFFF)V",
            at = @At(value = "NEW", target = "org/joml/Vector4f"), require = 0, remap = false)
    private Vector4f cg_pos_named(float x, float y, float z, float w) {
        return ModelVectors.pos(x, y, z, w);
    }

    @Redirect(method = "m_171332_", at = @At(value = "NEW", target = "org/joml/Vector3f"), require = 0)
    private Vector3f cg_normal_srg(Vector3fc normal) {
        return ModelVectors.normal(normal);
    }

    @Redirect(method = "compile(Lcom/mojang/blaze3d/vertex/PoseStack$Pose;Lcom/mojang/blaze3d/vertex/VertexConsumer;IIFFFF)V",
            at = @At(value = "NEW", target = "org/joml/Vector3f"), require = 0, remap = false)
    private Vector3f cg_normal_named(Vector3fc normal) {
        return ModelVectors.normal(normal);
    }
}
