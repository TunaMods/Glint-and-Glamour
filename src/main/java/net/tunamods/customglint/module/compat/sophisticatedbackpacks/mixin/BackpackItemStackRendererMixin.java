package net.tunamods.customglint.module.compat.sophisticatedbackpacks.mixin;

import com.google.common.collect.MapMaker;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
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
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Standalone-only compat: BackpackItemStackRenderer (BEWLR) iterates renderPasses from its
 * BakedModel and calls MultiBufferSource.getBuffer(RenderType) directly per pass, bypassing
 * ItemRenderer.getFoilBuffer, so ItemRendererMixin never wraps the consumer with our glint
 * layers. The outline already works because it's the generic post-process silhouette driven from
 * ItemRenderer.render at the BEWLR boundary, independent of getFoilBuffer.
 *
 * At RETURN of renderByItem we re-resolve the baked model the same way SB did and submit it
 * to ItemRenderer.renderModelLists with a VertexMultiConsumer of our glint render types. SB
 * does not push/pop pose inside renderByItem, so the pose state at RETURN matches what the
 * model was rendered in, so no extra translate is needed.
 *
 * isItem=false on forGlint (3D BEWLR scale 1.0), same as the troll weapon path.
 */
@Pseudo
@Mixin(targets = "net.p3pp3rf1y.sophisticatedbackpacks.client.render.BackpackItemStackRenderer", remap = false)
public class BackpackItemStackRendererMixin {

    // Backpack BEWLR fills more screen than a typical 3D item, so the default isItem=false
    // scale (1.0) makes each design tile look huge. Multiply the user's patternScale by this
    // constant locally so the design still tiles relative to their NBT setting.
    private static final float CG_BACKPACK_PATTERN_SCALE = 32.0f;
    // readForRender hands back the component's own Data while the stack is unchanged, so the scaled copy is kept per
    // instance instead of rebuilt for every backpack every frame. Weak keys compare by identity.
    private static final Map<CustomGlint.Data, CustomGlint.Data> CG_SCALED = new MapMaker().weakKeys().makeMap();

    @Inject(method = "renderByItem(Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/item/ItemDisplayContext;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;II)V",
            at = @At("RETURN"), require = 0)
    private void cg_apply_named(ItemStack stack, ItemDisplayContext ctx, PoseStack pose,
            MultiBufferSource buffer, int light, int overlay, CallbackInfo ci) {
        long started = GlintProfiler.begin();
        try {
            cg_apply(stack, pose, buffer, light, overlay);
        } finally {
            GlintProfiler.end(GlintProfiler.Stat.COMPAT_BACKPACKS, started);
        }
    }

    private static void cg_apply(ItemStack stack, PoseStack pose, MultiBufferSource buffer,
            int light, int overlay) {
        // The glow capture re-renders the backpack through this renderer; the glint already drew on the real pass.
        if (CustomGlintRenderer.IN_OUTLINE.get() || CustomGlintRenderer.isInShadowPass()) return;
        CustomGlint.Data glint = CustomGlint.readForRender(stack);
        if (glint == null) return;

        ItemRenderer ir = Minecraft.getInstance().getItemRenderer();
        BakedModel model = ir.getModel(stack, null, Minecraft.getInstance().player, 0);
        if (model == null) return;

        CustomGlint.Data scaled = CG_SCALED.computeIfAbsent(glint, g -> cg_scaled(g));
        CustomGlint.Layer[] layers = scaled.layers();
        List<VertexConsumer> list = new ArrayList<>();
        for (int li = 0; li < layers.length; li++) {
            if (CustomGlint.isChromatic(layers[li])) {
                // Chromatic has no PNG, so forGlint skipped it and the backpack showed no chromatic slick.
                // Off-pack, draw the in-phase 3D-item chromatic slick at the special-item scale; under a pack
                // that program is hijacked and ItemRendererMixin's special-item capture (the backpack is an
                // isCustomRenderer BEWLR item) drains it post-pass, the same path that traces the glow ring.
                if (!CustomGlintRenderer.irisOverridesShaders()) {
                    RenderType rt = CustomGlintRenderer.forChromaticSpecialGlint(scaled, li, false);
                    if (rt != null) list.add(CustomGlintRenderer.glintBuffer(buffer, rt));
                }
                continue;
            }
            CustomGlintRenderer.fanLayerBuffers(list, buffer, scaled, li,
                    (l, c, i) -> CustomGlintRenderer.forGlint(scaled, l, c, false, i, false));
        }
        // TRIED (1.20.1) collecting the model's quads and writing them to each layer through GlintQuads instead of
        // renderModelLists: the GUI of 90 backpacks got faster, but 24 dropped backpacks in the world went from 0.45
        // to 1.30 ms. renderModelLists through combineForQuads takes putBulkData in GlintLink (or GlintLink.Single for
        // one layer), so the layers skip Sodium's boxing and vanilla's per-quad garbage all the same.
        VertexConsumer combined = CustomGlintRenderer.combineForQuads(list);
        if (combined == null) return;
        // The stack only picks each tinted quad's colour, which a glint layer doesn't write. Passing it ran the
        // backpack's colour handler for every quad, and that allocates: 110 KB a frame for a screen of glinted
        // backpacks (JFR).
        ir.renderModelLists(model, ItemStack.EMPTY, light, overlay, pose, combined);
    }

    // The glow capture re-renders the backpack through renderByItem into a record-only source, and each render pass
    // (lambda$renderByItem$0, javap of 3.26.23) hands renderModelLists the real stack, which only picks the tinted
    // quads' colour. The silhouette never reads colour, so the capture passes EMPTY, as the glint pass above does:
    // the colour handler (BackpackItem.getMainColor / getAccentColor through LegacyBackpackDataMigration) was about
    // 210 KB a frame in a screen of glowing backpacks (JFR).
    @WrapOperation(method = "lambda$renderByItem$0",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/client/renderer/entity/ItemRenderer;renderModelLists(Lnet/minecraft/client/resources/model/BakedModel;Lnet/minecraft/world/item/ItemStack;IILcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;)V"),
            require = 0)
    private static void cg_untintedCapture(ItemRenderer ir, BakedModel model, ItemStack stack, int light, int overlay,
            PoseStack pose, VertexConsumer vc, Operation<Void> original) {
        original.call(ir, model, CustomGlintRenderer.IN_OUTLINE.get() ? ItemStack.EMPTY : stack, light, overlay, pose, vc);
    }

    private static CustomGlint.Data cg_scaled(CustomGlint.Data glint) {
        CustomGlint.Layer[] orig = glint.layers();
        CustomGlint.Layer[] layers = new CustomGlint.Layer[orig.length];
        for (int i = 0; i < orig.length; i++) {
            layers[i] = orig[i].withPatternScale(orig[i].patternScale() * CG_BACKPACK_PATTERN_SCALE);
        }
        return new CustomGlint.Data(layers);
    }
}
