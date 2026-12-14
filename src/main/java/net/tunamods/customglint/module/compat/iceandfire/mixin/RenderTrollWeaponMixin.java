package net.tunamods.customglint.module.compat.iceandfire.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.module.compat.iceandfire.IceAndFireGlint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

/**
 * Standalone-only compat for Ice &amp; Fire Community Edition. CE's TrollWeaponRenderer implements
 * uranus's {@code DynamicItemRenderer} (method {@code render(...)}, not BEWLR {@code renderByItem})
 * and grabs its VertexConsumer via {@code MultiBufferSource.getBuffer} directly, so
 * ItemRendererMixin's getFoilBuffer hook never fires. At RETURN of {@code render} we re-render the
 * troll-weapon model with our glint render types, re-applying the {@code (0.5, -0.75, 0.5)} translate
 * IaF uses (inside a pushPose/popPose, so it's already unwound at RETURN). The model holds every troll weapon's boxes
 * and the weapon's texture leaves the others out, so only the quads that texture shows are glinted.
 *
 * Glow outline is NOT drawn here: these items read as {@code isCustomRenderer()==true}, so the generic
 * texture-aware special-BEWLR capture in {@code ItemRendererMixin} re-renders them and traces each
 * weapon's real shape against its bound texture (the troll model holds every weapon's geometry; the
 * texture alpha carves which one shows). Only the glint is drawn here.
 *
 * CE's model is a non-static instance field {@code model} (was a static {@code MODEL}); we read it
 * reflectively from the renderer instance and cache the value (a single renderer instance exists).
 */
@Pseudo
@Mixin(targets = "com.iafenvoy.iceandfire.render.item.TrollWeaponRenderer", remap = false)
public class RenderTrollWeaponMixin {

    private static volatile Model CG_MODEL;

    @Inject(method = "render(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;II)V",
            at = @At("RETURN"), require = 0)
    private void cg_apply(ItemStack stack, ItemDisplayContext ctx, PoseStack pose,
            MultiBufferSource buffer, int light, int overlay, CallbackInfo ci) {
        if (CustomGlintRenderer.IN_OUTLINE.get()) return;
        CustomGlint.Data glint = CustomGlint.readForRender(stack);
        if (glint == null) return;
        Model model = CG_MODEL;
        if (model == null) CG_MODEL = model = IceAndFireGlint.modelField(this, "model");
        if (model != null) {
            IceAndFireGlint.drawItemGlint(glint, model, IceAndFireGlint.trollWeaponTexture(stack), pose, buffer, light,
                    overlay, 0.5f, -0.75f, 0.5f);
        }
    }
}
