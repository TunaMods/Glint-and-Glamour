package net.tunamods.customglint.module.compat.iceandfire.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;
import net.tunamods.customglint.module.compat.iceandfire.IceAndFireGlint;
import com.llamalad7.mixinextras.sugar.Local;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * Standalone-only compat for Ice &amp; Fire Community Edition dragon (barding) armor.
 *
 * <p><b>CE difference from original IaF.</b> The original {@code LayerDragonArmor} composed ONE
 * layered texture for the whole dragon and rendered the model once via
 * {@code RenderType.entityTranslucent(layeredTex)}. CE's {@code DragonArmorFeatureRenderer} instead
 * loops the equipment slots and renders the dragon model once PER PART (head / neck / body / tail),
 * each with its own {@code textures/entity/dragon_armor/armor_<part>_<material>.png} via
 * {@code entityCutoutNoCull}. The old single mask+glint pass at RETURN masked the whole model with
 * only the LAST captured texture (the tail), which the model's UVs sample broadly → the glint and
 * outline bled over the entire dragon.
 *
 * <p><b>Fix.</b> We {@link WrapOperation} each part's {@code EntityModel.renderToBuffer} call and draw the
 * base part with armorCutoutNoCull at THAT part's texture ({@code CG_TEX}, side-channelled from the
 * {@code entityCutoutNoCull} wrap that fires immediately before each part draw). The body shares the dragon
 * model, so an EQUAL-depth body glint would cover every face; instead the armor glint uses
 * {@link CustomGlintRenderer#forArmorGlint}, EQUAL depth against those armorCutoutNoCull bases (no stencil),
 * written once per dragon in the first part's walk. The glow outline is teed here per part against the part's
 * texture: CE's DragonArmorFeatureRenderer renders outside any vanilla layer, so the generic in-phase tee never
 * reaches it and we capture the silhouette explicitly.
 *
 * <p>Source-of-glint resolution: HEAD &gt; CHEST &gt; LEGS &gt; FEET; first stack with a custom glint
 * wins, resolved once at HEAD for the whole dragon.
 */
@Pseudo
@Mixin(targets = "com.iafenvoy.iceandfire.render.entity.feature.DragonArmorFeatureRenderer", remap = false)
public class LayerDragonArmorMixin {

    private static final ThreadLocal<ResourceLocation> CG_TEX = new ThreadLocal<>();
    private static final ThreadLocal<CustomGlint.Data> CG_GLINT = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> CG_GLINT_DRAWN = new ThreadLocal<>(); // the in-phase glint is drawn for this dragon
    private static final ThreadLocal<LivingEntity> CG_ENTITY = new ThreadLocal<>();
    private static final ThreadLocal<Integer> CG_GLOW = new ThreadLocal<>(); // null = no glow; else ARGB
    // this dragon's silhouette, recorded in its first glowing part's walk (a frame capture, valid to frame end)
    private static final ThreadLocal<EntityGlintRender.CapturingModelConsumer> CG_CAPTURE = new ThreadLocal<>();
    // the textures of the parts drawn since, each a job of that silhouette at the layer's RETURN
    private static final ThreadLocal<List<ResourceLocation>> CG_GLOW_TEX = ThreadLocal.withInitial(ArrayList::new);
    private static final EquipmentSlot[] CG_SLOTS = {
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
    };

    @WrapOperation(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILcom/iafenvoy/iceandfire/entity/DragonBaseEntity;FFFFFF)V",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/client/renderer/RenderType;entityCutoutNoCull(Lnet/minecraft/resources/ResourceLocation;)Lnet/minecraft/client/renderer/RenderType;"),
            require = 0)
    private RenderType cg_capTex_named(ResourceLocation loc, Operation<RenderType> original) {
        CG_TEX.set(loc);
        return RenderType.armorCutoutNoCull(loc);
    }

    // CE's part buffer comes from the unwrapped source, as on 1.20.1. Through the wrapper, every part's getBuffer
    // fanned the dragon's body glint out (5 entity.glint a dragon, layer buffers taken and left empty) for a consumer
    // nothing draws the body glint into.
    @WrapOperation(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILcom/iafenvoy/iceandfire/entity/DragonBaseEntity;FFFFFF)V",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/client/renderer/MultiBufferSource;getBuffer(Lnet/minecraft/client/renderer/RenderType;)Lcom/mojang/blaze3d/vertex/VertexConsumer;"),
            require = 0)
    private VertexConsumer cg_unwrapBase(MultiBufferSource buf, RenderType rt, Operation<VertexConsumer> original) {
        return original.call(EntityGlintRender.unwrap(buf), rt);
    }

    @Inject(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILcom/iafenvoy/iceandfire/entity/DragonBaseEntity;FFFFFF)V",
            at = @At("HEAD"), require = 0)
    private void cg_head(PoseStack pose, MultiBufferSource buffer, int light,
            @Coerce LivingEntity entity, float a, float b, float c, float d, float e, float f, CallbackInfo ci) {
        CG_GLINT.set(null);
        CG_GLINT_DRAWN.set(null);
        CG_ENTITY.set(null);
        CG_GLOW.set(null);
        CG_CAPTURE.set(null);
        CG_GLOW_TEX.get().clear();
        if (CustomGlintRenderer.IN_OUTLINE.get() || CustomGlintRenderer.isInShadowPass()) return;
        CG_ENTITY.set(entity);
        for (EquipmentSlot s : CG_SLOTS) {
            ItemStack stack = entity.getItemBySlot(s);
            if (CG_GLINT.get() == null) {
                CustomGlint.Data dat = CustomGlint.readForRender(stack);
                if (dat != null) CG_GLINT.set(dat);
            }
            if (CG_GLOW.get() == null && CustomGlint.hasGlowEffect(stack)) {
                CG_GLOW.set(CustomGlintRenderer.resolveGlowColor(stack));
            }
        }
    }

    @WrapOperation(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILcom/iafenvoy/iceandfire/entity/DragonBaseEntity;FFFFFF)V",
            at = @At(value = "INVOKE",
                     target = "Lnet/minecraft/client/model/EntityModel;renderToBuffer(Lcom/mojang/blaze3d/vertex/PoseStack;Lcom/mojang/blaze3d/vertex/VertexConsumer;III)V"),
            require = 0)
    private void cg_drawPart(EntityModel<?> model, PoseStack pose, VertexConsumer consumer, int light, int overlay, int color,
            Operation<Void> original, @Local(argsOnly = true) MultiBufferSource buffer) {
        // Unwrapped, to flush our glint RTs through the real BufferSource.
        MultiBufferSource flush = EntityGlintRender.unwrap(buffer);
        ResourceLocation tex = CG_TEX.get();   // this part's armor texture (set by the wrap above)

        // The base armor part is already armorCutoutNoCull on the unwrapped buffer (the two wraps above), for two
        // reasons, both tied to the dragon being glinted:
        //   (1) The wrapper auto-glints entity_* RTs, so the entityCutoutNoCull consumer CE asked for
        //       carried the dragon's BODY glint, so drawing the armor through it stamped the
        //       body glint onto the armor.
        //   (2) The dragon armor reuses the dragon's OWN model/geometry, so armor and body sit at the
        //       SAME depth; the body glint (EQUAL depth) then draws over the armor wherever the body
        //       texture is opaque under it (head/chest, not tail). armorCutoutNoCull's polygon offset
        //       nudges the armor in front of the body so the body glint is depth-occluded there.
        // The matching glint below uses forArmorGlint (EQUAL + the same offset, masked by the armor
        // texture's own alpha cutout) instead of the stencil mask. Non-glinted dragons: flush ==
        // buffer and the offset is sub-pixel, so this is visually identical to before.
        VertexConsumer base = consumer;

        // Glow outline: tee THIS part's base draw so the silhouette is captured in the SAME model walk that
        // draws it (alpha-discard against the part's own texture → only this part's texels). Keyed CAT_ARMOR
        // + the dragon's id so every part + the dragon body compose as ONE ring. CE's DragonArmorFeatureRenderer
        // renders outside any vanilla layer, so the generic tee never reaches it. The tee (not a second
        // renderToBuffer) is required: IaF dragon models re-evaluate their animation during the draw walk, so a
        // separate re-render lands on a slightly different pose and the ring lags the body's animation.
        //
        // Recorded once per dragon, in the first part's walk. CE's renderer loops the four slots and draws the parent
        // TabulaModel for each with only the texture changed, and the walk (BasicEntityModel.renderToBuffer ->
        // AdvancedModelBox.render) reads the pose set before the layer, so every part walk is the same geometry. The
        // capture is queued against every part's texture at the layer's RETURN, where queueModelOutlines drops the
        // primitives each texture leaves transparent (each part texture is about 1% opaque).
        Integer glowColor = CG_GLOW.get();
        LivingEntity glowEnt = CG_ENTITY.get();
        boolean glowHere = tex != null && glowColor != null && glowEnt != null && !CustomGlintRenderer.IN_OUTLINE.get();
        EntityGlintRender.CapturingModelConsumer recording = glowHere && CG_CAPTURE.get() == null
                ? EntityGlintRender.frameCapture() : null;
        if (glowHere) CG_GLOW_TEX.get().add(tex);
        // The glint rides the first part's base walk, once per dragon. forArmorGlint masks by EQUAL depth against the
        // armorCutoutNoCull bases: each base alpha-discards to its opaque armor texels at the armor's offset depth, and
        // the glint batches flush after every part's base, so one walk over the whole model lands on every part's
        // armor and stays in front of the body glint. A glint walk per part (each CE part is the whole dragon model)
        // drew the armor glint four times over, additively, and cost four model walks. Routed through the unwrapped
        // `flush` so the wrapper can't re-fan it. Under a pack a chromatic layer is still captured per part: that
        // overlay masks by the part's texture, not depth.
        CustomGlint.Data glint = CG_GLINT.get();
        LivingEntity ent = CG_ENTITY.get();
        boolean glintHere = tex != null && glint != null && ent != null && !CustomGlintRenderer.IN_OUTLINE.get();
        VertexConsumer draw = base;
        long started = glintHere ? GlintProfiler.begin() : 0L;
        if (glintHere) {
            boolean inPhase = !Boolean.TRUE.equals(CG_GLINT_DRAWN.get());
            List<VertexConsumer> list = new ArrayList<>();
            list.add(base);
            IceAndFireGlint.armorGlintLayers(list, ent, model, tex, pose, flush, light, glint, inPhase);
            CG_GLINT_DRAWN.set(Boolean.TRUE);
            VertexConsumer combined = CustomGlintRenderer.combine(list);
            if (combined != null) draw = combined;
        }
        try {
            if (recording != null) {
                recording.delegate = draw;
                try {
                    original.call(model, pose, recording, light, overlay, color);
                } finally {
                    recording.delegate = null;
                }
                CG_CAPTURE.set(recording);
            } else {
                original.call(model, pose, draw, light, overlay, color);
            }
        } finally {
            // The section now covers the base walk the glint rides; 1.20.1's covered a separate glint walk.
            if (glintHere) GlintProfiler.end(GlintProfiler.Stat.COMPAT_ICEANDFIRE, started);
        }
    }

    @Inject(method = "render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILcom/iafenvoy/iceandfire/entity/DragonBaseEntity;FFFFFF)V",
            at = @At("RETURN"), require = 0)
    private void cg_clear(PoseStack pose, MultiBufferSource buffer, int light,
            @Coerce LivingEntity entity, float a, float b, float c, float d, float e, float f, CallbackInfo ci) {
        EntityGlintRender.CapturingModelConsumer recorded = CG_CAPTURE.get();
        Integer glowColor = CG_GLOW.get();
        LivingEntity glowEnt = CG_ENTITY.get();
        List<ResourceLocation> parts = CG_GLOW_TEX.get();
        if (recorded != null && glowColor != null && glowEnt != null) {
            GlowOutlineRenderer.queueModelOutlines(recorded.data, recorded.count, parts, glowColor,
                    GlowOutlineRenderer.glowKeyFor(glowEnt, GlowOutlineRenderer.CAT_ARMOR),
                    GlowOutlineRenderer.CAT_ARMOR, 0);
        }
        parts.clear();
        CG_TEX.set(null);
        CG_GLINT.set(null);
        CG_GLINT_DRAWN.set(null);
        CG_ENTITY.set(null);
        CG_GLOW.set(null);
        CG_CAPTURE.set(null);
    }
}
