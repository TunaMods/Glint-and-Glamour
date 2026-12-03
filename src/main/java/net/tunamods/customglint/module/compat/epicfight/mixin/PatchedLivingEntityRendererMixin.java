package net.tunamods.customglint.module.compat.epicfight.mixin;

import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.world.entity.LivingEntity;
import net.tunamods.customglint.module.compat.epicfight.client.EpicFightEntityGlow;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * HEAD wraps the buffer source and RETURN queues the ring (EpicFightEntityGlow); no subclass overrides render. The
 * handler takes only the leading entity argument, so nothing here references Epic Fight's types.
 */
@Pseudo
@Mixin(targets = "yesman.epicfight.client.renderer.patched.entity.PatchedLivingEntityRenderer", remap = false)
public class PatchedLivingEntityRendererMixin {

    private static final String RENDER =
            "render(Lnet/minecraft/world/entity/LivingEntity;"
            + "Lyesman/epicfight/world/capabilities/entitypatch/LivingEntityPatch;"
            + "Lnet/minecraft/client/renderer/entity/LivingEntityRenderer;"
            + "Lnet/minecraft/client/renderer/MultiBufferSource;"
            + "Lcom/mojang/blaze3d/vertex/PoseStack;IF)V";

    @ModifyVariable(method = RENDER, at = @At("HEAD"), argsOnly = true, ordinal = 0, require = 0, remap = false)
    private MultiBufferSource cg_ef_wrapBuffer(MultiBufferSource original, LivingEntity entity) {
        return EpicFightEntityGlow.wrap(entity, original);
    }

    @Inject(method = RENDER, at = @At("RETURN"), require = 0, remap = false)
    private void cg_ef_flushOutline(CallbackInfo ci) {
        EpicFightEntityGlow.flush();
    }
}
