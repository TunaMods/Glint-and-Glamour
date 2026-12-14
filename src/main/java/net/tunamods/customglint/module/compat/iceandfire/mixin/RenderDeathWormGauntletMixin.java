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
 * Standalone-only compat for Ice &amp; Fire Community Edition. CE's DeathwormGauntletRenderer
 * implements uranus's {@code DynamicItemRenderer} (method {@code render(...)}, not BEWLR
 * {@code renderByItem}) and grabs its VertexConsumer via {@code MultiBufferSource.getBuffer}
 * directly, bypassing ItemRendererMixin's getFoilBuffer hook. At RETURN of {@code render} we
 * re-render the gauntlet model with our glint render types, re-applying the {@code (0.5, 0.5, 0.5)}
 * translate IaF uses (inside a pushPose/popPose, already unwound at RETURN).
 *
 * Outline is handled by the post-process {@code GlowOutlineRenderer}
 * at the ItemRenderer.render BEWLR boundary, independent of this glint re-render: uranus dispatches
 * through the vanilla BlockEntityWithoutLevelRenderer, so the item reads as {@code isCustomRenderer()==true}
 * and gets the standard glow silhouette.
 *
 * The model stays a static {@code MODEL} field in CE; {@code f.get(renderer)} reads it regardless.
 */
@Pseudo
@Mixin(targets = "com.iafenvoy.iceandfire.render.item.DeathwormGauntletRenderer", remap = false)
public class RenderDeathWormGauntletMixin {

    private static volatile Model CG_MODEL;

    @Inject(method = "render(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;II)V",
            at = @At("RETURN"), require = 0)
    private void cg_apply(ItemStack stack, ItemDisplayContext ctx, PoseStack pose,
            MultiBufferSource buffer, int light, int overlay, CallbackInfo ci) {
        if (CustomGlintRenderer.IN_OUTLINE.get()) return;
        CustomGlint.Data glint = CustomGlint.readForRender(stack);
        if (glint == null) return;
        Model model = CG_MODEL;
        if (model == null) CG_MODEL = model = IceAndFireGlint.modelField(this, "MODEL");
        if (model != null) IceAndFireGlint.drawItemGlint(glint, model, pose, buffer, light, overlay, 0.5f, 0.5f, 0.5f);
    }
}
