package net.tunamods.customglint.module.compat.iceandfire.client;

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
import net.tunamods.customglint.module.compat.iceandfire.MountArmorCache;

import javax.annotation.Nullable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared by the three IaF armor layer mixins, which all draw the layer's parent model again with the glint and reach
 * that model and the armor tier reflectively. The parent model is found by return type among RenderLayer's no-arg
 * methods, since a mixin can't extend RenderLayer over IaF's types to shadow it.
 */
public final class IceAndFireArmorGlint {
    private IceAndFireArmorGlint() {}

    // Method.invoke's varargs, made once: a bare invoke(target) builds an empty array on every call.
    private static final Object[] NO_ARGS = new Object[0];

    private static volatile Method GET_PARENT_MODEL;
    private static volatile boolean parentModelLookedUp;
    // per concrete entity class: hippogryph and hippocampus each declare their own getArmor()
    private static final Map<Class<?>, Object> GET_ARMOR = new ConcurrentHashMap<>();
    private static final Object NO_METHOD = new Object();

    public static EntityModel<?> parentModel(Object layer) {
        try {
            Method m = GET_PARENT_MODEL;
            if (m == null && !parentModelLookedUp) {
                parentModelLookedUp = true; // found or not, the scan below runs once
                Class<?> cls = Class.forName("net.minecraft.client.renderer.entity.layers.RenderLayer");
                for (Method mm : cls.getDeclaredMethods()) {
                    if (mm.getParameterCount() == 0
                            && mm.getReturnType().getName().equals("net.minecraft.client.model.EntityModel")) {
                        mm.setAccessible(true);
                        m = mm;
                        break;
                    }
                }
                GET_PARENT_MODEL = m;
            }
            return m == null ? null : (EntityModel<?>) m.invoke(layer, NO_ARGS);
        } catch (Throwable t) {
            return null;
        }
    }

    // 0 none, 1 iron, 2 gold, 3 diamond; 0 also when the lookup failed
    public static int armorTier(Object entity) {
        Object m = GET_ARMOR.get(entity.getClass());
        if (m == null) {
            try {
                m = entity.getClass().getMethod("getArmor");
            } catch (Throwable t) {
                m = NO_METHOD; // asked once per class, not once per mount per frame
            }
            GET_ARMOR.put(entity.getClass(), m);
        }
        if (m == NO_METHOD) return 0;
        try {
            return (int) ((Method) m).invoke(entity, NO_ARGS);
        } catch (Throwable t) {
            return 0;
        }
    }

    // An IaF item renderer's static MODEL per renderer class, or NO_MODEL once the lookup has failed, so a
    // renamed field costs one exception and not one per item per frame.
    private static final Map<String, Object> ITEM_MODELS = new ConcurrentHashMap<>();
    private static final Object NO_MODEL = new Object();

    private static Model itemModel(String rendererClass) {
        Object m = ITEM_MODELS.get(rendererClass);
        if (m == null) {
            try {
                Field f = Class.forName(rendererClass).getDeclaredField("MODEL");
                f.setAccessible(true);
                m = f.get(null) instanceof Model model ? model : NO_MODEL;
            } catch (Throwable t) {
                m = NO_MODEL;
            }
            ITEM_MODELS.put(rendererClass, m);
        }
        return m == NO_MODEL ? null : (Model) m;
    }

    public static void drawItemModelGlint(String rendererClass, ItemStack stack, PoseStack pose,
            MultiBufferSource buffer, int light, int overlay, float tx, float ty, float tz) {
        drawItemModelGlint(rendererClass, stack, null, pose, buffer, light, overlay, tx, ty, tz);
    }

