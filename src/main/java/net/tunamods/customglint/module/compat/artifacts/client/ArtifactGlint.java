package net.tunamods.customglint.module.compat.artifacts.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.module.compat.client.WornGlintTee;

/**
 * Artifacts draws Curios-worn pieces itself, through getFoilBuffer with entityCutoutNoCull, so the ENTITY surface
 * (EQUAL, NO_LAYERING) matches their depth; ARMOR tests the wrong offset and vanishes. ArtifactGlintMixin arms this
 * for one render and FoilBufferMixin wraps the foil buffer while armed.
 */
public final class ArtifactGlint {
    private ArtifactGlint() {}

    private static final WornGlintTee TEE = new WornGlintTee(CustomGlintRenderer.ENTITY, GlintProfiler.Stat.COMPAT_ARTIFACTS);

    // Every getFoilBuffer call until flush belongs to this artifact, so wrap can't catch unrelated draws.
    public static void arm(LivingEntity entity, ItemStack stack) {
        TEE.armWornPiece(entity, stack);
    }

    public static boolean isArmed() {
        return TEE.isArmed();
    }

    public static VertexConsumer wrap(VertexConsumer base, MultiBufferSource source, RenderType rt) {
        return TEE.wrap(base, source, rt);
    }

    public static void flush() {
        TEE.flushWornPiece();
    }
}
