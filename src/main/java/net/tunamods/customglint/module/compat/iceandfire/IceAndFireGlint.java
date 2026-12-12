package net.tunamods.customglint.module.compat.iceandfire;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;
import net.tunamods.customglint.common.client.OpaqueQuadFilter;

import javax.annotation.Nullable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Client glue the Ice and Fire mixins share: the dragon, hippogryph and hippocampus armor glint, the glint on the
 * gauntlet and troll weapons, and the reflective reads that keep it free of an Ice and Fire dependency.
 */
public final class IceAndFireGlint {
    private IceAndFireGlint() {}

    /** A mount's saddle, bridle and chest textures, as its saddle layer draws them. */
    public record MountTextures(ResourceLocation saddle, ResourceLocation bridle, ResourceLocation chest) {}

    /** The armor glint over a part already drawn with armorCutoutNoCull at {@code tex}, through {@code flush}
     *  (the unwrapped buffer, so the entity wrapper can't re-fan the body glint onto it). */
    private static void armorGlint(LivingEntity entity, EntityModel<?> model, ResourceLocation tex, PoseStack pose,
                                   MultiBufferSource flush, int light, CustomGlint.Data glint) {
        List<VertexConsumer> list = new ArrayList<>();
        armorGlintLayers(list, entity, model, tex, pose, flush, light, glint, true);
        VertexConsumer combined = CustomGlintRenderer.combine(list);
        if (combined == null) return;
        model.renderToBuffer(pose, CustomGlintRenderer.forVertexWrites(combined), light, OverlayTexture.NO_OVERLAY,
                0xFFFFFFFF);
    }

    /** Adds the armor glint's layer buffers to {@code out}, for a walk that draws them (combine the list). With
     *  {@code inPhase} false only the pack's chromatic capture runs, which masks by {@code tex} and so is per texture;
     *  the in-phase layers are masked by depth alone. */
    public static void armorGlintLayers(List<VertexConsumer> out, LivingEntity entity, EntityModel<?> model,
                                        ResourceLocation tex, PoseStack pose, MultiBufferSource flush, int light,
                                        CustomGlint.Data glint, boolean inPhase) {
        CustomGlint.Layer[] layers = glint.layers();
        for (int li = 0; li < layers.length; li++) {
            if (CustomGlint.isChromatic(layers[li])) {
                // Chromatic has no PNG, so forArmorGlint returns null for it. Off-pack, draw the in-phase chromatic
                // RT. Under a pack that program is hijacked, so capture the model and queue the post-Iris chromatic
                // overlay against the armor texture; that drain is queued after the mount body's, so it overwrites
                // the body's chromatic in the armor region instead of the body glint bleeding across the armor.
                if (CustomGlintRenderer.irisOverridesShaders()) {
                    EntityGlintRender.captureChromaticModel(entity, model, tex, pose, light, glint, li);
                } else if (inPhase) {
                    RenderType crt = CustomGlintRenderer.forChromaticArmorGlint(glint, li);
                    if (crt != null) out.add(CustomGlintRenderer.glintBuffer(flush, crt));
                }
                continue;
            }
            if (!inPhase) continue;
            CustomGlintRenderer.fanLayerBuffers(out, flush, glint, li,
                    (l, c, i) -> CustomGlintRenderer.forArmorGlint(glint, l, c, i));
        }
    }

    /**
     * The hippogryph / hippocampus armor's glow ring and glint, at the end of the saddle layer that drew it.
     * {@code armorTex} is null when the mount wears no armor. The layer drew every piece in the type
     * {@link #equipmentType} gave it, which keeps the mount's own glint off them.
     */
    public static void applyMountEquipment(Object layer, LivingEntity entity, @Nullable ResourceLocation armorTex,
                                           PoseStack pose, MultiBufferSource buffer, int light) {
        if (armorTex == null) return;
        ItemStack stack = MountArmorCache.get(entity.getId());
        boolean glow = CustomGlint.hasGlowEffect(stack);
        CustomGlint.Data glint = CustomGlint.readForRender(stack);
        if (glint == null && !glow) return;
        if (CustomGlintRenderer.isInShadowPass()) return;
        long started = GlintProfiler.begin();
        try {
            mountEquipment(layer, entity, armorTex, pose, EntityGlintRender.unwrap(buffer), light, stack, glow, glint);
        } finally {
            GlintProfiler.end(GlintProfiler.Stat.COMPAT_ICEANDFIRE, started);
        }
    }