    /**
     * The glint for one of IaF's item renderers (troll weapons, death worm gauntlets). Those BEWLRs take their
     * buffers straight from the source, bypassing {@code ItemRenderer.getFoilBuffer}, so the core item mixin
     * never sees them: at RETURN of {@code renderByItem} this draws the renderer's static {@code MODEL} again
     * into the glint layers. IaF has popped its pose by then, so {@code tx, ty, tz} is the translate it applied
     * before rendering MODEL. For a MODEL that holds more than the item shows, {@code shownBy} is the texture the
     * item drew it with, and only the quads that texture shows take the glint (OpaqueQuadFilter).
     */
    public static void drawItemModelGlint(String rendererClass, ItemStack stack, @Nullable ResourceLocation shownBy,
            PoseStack pose, MultiBufferSource buffer, int light, int overlay, float tx, float ty, float tz) {
        // The glow capture re-renders this item into a recorder bucketed by texture, which already traces each
        // weapon through IaF's own draw. Glint layers drawn there would add a full-hull bucket under the design
        // texture, the same ring for every variant.
        if (CustomGlintRenderer.IN_OUTLINE.get()) return;
        CustomGlint.Data glint = CustomGlint.readCached(stack);
        if (glint == null) return;
        Model model = itemModel(rendererClass);
        if (model == null) return;
        long started = GlintProfiler.begin();
        try {
            VertexConsumer layers = CustomGlintRenderer.glintOnly(buffer, glint, CustomGlintRenderer.ITEM_MODEL);
            if (layers == null) return;
            layers = CustomGlintRenderer.forVertexWrites(layers);
            pose.pushPose();
            try {
                pose.translate(tx, ty, tz);
                if (shownBy != null) layers = OpaqueQuadFilter.wrap(layers, shownBy);
                model.renderToBuffer(pose, layers, light, overlay, 1.0f, 1.0f, 1.0f, 1.0f);
            } finally {
                pose.popPose();
            }
        } finally {
            GlintProfiler.end(GlintProfiler.Stat.COMPAT_ICEANDFIRE, started);
        }
    }

    // The texture a troll weapon item draws the shared weapon model with: ItemTrollWeapon.weapon and
    // EnumTroll.Weapon.TEXTURE, both public fields (javap, 2.1.13). Null for any other item, which the renderer
    // draws as its fallback weapon, and when IaF renames either.
    private static final ClassValue<Field> TROLL_WEAPON = publicField("weapon");
    private static final ClassValue<Field> WEAPON_TEXTURE = publicField("TEXTURE");

    private static ClassValue<Field> publicField(String name) {
        return new ClassValue<>() {
            @Override protected Field computeValue(Class<?> type) {
                try {
                    return type.getField(name);
                } catch (NoSuchFieldException e) {
                    return null;
                }
            }
        };
    }

    @Nullable
    public static ResourceLocation trollWeaponTexture(ItemStack stack) {
        Field weapon = TROLL_WEAPON.get(stack.getItem().getClass());
        if (weapon == null) return null;
        try {
            Object w = weapon.get(stack.getItem());
            Field texture = w == null ? null : WEAPON_TEXTURE.get(w.getClass());
            return texture != null && texture.get(w) instanceof ResourceLocation tex ? tex : null;
        } catch (IllegalAccessException e) {
            return null;
        }
    }

    /**
     * Glint and glow for a mount whose armor IaF picks by tier (hippogryph, hippocampus): the layer draws the
     * parent model with one of three solid textures, chosen by {@code getArmor()} (1/2/3 = iron/gold/diamond).
     * The stack itself comes from {@link MountArmorCache}, since IaF syncs only the tier to clients.
     * Called at RETURN of the layer's render.
     */
    public static void drawTieredMountArmor(Object layer, LivingEntity entity, PoseStack pose, MultiBufferSource buffer,
            int light, ResourceLocation iron, ResourceLocation gold, ResourceLocation diamond) {
        if (CustomGlintRenderer.isInShadowPass()) return;
        ResourceLocation tex = tierTexture(entity, iron, gold, diamond);
        if (tex == null) return;

        ItemStack stack = MountArmorCache.get(entity.getId());
        CustomGlint.Data glint = CustomGlint.readCached(stack);
        boolean glowing = CustomGlint.isGlowing(stack);
        if (glint == null && !glowing) return;

        EntityModel<?> model = parentModel(layer);
        if (model == null) return;

        // The glint through the unwrapped buffer (see drawArmorGlint and LayerDragonArmorMixin). The layer drew the
        // armor itself in the type equipmentType gave it, armorCutoutNoCull, which is the depth the glint matches.
        long started = GlintProfiler.begin();
        MultiBufferSource flush = EntityGlintRender.unwrap(buffer);
        if (glint != null) drawArmorGlint(glint, model, pose, flush, light);

        // Keyed on the mount, so the armor and the body form one ring.
        if (glowing) {
            EntityGlintRender.captureModelSilhouette(entity, model, tex, pose, light,
                    CustomGlintRenderer.resolveGlowColor(stack), GlowOutlineRenderer.CAT_ARMOR);
        }
        GlintProfiler.end(GlintProfiler.Stat.COMPAT_ICEANDFIRE, started);
    }

