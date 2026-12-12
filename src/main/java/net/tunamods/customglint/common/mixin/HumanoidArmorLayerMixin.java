package net.tunamods.customglint.common.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.HumanoidModel;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.Sheets;
import net.minecraft.client.renderer.entity.layers.HumanoidArmorLayer;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.armortrim.ArmorTrim;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.common.extensions.IForgeItem;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

@Mixin(HumanoidArmorLayer.class)
public class HumanoidArmorLayerMixin {

    @Inject(method = "m_117118_", at = @At("HEAD"), require = 0)
    private void cg_pieceStart_srg(PoseStack pPoseStack, MultiBufferSource pBuffer,
            LivingEntity pLivingEntity, EquipmentSlot pSlot, int pPackedLight,
            HumanoidModel pModel, CallbackInfo ci) {
        GlintProfiler.enter(GlintProfiler.Stat.ARMOR_PIECE);
    }

    @Inject(
        method = "renderArmorPiece(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/entity/EquipmentSlot;ILnet/minecraft/client/model/HumanoidModel;)V",
        at = @At("HEAD"), require = 0, remap = false
    )
    private void cg_pieceStart_named(PoseStack pPoseStack, MultiBufferSource pBuffer,
            LivingEntity pLivingEntity, EquipmentSlot pSlot, int pPackedLight,
            HumanoidModel pModel, CallbackInfo ci) {
        GlintProfiler.enter(GlintProfiler.Stat.ARMOR_PIECE);
    }

    @Inject(method = "m_117118_", at = @At("RETURN"), require = 0)
    private void cg_armorGlint_srg(PoseStack pPoseStack, MultiBufferSource pBuffer,
            LivingEntity pLivingEntity, EquipmentSlot pSlot, int pPackedLight,
            HumanoidModel pModel, CallbackInfo ci) {
        applyArmorGlint((HumanoidArmorLayer<?, ?, ?>) (Object) this,
                pPoseStack, pBuffer, pLivingEntity, pSlot, pPackedLight, pModel);
        GlintProfiler.exit(GlintProfiler.Stat.ARMOR_PIECE);
    }

    @Inject(
        method = "renderArmorPiece(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/entity/EquipmentSlot;ILnet/minecraft/client/model/HumanoidModel;)V",
        at = @At("RETURN"), require = 0, remap = false
    )
    private void cg_armorGlint_named(PoseStack pPoseStack, MultiBufferSource pBuffer,
            LivingEntity pLivingEntity, EquipmentSlot pSlot, int pPackedLight,
            HumanoidModel pModel, CallbackInfo ci) {
        applyArmorGlint((HumanoidArmorLayer<?, ?, ?>) (Object) this,
                pPoseStack, pBuffer, pLivingEntity, pSlot, pPackedLight, pModel);
        GlintProfiler.exit(GlintProfiler.Stat.ARMOR_PIECE);
    }