    private static void mountEquipment(Object layer, LivingEntity entity, ResourceLocation armorTex, PoseStack pose,
                                       MultiBufferSource flush, int light, ItemStack stack, boolean glow,
                                       @Nullable CustomGlint.Data glint) {
        EntityModel<?> model = parentModel(layer);
        if (model == null) return;
        // Glow outline: re-render the parent model traced against the armor texture (alpha-discard → only the
        // armored texels), keyed CAT_ARMOR + the mount's id so it folds into the mount's body ring when both glow.
        // The IaF mount armor doesn't render through any vanilla layer, so the generic in-phase tee never captures
        // it; this is the only capture point for it.
        if (glow) {
            EntityGlintRender.captureModelSilhouette(entity, entity, model, armorTex, pose, light,
                    CustomGlintRenderer.resolveGlowColor(stack), GlowOutlineRenderer.CAT_ARMOR, 0);
        }
        if (glint != null) armorGlint(entity, model, armorTex, pose, flush, light, glint);
    }

    /**
     * The RenderType the saddle layer's own draw of one piece takes, from the layer's getBuffer. Ice and Fire draws
     * every piece at the body's exact depth (saddle and bridle entityNoOutline, chest entityTranslucent, armor
     * entityNoOutline or entityCutout), so the mount's EQUAL body glint passed on all of them and the armor glint on
     * a saddle over the armor. Under a glint the armor takes armorCutoutNoCull, whose offset pulls it in front of the
     * body and is the depth forArmorGlint matches, and the rest forLiftedCutout, a step further; the textures' alpha
     * is cutout, so each looks as the layer drew it. Each piece used to be drawn again over the layer's own draw, and
     * that translucent copy, coplanar with ours, passed its depth test wherever the offset fell inside depth
     * precision (far away, grazing angles) and blended over the glinted copy: the glint flickered.
     */
    public static RenderType equipmentType(LivingEntity entity, @Nullable ResourceLocation armorTex,
                                           MountTextures textures, MultiBufferSource src, RenderType rt) {
        if (CustomGlintRenderer.isInShadowPass()) return rt;
        // the source is wrapped exactly when the mount's body has a glint (EntityGlintRender.wrapForEntity)
        boolean bodyGlint = EntityGlintRender.unwrap(src) != src;
        boolean armorGlint = armorTex != null && CustomGlint.readForRender(MountArmorCache.get(entity.getId())) != null;
        if (!bodyGlint && !armorGlint) return rt;
        ResourceLocation tex = GlowOutlineRenderer.resolveRenderTypeTexture(rt);
        if (tex == null) return rt;
        if (tex.equals(armorTex)) return RenderType.armorCutoutNoCull(tex);
        if (tex.equals(textures.saddle()) || tex.equals(textures.bridle()) || tex.equals(textures.chest())) {
            return CustomGlintRenderer.forLiftedCutout(tex);
        }
        return rt;
    }

    /** The glint over an item model a uranus DynamicItemRenderer drew itself (bypassing getFoilBuffer), re-applying
     *  the translate its render had pushed and popped. */
    public static void drawItemGlint(CustomGlint.Data glint, Model model, PoseStack pose, MultiBufferSource buffer,
                                     int light, int overlay, float tx, float ty, float tz) {
        drawItemGlint(glint, model, null, pose, buffer, light, overlay, tx, ty, tz);
    }

    /** As above for a model that holds more than the item shows: {@code shownBy} is the texture the item drew it
     *  with, and only the quads that texture shows take the glint (OpaqueQuadFilter). */
    public static void drawItemGlint(CustomGlint.Data glint, Model model, @Nullable ResourceLocation shownBy,
                                     PoseStack pose, MultiBufferSource buffer,
                                     int light, int overlay, float tx, float ty, float tz) {
        if (CustomGlintRenderer.isInShadowPass()) return;
        long started = GlintProfiler.begin();
        try {
            itemGlint(glint, model, shownBy, pose, buffer, light, overlay, tx, ty, tz);
        } finally {
            GlintProfiler.end(GlintProfiler.Stat.COMPAT_ICEANDFIRE, started);
        }
    }

    private static void itemGlint(CustomGlint.Data glint, Model model, @Nullable ResourceLocation shownBy,
                                  PoseStack pose, MultiBufferSource buffer,
                                  int light, int overlay, float tx, float ty, float tz) {
        CustomGlint.Layer[] layers = glint.layers();
        List<VertexConsumer> list = new ArrayList<>();
        for (int li = 0; li < layers.length; li++) {
            if (CustomGlint.isChromatic(layers[li])) {
                // Chromatic has no PNG, so forGlint skips it. Off-pack, draw the in-phase 3D-item chromatic slick;
                // under a pack that program is hijacked and the special-item capture in ItemRendererMixin drains it
                // post-pass (the same path that traces the glow ring).
                if (!CustomGlintRenderer.irisOverridesShaders()) {
                    RenderType rt = CustomGlintRenderer.forChromaticSpecialGlint(glint, li);
                    if (rt != null) list.add(CustomGlintRenderer.glintBuffer(buffer, rt));
                }
                continue;
            }
            CustomGlintRenderer.fanLayerBuffers(list, buffer, glint, li,
                    (l, c, i) -> CustomGlintRenderer.forGlint(glint, l, c, false, i));
        }
        VertexConsumer combined = CustomGlintRenderer.combine(list);
        if (combined == null) return;
        combined = CustomGlintRenderer.forVertexWrites(combined);
        pose.pushPose();
        pose.translate(tx, ty, tz);
        model.renderToBuffer(pose, shownBy != null ? OpaqueQuadFilter.wrap(combined, shownBy) : combined, light, overlay,
                0xFFFFFFFF);
        pose.popPose();
    }