    // The armor texture for the mount's tier (getArmor: 1/2/3 = iron/gold/diamond), null for none.
    @Nullable
    public static ResourceLocation tierTexture(Object entity, ResourceLocation iron, ResourceLocation gold,
                                               ResourceLocation diamond) {
        return switch (armorTier(entity)) {
            case 1 -> iron;
            case 2 -> gold;
            case 3 -> diamond;
            default -> null;
        };
    }

    /**
     * The RenderType the saddle layer's own draw of one piece takes, from the layer's getBuffer. Ice and Fire draws
     * every piece at the body's exact depth (saddle and bridle entityNoOutline, chest entityTranslucent, armor
     * entityNoOutline or entityCutout, javap of 2.1.13), so the mount's EQUAL body glint passed on all of them and the
     * armor glint on a saddle over the armor. Under a glint the armor takes armorCutoutNoCull, whose offset pulls it in
     * front of the body and is the depth forArmorGlint matches, and the rest forLiftedCutout, a step further; the
     * textures' alpha is cutout, so each looks as the layer drew it. The armor used to be drawn a second time over the
     * layer's own draw; on 1.21.1 a translucent copy of IaF's, coplanar with ours, passed its depth test wherever the
     * offset fell inside depth precision (far away, grazing angles) and blended over the glinted copy: the glint
     * flickered.
     */
    public static RenderType equipmentType(LivingEntity entity, @Nullable ResourceLocation armorTex,
                                           ResourceLocation saddle, ResourceLocation bridle, ResourceLocation chest,
                                           MultiBufferSource src, RenderType rt) {
        if (CustomGlintRenderer.isInShadowPass()) return rt;
        // the source is wrapped exactly when the mount's body has a glint (EntityGlintRender.wrapForEntity)
        boolean bodyGlint = EntityGlintRender.unwrap(src) != src;
        boolean armorGlint = armorTex != null && CustomGlint.readCached(MountArmorCache.get(entity.getId())) != null;
        if (!bodyGlint && !armorGlint) return rt;
        ResourceLocation tex = GlowOutlineRenderer.resolveRenderTypeTexture(rt);
        if (tex == null) return rt;
        if (tex.equals(armorTex)) return RenderType.armorCutoutNoCull(tex);
        if (tex.equals(saddle) || tex.equals(bridle) || tex.equals(chest)) return CustomGlintRenderer.forLiftedCutout(tex);
        return rt;
    }

    // Pass the unwrapped buffer source, so the mount's body glint can't fan onto the armor; the EQUAL test lands on
    // the armorCutoutNoCull armor the layer drew.
    public static void drawArmorGlint(CustomGlint.Data glint, EntityModel<?> model, PoseStack pose,
            MultiBufferSource flush, int light) {
        VertexConsumer layers = CustomGlintRenderer.glintOnly(flush, glint, CustomGlintRenderer.ARMOR);
        if (layers == null) return;
        model.renderToBuffer(pose, CustomGlintRenderer.forVertexWrites(layers), light, OverlayTexture.NO_OVERLAY,
                1.0f, 1.0f, 1.0f, 1.0f);
    }
}
