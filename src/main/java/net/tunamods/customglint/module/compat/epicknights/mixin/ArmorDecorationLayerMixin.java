package net.tunamods.customglint.module.compat.epicknights.mixin;

import com.google.common.collect.MapMaker;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.module.compat.epicknights.EpicKnightsDecorations;
import net.tunamods.customglint.module.compat.epicknights.EpicKnightsGlintRT;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Standalone-only compat: Epic Knights renders armor attachments (plumes, surcoats, crowns)
 * via {@code ArmorDecorationLayer} which calls {@code ItemRenderer.getArmorFoilBuffer} directly,
 * so {@code HumanoidArmorLayerMixin} never fires for them. The base armor already has glint
 * applied by the core mixin; this fills in each decoration piece.
 *
 * Captures the ItemStack on the slot in {@code renderPiece} via ThreadLocal so the per-decoration
 * {@code renderDecoration} call can look up its glint data without referencing EK's internal
 * {@code ArmorDecorationItem.DecorationInfo} type (not on our compile classpath).
 *
 * Uses {@code EpicKnightsGlintRT#applyDecorationGlint} rather than {@code CustomGlintRenderer.forArmorGlint}: a
 * plain EQUAL armor glint leaves the decoration glint invisible (EK's decoration pass writes depth that doesn't
 * match), and an unmasked LEQUAL bleeds through the decoration's transparent texels. applyDecorationGlint clips
 * the glint to the decoration's opaque texels instead: per-fragment off pack, through the post-Iris overlay under
 * a shader pack.
 */
@Pseudo
@Mixin(targets = "com.magistuarmory.client.render.entity.layer.ArmorDecorationLayer", remap = false)
public abstract class ArmorDecorationLayerMixin {

    @Shadow(remap = false)
    public abstract ResourceLocation getTexture(ResourceLocation location);

    private static final ThreadLocal<ItemStack> CG_STACK = new ThreadLocal<>();
    private static final ThreadLocal<LivingEntity> CG_ENTITY = new ThreadLocal<>();

    private static final ThreadLocal<ModelPart[]> CG_LAST_PARTS = new ThreadLocal<>();

    // Render thread only, filled at renderPiece HEAD and cleared at RETURN.
    private static final List<ResourceLocation> CG_OWN_TEXTURES = new ArrayList<>();
    private static final List<ItemStack> CG_OWN_STACKS = new ArrayList<>();

    // A stand-in per stored glint tag, weak on the tag (it lives in the armor's component), so a piece's
    // decorations aren't re-read every frame. Identity keys: a changed component is a new compound.
    private static final Map<CompoundTag, ItemStack> CG_STAND_INS = new MapMaker().weakKeys().makeMap();
    private static final Map<String, ResourceLocation> CG_TEXTURES = new HashMap<>();

    @Inject(method = "renderPiece(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/entity/EquipmentSlot;I)V",
            at = @At("HEAD"), require = 0)
    private void cg_capStack(PoseStack pose, MultiBufferSource buf, LivingEntity entity,
            EquipmentSlot slot, int light, CallbackInfo ci) {
        ItemStack stack = entity.getItemBySlot(slot);
        CG_STACK.set(stack);
        CG_ENTITY.set(entity);
        CG_LAST_PARTS.set(null);
        CG_OWN_TEXTURES.clear();
        CG_OWN_STACKS.clear();
        ListTag stored = EpicKnightsDecorations.stored(stack);
        if (stored == null) return;
        for (int i = 0; i < stored.size(); i++) {
            CompoundTag entry = stored.getCompound(i);
            if (!entry.contains(EpicKnightsDecorations.GLINT_KEY, Tag.TAG_COMPOUND)) continue;
            ResourceLocation texture = cg_texture(entry.getString(EpicKnightsDecorations.NAME_KEY));
            if (texture == null) continue;
            CompoundTag glint = entry.getCompound(EpicKnightsDecorations.GLINT_KEY);
            ItemStack standIn = CG_STAND_INS.get(glint);
            if (standIn == null) {
                standIn = new ItemStack(Items.PAPER);
                CustomGlint.writeItemTag(standIn, glint);
                CG_STAND_INS.put(glint, standIn);
            }
            CG_OWN_TEXTURES.add(texture);
            CG_OWN_STACKS.add(standIn);
        }
    }

    // As Epic Knights' DecorationInfo.location() resolves it (a minecraft-namespace name means its own namespace),
    // through the layer's getTexture.
    @Nullable
    private ResourceLocation cg_texture(String name) {
        ResourceLocation texture = CG_TEXTURES.get(name);
        if (texture != null) return texture;
        ResourceLocation id = ResourceLocation.tryParse(name);
        if (id == null) return null;
        String namespace = id.getNamespace().equals("minecraft") ? "magistuarmory" : id.getNamespace();
        texture = getTexture(ResourceLocation.fromNamespaceAndPath(namespace, id.getPath()));
        if (texture != null) CG_TEXTURES.put(name, texture);
        return texture;
    }

    @Inject(method = "renderPiece(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/entity/EquipmentSlot;I)V",
            at = @At("RETURN"), require = 0)
    private void cg_clearStack(PoseStack pose, MultiBufferSource buf, LivingEntity entity,
            EquipmentSlot slot, int light, CallbackInfo ci) {
        // Set to null, not removed: a set after a remove makes a new thread-local entry, every piece every frame.
        CG_STACK.set(null);
        CG_ENTITY.set(null);
        CG_LAST_PARTS.set(null);
        CG_OWN_TEXTURES.clear();
        CG_OWN_STACKS.clear();
    }

    /**
     * Dyeable decorations (e.g. ceremonial helm's default big_plume) trigger TWO renderDecoration
     * calls per iteration: a colored base (the IIIZ int-color overload) + an overlay (the IIZ
     * no-color overload, which delegates to IIIZ). Both bottom out in the IIIZ draw and fire our
     * RETURN inject. applyDecorationGlint already unions the base + sibling overlay, so letting the second call
     * fire too would draw the same glint again and double-brighten it. Skip when the same parts array fires twice
     * back-to-back.
     *
     * 1.21 note: EK's renderDecoration lost its old (float r, g, b) tint overload; color is now a
     * single packed int, matching the vanilla renderToBuffer change. Inject the IIIZ overload (the
     * one that actually draws via getArmorFoilBuffer); the IIZ overload delegates into it. The old
     * FFFZ descriptor matched nothing and silently no-opped, so decorations got no glint/glow.
     */
    @Inject(method = "renderDecoration(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;IIIZ[Lnet/minecraft/client/model/geom/ModelPart;Lnet/minecraft/resources/ResourceLocation;)V",
            at = @At("RETURN"), require = 0)
    private void cg_applyGlint(PoseStack pose, MultiBufferSource buffer, int light, int overlay,
            int color, boolean hasFoil, ModelPart[] parts, ResourceLocation texture,
            CallbackInfo ci) {
        if (CG_LAST_PARTS.get() == parts) return;
        CG_LAST_PARTS.set(parts);
        ItemStack armor = CG_STACK.get();
        if (armor == null || armor.isEmpty()) return;
        ItemStack own = null;
        for (int i = 0; i < CG_OWN_TEXTURES.size(); i++) {
            if (CG_OWN_TEXTURES.get(i).equals(texture)) { own = CG_OWN_STACKS.get(i); break; }
        }
        CustomGlint.Data glint = own != null ? CustomGlint.readForRender(own) : null;
        if (glint == null) glint = CustomGlint.readForRender(armor); // a glow-only decoration keeps the armor's glint
        ItemStack glowSource = own != null && CustomGlint.hasGlowEffect(own) ? own
                : CustomGlint.hasGlowEffect(armor) ? armor : null;
        if (glint == null && glowSource == null) return;
        long started = GlintProfiler.begin();
        try {
            // Capture the glow-outline silhouette for the decoration (no generic tee reaches EK's
            // ModelPart-based draw); runs for a glow-only decoration too, not just glinted ones.
            LivingEntity entity = CG_ENTITY.get();
            if (glowSource != null && entity != null) {
                EpicKnightsGlintRT.captureDecorationOutline(entity, pose, light, parts, texture,
                        CustomGlintRenderer.resolveGlowColor(glowSource));
            }
            if (glint != null) {
                EpicKnightsGlintRT.applyDecorationGlint(entity, pose, buffer, light, overlay, parts, texture, glint);
            }
        } finally {
            GlintProfiler.end(GlintProfiler.Stat.COMPAT_EPICKNIGHTS, started);
        }
    }
}