    // The texture a troll weapon item draws the shared weapon model with: TrollWeaponItem.weapon (a public field)
    // and ITrollWeapon.getTexture (javap, IceAndFireCE 2.2.2). Null for any other item, which the renderer draws as
    // its fallback weapon, and when CE renames either.
    private static final ClassValue<Field> TROLL_WEAPON = new ClassValue<>() {
        @Override protected Field computeValue(Class<?> type) {
            try {
                return type.getField("weapon");
            } catch (NoSuchFieldException e) {
                return null;
            }
        }
    };
    private static final ClassValue<Method> WEAPON_TEXTURE = new ClassValue<>() {
        @Override protected Method computeValue(Class<?> type) {
            try {
                Method m = type.getMethod("getTexture");
                return m.getReturnType() == ResourceLocation.class ? m : null;
            } catch (NoSuchMethodException e) {
                return null;
            }
        }
    };
    private static final Map<Object, ResourceLocation> WEAPON_TEXTURES = new IdentityHashMap<>();

    @Nullable
    public static ResourceLocation trollWeaponTexture(ItemStack stack) {
        // per weapon: the reflective getTexture allocated on every call, per icon per frame (JFR), and the quad filter keeps its
        // table by the texture's identity. Render thread only.
        Field weapon = TROLL_WEAPON.get(stack.getItem().getClass());
        if (weapon == null) return null;
        try {
            Object w = weapon.get(stack.getItem());
            if (w == null) return null;
            ResourceLocation known = WEAPON_TEXTURES.get(w);
            if (known != null) return known;
            Method texture = WEAPON_TEXTURE.get(w.getClass());
            if (texture == null) return null;
            known = (ResourceLocation) texture.invoke(w, NO_ARGS);
            if (known != null) WEAPON_TEXTURES.put(w, known);
            return known;
        } catch (Throwable t) {
            return null;
        }
    }

    // RenderLayer's protected getParentModel, found by shape (no-arg, returns EntityModel) so its mapped name
    // doesn't matter. Looked up once.
    private static volatile Method parentModelGetter;
    // Method.invoke builds an empty varargs array on every bare call, per mount per frame
    private static final Object[] NO_ARGS = new Object[0];
    private static volatile boolean parentModelLooked;

    @Nullable
    private static EntityModel<?> parentModel(Object layer) {
        try {
            if (!parentModelLooked) {
                for (Method m : Class.forName("net.minecraft.client.renderer.entity.layers.RenderLayer").getDeclaredMethods()) {
                    if (m.getParameterCount() == 0
                            && m.getReturnType().getName().equals("net.minecraft.client.model.EntityModel")) {
                        m.setAccessible(true);
                        parentModelGetter = m;
                        break;
                    }
                }
                parentModelLooked = true;
            }
            Method m = parentModelGetter;
            return m == null ? null : (EntityModel<?>) m.invoke(layer, NO_ARGS);
        } catch (Throwable t) {
            return null;
        }
    }

    // A mount's armor tier (1 iron, 2 gold, 3 diamond, 4 netherite on the hippogryph; 0 none), per entity class.
    // IceAndFireCE 2.2 calls it getArmorTier. Earlier builds overrode getArmorValue, which every LivingEntity also
    // inherits from vanilla as its armor points, so that name only counts when the mount's own class declares it.
    private static final ClassValue<Method> ARMOR_TIER = new ClassValue<>() {
        @Override protected Method computeValue(Class<?> type) {
            try {
                return type.getMethod("getArmorTier");
            } catch (NoSuchMethodException ignored) {
            }
            try {
                Method m = type.getMethod("getArmorValue");
                return m.getDeclaringClass().getName().startsWith("net.minecraft.") ? null : m;
            } catch (NoSuchMethodException e) {
                return null;
            }
        }
    };

    public static int armorTier(Object entity) {
        Method m = ARMOR_TIER.get(entity.getClass());
        if (m == null) return 0;
        try {
            return (int) m.invoke(entity, NO_ARGS);
        } catch (Throwable t) {
            return 0;
        }
    }

    // A renderer's model field, instance or static (Field.get reads both).
    @Nullable
    public static Model modelField(Object renderer, String name) {
        try {
            Field f = renderer.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return (Model) f.get(renderer);
        } catch (Throwable t) {
            return null;
        }
    }
}
