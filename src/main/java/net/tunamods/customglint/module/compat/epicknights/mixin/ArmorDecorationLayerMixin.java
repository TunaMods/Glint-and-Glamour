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
 * ArmorDecorationLayer draws plumes, surcoats and crowns through getArmorFoilBuffer directly, so
 * HumanoidArmorLayerMixin never sees them. The slot's stack is captured at renderPiece HEAD so renderDecoration can
 * find its glint without EK's DecorationInfo type. The drawing is EpicKnightsGlintRT.applyDecorationGlint's.
 */
@Pseudo
@Mixin(targets = "com.magistuarmory.client.render.entity.layer.ArmorDecorationLayer", remap = false)
public abstract class ArmorDecorationLayerMixin {

    @Shadow(remap = false)
    public abstract ResourceLocation getTexture(ResourceLocation location);

    // Plain fields: all of these are set and read on the render thread, between renderPiece HEAD and RETURN.
    private static ItemStack cg_stack;

    // The piece's decorations that carry a glint of their own (see ArmorDecorationGlintMixin): the texture each
    // one draws with, and a stand-in stack holding its glint. A decoration without one takes the armor's.
    private static final List<ResourceLocation> cg_ownTextures = new ArrayList<>();
    private static final List<ItemStack> cg_ownStacks = new ArrayList<>();

    // A stand-in per stored glint tag, weak on the tag (it lives in the armor's NBT), so a piece's decorations
    // aren't re-read every frame. Identity keys: a changed armor tag is a new compound.
    private static final Map<CompoundTag, ItemStack> CG_STAND_INS = new MapMaker().weakKeys().makeMap();
    // The texture per stored decoration name, a fixed set.
    private static final Map<String, ResourceLocation> CG_TEXTURES = new HashMap<>();

    private static LivingEntity cg_entity;

    // Dyeable decorations (the ceremonial helm's default big_plume) call renderDecoration twice per iteration: the
    // base texture (FFFZ), then the overlay (IIZ, which delegates to FFFZ). The second call's stencil pre-pass
    // clears the buffer and writes against the mostly transparent overlay, clobbering the glint just drawn on the
    // base, so the same parts array twice in a row is skipped.
    private static ModelPart[] cg_lastParts;

    @Inject(method = "renderPiece(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/entity/EquipmentSlot;I)V",
            at = @At("HEAD"), require = 0)
    private void cg_capStack(PoseStack pose, MultiBufferSource buf, LivingEntity entity,
            EquipmentSlot slot, int light, CallbackInfo ci) {
        ItemStack stack = entity.getItemBySlot(slot);
        cg_stack = stack;
        cg_entity = entity;
        cg_lastParts = null;
        cg_ownTextures.clear();
        cg_ownStacks.clear();
        CompoundTag decorations = stack.getTagElement(EpicKnightsDecorations.DECORATION_TAG);
        if (decorations == null) return;
        ListTag stored = decorations.getList(EpicKnightsDecorations.ITEMS_KEY, Tag.TAG_COMPOUND);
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
            cg_ownTextures.add(texture);
            cg_ownStacks.add(standIn);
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
        texture = getTexture(new ResourceLocation(namespace, id.getPath()));
        if (texture != null) CG_TEXTURES.put(name, texture);
        return texture;
    }

    @Inject(method = "renderPiece(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/entity/EquipmentSlot;I)V",
            at = @At("RETURN"), require = 0)
    private void cg_clearStack(PoseStack pose, MultiBufferSource buf, LivingEntity entity,
            EquipmentSlot slot, int light, CallbackInfo ci) {
        cg_stack = null;
        cg_entity = null;
        cg_lastParts = null;
        cg_ownTextures.clear();
        cg_ownStacks.clear();
    }

    @Inject(method = "renderDecoration(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;IIFFFZ[Lnet/minecraft/client/model/geom/ModelPart;Lnet/minecraft/resources/ResourceLocation;)V",
            at = @At("RETURN"), require = 0)
    private void cg_applyGlint(PoseStack pose, MultiBufferSource buffer, int light, int overlay,
            float r, float g, float b, boolean hasFoil, ModelPart[] parts, ResourceLocation texture,
            CallbackInfo ci) {
        if (cg_lastParts == parts) return;
        cg_lastParts = parts;
        ItemStack armor = cg_stack;
        if (armor == null || armor.isEmpty()) return;
        // This decoration's own glint when it was glinted before it was attached, else the armor's.
        ItemStack own = null;
        for (int i = 0; i < cg_ownTextures.size(); i++) {
            if (cg_ownTextures.get(i).equals(texture)) { own = cg_ownStacks.get(i); break; }
        }
        CustomGlint.Data glint = own != null ? CustomGlint.readCached(own) : null;
        if (glint == null) glint = CustomGlint.readCached(armor); // a glow-only decoration keeps the armor's glint
        ItemStack glowSource = own != null && CustomGlint.isGlowing(own) ? own
                : CustomGlint.isGlowing(armor) ? armor : null;
        if (glint == null && glowSource == null) return;
        if (glint != null) {
            EpicKnightsGlintRT.applyDecorationGlint(pose, buffer, light, overlay, parts, texture, glint);
        }
        // Keyed on the wearer, as the base armor is, so the decoration joins the one ring.
        if (glowSource != null) {
            LivingEntity entity = cg_entity;
            if (entity != null) {
                EpicKnightsGlintRT.captureDecorationOutline(entity, pose, parts, texture, light, glowSource);
            }
        }
    }
}
