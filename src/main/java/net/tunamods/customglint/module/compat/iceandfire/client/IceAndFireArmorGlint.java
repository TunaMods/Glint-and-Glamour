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
import net.tunamods.customglint.module.compat.iceandfire.MountArmorCache;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Client-only glue shared by the three IaF armor layer mixins (dragon, hippogryph, hippocampus).
 * All three re-render the layer's parent entity model with our glint render types after IaF has
 * drawn its own base armor pass, and all three have to reach that model and the mount's armor tier
 * reflectively. The mixins keep everything that differs: the injection points, how the armor
 * texture is resolved, and the depth setup of the base draw.
 *
 * EntityModel&lt;?&gt; access: cannot @Shadow getParentEntityModel&lt;?&gt; because the mixin can't declare
 * an extends clause onto RenderLayer&lt;EntityDragonBase, ...&gt; without compile-time access to those
 * types. Resolve via reflection by return-type match on RenderLayer's no-arg method.
 */
public final class IceAndFireArmorGlint {
    private IceAndFireArmorGlint() {}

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
            return m == null ? null : (EntityModel<?>) m.invoke(layer);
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
            return (int) ((Method) m).invoke(entity);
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

    /**
     * The glint for one of IaF's item renderers (troll weapons, death worm gauntlets). Those BEWLRs take their
     * buffers straight from the source, bypassing {@code ItemRenderer.getFoilBuffer}, so the core item mixin
     * never sees them: at RETURN of {@code renderByItem} this draws the renderer's static {@code MODEL} again
     * into the glint layers. IaF has popped its pose by then, so {@code tx, ty, tz} is the translate it applied
     * before rendering MODEL.
     */
    public static void drawItemModelGlint(String rendererClass, ItemStack stack, PoseStack pose,
            MultiBufferSource buffer, int light, int overlay, float tx, float ty, float tz) {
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
            pose.pushPose();
            try {
                pose.translate(tx, ty, tz);
                model.renderToBuffer(pose, layers, light, overlay, 1.0f, 1.0f, 1.0f, 1.0f);
            } finally {
                pose.popPose();
            }
        } finally {
            GlintProfiler.end(GlintProfiler.Stat.COMPAT_ICEANDFIRE, started);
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
        ResourceLocation tex;
        switch (armorTier(entity)) {
            case 1: tex = iron; break;
            case 2: tex = gold; break;
            case 3: tex = diamond; break;
            default: return;
        }

        ItemStack stack = MountArmorCache.get(entity.getId());
        CustomGlint.Data glint = CustomGlint.readCached(stack);
        boolean glowing = CustomGlint.isGlowing(stack);
        if (glint == null && !glowing) return;

        EntityModel<?> model = parentModel(layer);
        if (model == null) return;

        // The base armor and its glint go through the unwrapped buffer (see drawArmorGlint and LayerDragonArmorMixin).
        long started = GlintProfiler.begin();
        MultiBufferSource flush = EntityGlintRender.unwrap(buffer);
        if (glint != null) {
            model.renderToBuffer(pose, flush.getBuffer(RenderType.armorCutoutNoCull(tex)),
                    light, OverlayTexture.NO_OVERLAY, 1.0f, 1.0f, 1.0f, 1.0f);
            drawArmorGlint(glint, model, pose, flush, light);
        }

        // Keyed on the mount, so the armor and the body form one ring.
        if (glowing) {
            EntityGlintRender.captureModelSilhouette(entity, model, tex, pose, light,
                    CustomGlintRenderer.resolveGlowColor(stack), GlowOutlineRenderer.CAT_ARMOR);
        }
        GlintProfiler.end(GlintProfiler.Stat.COMPAT_ICEANDFIRE, started);
    }

    // Pass the unwrapped buffer source, so the mount's body glint can't fan onto the armor, and draw the base armor
    // through armorCutoutNoCull first, so the EQUAL test lands on the armor texels.
    public static void drawArmorGlint(CustomGlint.Data glint, EntityModel<?> model, PoseStack pose,
            MultiBufferSource flush, int light) {
        EntityGlintRender.renderGlint(model, pose, light, flush, glint, CustomGlintRenderer.ARMOR);
    }
}