    private static void applyArmorGlint(HumanoidArmorLayer<?, ?, ?> layer,
            PoseStack poseStack, MultiBufferSource buffer,
            LivingEntity entity, EquipmentSlot slot, int packedLight, HumanoidModel model) {
        ItemStack stack = entity.getItemBySlot(slot);
        if (stack.isEmpty() || !(stack.getItem() instanceof ArmorItem armor)) return;
        // Vanilla draws nothing for a piece outside its own slot (a chestplate /item-replaced onto the head), so
        // there is no armor for a glint, trim cover or glow ring to sit on.
        if (armor.getEquipmentSlot() != slot) return;
        if (CustomGlintRenderer.isInShadowPass()) return;
        // A piece another mod draws: its tee glints and rings it inside that draw, in the world and on figures.
        if (CustomGlintRenderer.armorGlintedElsewhere(stack)) return;
        CustomGlint.Data glint = CustomGlint.readCached(stack);
        CustomGlint.Data trimGlint = CustomGlint.readTrimCached(stack);
        boolean glowing = CustomGlint.isGlowing(stack);
        if (glint == null && trimGlint == null && !glowing) return;
        long started = GlintProfiler.begin();

        Model rendererModel = ForgeHooksClient.getArmorModel(entity, stack, slot, model);
        // A modded IClientItemExtensions.getArmorModel override can return null.
        if (rendererModel == null) rendererModel = model;

        // A trim with a glint of its own keeps the piece's glint off it: the trim is drawn again over that glint
        // (forTrimCover), and the trim glint goes on the cover alone. A trim without one takes the piece's glint
        // like the rest of the piece, as it does on the item.
        TextureAtlasSprite trimSprite = trimGlint != null ? trimSprite(entity, stack, armor, slot) : null;
        // Through the entity glint wrapper, so a wearer with a glint of its own still gets the flushes below. Our
        // types and the trims sheet pass that wrapper straight through to this source. The shader mod's batching
        // source ignores these flushes and orders by bucket instead: glint, then cover, then trim glint (see
        // CustomGlintRenderer.forTrimCover).
        //
        // In the level pass's main source the batch end already orders a trimmed piece's draws: a request for another
        // type ends the shared armor batch at once (vanilla), or the batch end draws every non-fixed layer first
        // (ImmediatelyFast's), and fixed buffers go in insertion order, where the cover (permanent, made before any
        // trim glint type) comes before every trim glint type. The rest is depth: the cover is lifted, so the piece
        // glint's EQUAL test fails on it whichever goes first, and vanilla's trim (decal or not) can't land over it.
        // Flushed per piece, with no shader mod every trimmed piece cost up to six draw calls of its own (on 1.21.1,
        // 24 trimmed, glinted mobs spent 1.6-2.4 ms in armor.glint against 0.2-0.3 with Iris installed). Any other
        // case keeps them: another source, a GUI figure, the hand pass, and the camera entity, which First Person
        // Model draws outside the entity loop.
        Minecraft mc = Minecraft.getInstance();
        MultiBufferSource.BufferSource source = EntityGlintRender.batchedSource(buffer);
        MultiBufferSource.BufferSource batched = source != null && !(CustomGlintRenderer.isRenderingWorld()
                && !GlowOutlineRenderer.isFpHand() && entity != mc.getCameraEntity()
                && source == mc.renderBuffers().bufferSource()) ? source : null;
        if (glint != null) {
            EntityGlintRender.renderGlint(rendererModel, poseStack, packedLight, buffer, glint, CustomGlintRenderer.ARMOR);
            // This glint waits in fixed buffers until the entity batch ends; it has to be down before the cover.
            if (trimSprite != null) CustomGlintRenderer.endGlintBatches(batched);
        }
        if (trimSprite != null) {
            RenderType cover = CustomGlintRenderer.forTrimCover();
            // Vanilla's trim waits in its fixed buffer too; the cover has to land over it, not under it.
            if (batched != null) batched.endBatch(Sheets.armorTrimsSheet());
            rendererModel.renderToBuffer(poseStack, trimSprite.wrap(buffer.getBuffer(cover)), packedLight,
                    OverlayTexture.NO_OVERLAY, 1.0f, 1.0f, 1.0f, 1.0f);
            if (batched != null) batched.endBatch(cover);
            EntityGlintRender.renderGlint(rendererModel, poseStack, packedLight, buffer, trimGlint, CustomGlintRenderer.TRIM);
            // Drawn now, under the same state as the cover its EQUAL test matches. First Person Model draws the
            // local player outside the entity loop (at a checkPoseStack call in renderLevel), and a trim glint
            // left for the batch flush never showed on that player.
            CustomGlintRenderer.endGlintBatches(batched);
        }

        // Keyed on the wearer, so the body and every armor piece form one ring.
        if (glowing) {
            ResourceLocation tex = armorTexture(layer, entity, stack, armor, slot);
            if (tex != null) {
                EntityGlintRender.captureModelSilhouette(entity, rendererModel, tex, poseStack, packedLight,
                        CustomGlintRenderer.resolveGlowColor(stack), GlowOutlineRenderer.CAT_ARMOR);
            }
        }
        GlintProfiler.end(GlintProfiler.Stat.ARMOR_GLINT, started);
    }

