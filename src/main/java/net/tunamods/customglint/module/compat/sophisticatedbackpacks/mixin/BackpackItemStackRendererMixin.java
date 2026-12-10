package net.tunamods.customglint.module.compat.sophisticatedbackpacks.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.entity.ItemRenderer;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import com.google.common.collect.MapMaker;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.GlintQuads;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * BackpackItemStackRenderer takes a buffer straight from the source for each render pass, skipping getFoilBuffer, so
 * at RETURN the model is resolved the same way and drawn again through renderModelLists into the glint layers. SB
 * doesn't push the pose inside renderByItem, so the pose at RETURN is the one the model drew in.
 */
@Pseudo
@Mixin(targets = "net.p3pp3rf1y.sophisticatedbackpacks.client.render.BackpackItemStackRenderer", remap = false)
public class BackpackItemStackRendererMixin {

    // Backpack BEWLR fills more screen than a typical 3D item, so the default isItem=false
    // scale (1.0) makes each design tile look huge. Multiply the user's patternScale by this
    // constant locally so the design still tiles relative to their NBT setting.
    private static final float CG_BACKPACK_PATTERN_SCALE = 32.0f;

    @Inject(method = "m_108829_", at = @At("RETURN"), require = 0)
    private void cg_apply_srg(ItemStack stack, ItemDisplayContext ctx, PoseStack pose,
            MultiBufferSource buffer, int light, int overlay, CallbackInfo ci) {
        cg_apply(stack, pose, buffer, light, overlay);
    }

    @Inject(method = "renderByItem(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;II)V",
            at = @At("RETURN"), require = 0)
    private void cg_apply_named(ItemStack stack, ItemDisplayContext ctx, PoseStack pose,
            MultiBufferSource buffer, int light, int overlay, CallbackInfo ci) {
        cg_apply(stack, pose, buffer, light, overlay);
    }

    // The glint as the backpack draws it, per source glint. Weak identity keys: readCached hands back one Data
    // per distinct glint for as long as it is cached, and a rebuilt Layer[] and Data per backpack per frame was
    // the alternative.
    private static final Map<CustomGlint.Data, CustomGlint.Data> CG_SCALED = new MapMaker().weakKeys().makeMap();

    private static CustomGlint.Data cg_scaled(CustomGlint.Data glint) {
        CustomGlint.Data scaled = CG_SCALED.get(glint);
        if (scaled != null) return scaled;
        CustomGlint.Layer[] orig = glint.layers();
        CustomGlint.Layer[] layers = new CustomGlint.Layer[orig.length];
        for (int i = 0; i < orig.length; i++) {
            layers[i] = orig[i].withPatternScale(orig[i].patternScale() * CG_BACKPACK_PATTERN_SCALE);
        }
        scaled = new CustomGlint.Data(layers);
        CG_SCALED.put(glint, scaled);
        return scaled;
    }

    private static void cg_apply(ItemStack stack, PoseStack pose, MultiBufferSource buffer,
            int light, int overlay) {
        if (CustomGlintRenderer.isInShadowPass()) return;
        // The glow capture re-renders the backpack through this renderer to record its silhouette. The glint
        // already drew on the real pass; here it only landed in the recording, twice over per layer, and the
        // glint + glow profile showed it: two backpack glints per item and 9 MB a frame for a chest of them.
        if (CustomGlintRenderer.IN_OUTLINE.get()) return;
        CustomGlint.Data glint = CustomGlint.readCached(stack);
        if (glint == null) return;

        long started = GlintProfiler.begin();
        try {
            ItemRenderer ir = Minecraft.getInstance().getItemRenderer();
            BakedModel model = ir.getModel(stack, null, Minecraft.getInstance().player, 0);
            if (model == null) return;

            // TRIED collecting the model's quads and writing them to each layer through GlintQuads instead of
            // renderModelLists: the GUI of 90 backpacks went from 1.66 to 0.80 ms here, but 24 dropped backpacks
            // in the world went from 0.45 to 1.30 ms, allocation unchanged in both (the ~4 KB per backpack is the
            // model lookup, not putBulkData). A chain of two or more layers takes putBulkData in GlintLink now.
            VertexConsumer combined = CustomGlintRenderer.glintOnly(buffer, cg_scaled(glint), CustomGlintRenderer.ITEM_MODEL);
            if (combined == null) return;
            // No stack: it only picks each tinted quad's colour, which a glint layer doesn't write, and the backpack's
            // colour handler allocates for every quad (on 1.21.1, 110 KB a frame for a screen of glinted backpacks,
            // JFR).
            GlintQuads.drawModel(model, pose.last(), CustomGlintRenderer.forVertexWrites(combined), light);
        } finally {
            GlintProfiler.end(GlintProfiler.Stat.COMPAT_BACKPACKS, started);
        }
    }

    // The glow capture re-renders the backpack through renderByItem into a record-only source, and each render pass
    // (lambda$renderByItem$0, javap of 3.26.22) hands renderModelLists the real stack, which only picks the tinted
    // quads' colour. The silhouette never reads colour, so the capture passes EMPTY:
    // on 1.21.1 the colour handler (BackpackItem.getMainColor / getAccentColor) was about 210 KB a frame in a screen
    // of glowing backpacks (JFR). Dual SRG/named pair because class-level remap=false leaves vanilla method
    // descriptors as written.
    @WrapOperation(method = "lambda$renderByItem$0",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/client/renderer/entity/ItemRenderer;m_115189_(Lnet/minecraft/client/resources/model/BakedModel;Lnet/minecraft/world/item/ItemStack;IILcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;)V"),
            require = 0)
    private static void cg_untintedCapture_srg(ItemRenderer ir, BakedModel model, ItemStack stack, int light,
            int overlay, PoseStack pose, VertexConsumer vc, Operation<Void> original) {
        original.call(ir, model, CustomGlintRenderer.IN_OUTLINE.get() ? ItemStack.EMPTY : stack, light, overlay, pose, vc);
    }

    @WrapOperation(method = "lambda$renderByItem$0",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/client/renderer/entity/ItemRenderer;renderModelLists(Lnet/minecraft/client/resources/model/BakedModel;Lnet/minecraft/world/item/ItemStack;IILcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;)V"),
            require = 0)
    private static void cg_untintedCapture_named(ItemRenderer ir, BakedModel model, ItemStack stack, int light,
            int overlay, PoseStack pose, VertexConsumer vc, Operation<Void> original) {
        original.call(ir, model, CustomGlintRenderer.IN_OUTLINE.get() ? ItemStack.EMPTY : stack, light, overlay, pose, vc);
    }
}
