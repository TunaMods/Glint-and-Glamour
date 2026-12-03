package net.tunamods.customglint.module.compat.immersivearmors.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.module.compat.immersivearmors.client.ImmersiveArmorsGlint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * IA cancels the vanilla armor draw for its ExtendedArmorItems and draws each slot as Pieces. LayerPiece and
 * ModelPiece share one erased render descriptor, so one mixin hits both; at RETURN the model still holds the pose it
 * drew under. render rather than the shared renderParts: it has the wearer for the ring and fires once per piece,
 * where renderParts runs twice for a dyeable piece.
 */
@Pseudo
@Mixin(targets = {
        "immersive_armors.client.render.entity.piece.LayerPiece",
        "immersive_armors.client.render.entity.piece.ModelPiece"
}, remap = false)
public class ArmorPieceMixin {

    private static final String RENDER =
            "render(Lcom/mojang/blaze3d/vertex/PoseStack;"
            + "Lnet/minecraft/client/renderer/MultiBufferSource;"
            + "I"
            + "Lnet/minecraft/world/entity/LivingEntity;"
            + "Lnet/minecraft/world/item/ItemStack;"
            + "F"
            + "Lnet/minecraft/world/entity/EquipmentSlot;"
            + "Lnet/minecraft/client/model/HumanoidModel;)V";

    @Inject(method = RENDER, at = @At("RETURN"), require = 0, remap = false)
    private void cg_pieceGlint(PoseStack pose, MultiBufferSource buffer, int light, LivingEntity entity,
            ItemStack stack, float partialTick, EquipmentSlot slot, HumanoidModel parentModel, CallbackInfo ci) {
        ImmersiveArmorsGlint.render(this, pose, buffer, light, entity, stack);
    }
}