    // Forge's getArmorResource builds the texture path with String.format on every call: 21 of 124 render-thread
    // samples under the armor glint of glowing pieces (JFR, 2026-12-10). The path is the material's name and the
    // layer number unless the item overrides IForgeItem.getArmorTexture or the layer is a subclass with its own
    // getArmorResource, so for the rest it is kept per item: outer, then inner. Render thread only.
    private static final Map<ArmorItem, ResourceLocation[]> ARMOR_TEXTURES = new IdentityHashMap<>();
    private static final ClassValue<Boolean> OWN_ARMOR_TEXTURE = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("getArmorTexture", ItemStack.class, Entity.class, EquipmentSlot.class, String.class)
                        .getDeclaringClass() != IForgeItem.class;
            } catch (NoSuchMethodException | LinkageError e) {
                return true;
            }
        }
    };

    @Nullable
    private static ResourceLocation armorTexture(HumanoidArmorLayer<?, ?, ?> layer, LivingEntity entity, ItemStack stack,
            ArmorItem armor, EquipmentSlot slot) {
        boolean fixed = layer.getClass() == HumanoidArmorLayer.class && !OWN_ARMOR_TEXTURE.get(armor.getClass());
        int inner = slot == EquipmentSlot.LEGS ? 1 : 0;
        ResourceLocation[] known = fixed ? ARMOR_TEXTURES.get(armor) : null;
        if (known != null && known[inner] != null) return known[inner];
        ResourceLocation tex;
        try {
            tex = layer.getArmorResource(entity, stack, slot, null);
        } catch (Throwable ignored) {
            // A non-standard layer or a renamed Forge hook skips the glow outline rather than crash.
            return null;
        }
        if (fixed && tex != null) {
            if (known == null) ARMOR_TEXTURES.put(armor, known = new ResourceLocation[2]);
            known[inner] = tex;
        }
        return tex;
    }

    // The sprite vanilla's renderTrim draws this piece's trim with, or null when it has no trim. Leggings use
    // the inner texture, as in HumanoidArmorLayer.usesInnerModel. A missing sprite is fully opaque and would
    // mask the whole piece, so it counts as no trim.
    @Nullable
    private static TextureAtlasSprite trimSprite(LivingEntity entity, ItemStack stack, ArmorItem armor, EquipmentSlot slot) {
        ArmorTrim trim = cachedTrim(entity.level().registryAccess(), stack);
        if (trim == null) return null;
        ResourceLocation tex = slot == EquipmentSlot.LEGS ? trim.innerTexture(armor.getMaterial()) : trim.outerTexture(armor.getMaterial());
        TextureAtlasSprite sprite = Minecraft.getInstance().getModelManager().getAtlas(Sheets.ARMOR_TRIMS_SHEET).getSprite(tex);
        return MissingTextureAtlasSprite.getLocation().equals(sprite.contents().name()) ? null : sprite;
    }

    // ArmorTrim.getTrim runs the codec over the Trim tag on every call and builds a new ArmorTrim, whose
    // Util.memoize texture maps then start empty, so the texture name was concatenated again too: about 4 KB a
    // piece a frame. Parsed once per tag value instead (CompoundTag compares by content, so an edited trim misses),
    // and the ArmorTrim kept, so its memoized texture names last. Holders belong to one registry access, so a new
    // one (another world or server) empties it. Render thread only.
    private static final Map<CompoundTag, ArmorTrim> TRIMS = new WeakHashMap<>();
    private static final Set<CompoundTag> UNPARSEABLE = Collections.newSetFromMap(new WeakHashMap<>());
    @Nullable private static RegistryAccess trimsAccess;

    @Nullable
    private static ArmorTrim cachedTrim(RegistryAccess access, ItemStack stack) {
        if (!stack.is(ItemTags.TRIMMABLE_ARMOR) || !(stack.getTag() != null
                && stack.getTag().get(ArmorTrim.TAG_TRIM_ID) instanceof CompoundTag tag)) return null;
        if (access != trimsAccess) {
            TRIMS.clear();
            UNPARSEABLE.clear();
            trimsAccess = access;
        }
        ArmorTrim trim = TRIMS.get(tag);
        if (trim != null || UNPARSEABLE.contains(tag)) return trim;
        trim = ArmorTrim.getTrim(access, stack).orElse(null);
        if (trim == null) UNPARSEABLE.add(tag);
        else TRIMS.put(tag, trim);
        return trim;
    }
}
