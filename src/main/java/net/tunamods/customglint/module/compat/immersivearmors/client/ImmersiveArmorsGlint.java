package net.tunamods.customglint.module.compat.immersivearmors.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * LayerPiece draws a shared HumanoidModel (getModel()) and ModelPiece a DecoModel in a private model field. Both are
 * reached reflectively, cached per class, so there is no IA dep. The texture is Piece.getTexture(item, false), the
 * base layer.
 */
public final class ImmersiveArmorsGlint {
    private ImmersiveArmorsGlint() {}

    private static final class ModelAccess {
        static final ModelAccess NONE = new ModelAccess(null, null);
        final Method method;
        final Field field;
        ModelAccess(Method method, Field field) { this.method = method; this.field = field; }

        Model get(Object piece) {
            try {
                Object m = method != null ? method.invoke(piece, NO_ARGS) : field != null ? field.get(piece) : null;
                return m instanceof Model ? (Model) m : null;
            } catch (ReflectiveOperationException e) {
                return null;
            }
        }
    }

    private static final Map<Class<?>, ModelAccess> MODEL_ACCESS = new ConcurrentHashMap<>();
    // Method.invoke's varargs, made once: a bare invoke(piece) builds an empty array on every call, per piece per
    // frame. TEXTURE_ARGS is filled per call; render thread only, and invoke doesn't keep it.
    private static final Object[] NO_ARGS = new Object[0];
    private static final Object[] TEXTURE_ARGS = { null, Boolean.FALSE };
    // Resolved lazily off the first piece: Piece.getTexture(ExtendedArmorItem, boolean).
    private static volatile boolean textureLookupTried = false;
    private static Method textureMethod;
    // Piece.getTexture joins the material's name and the piece's texture name into a string and looks that up, on
    // every call, per piece per frame (javap, 1.7.3). Both names are set in constructors, so the answer for a piece
    // and an item never changes. Render thread only.
    private static final Map<Object, Map<Item, ResourceLocation>> TEXTURES = new IdentityHashMap<>();

    public static void render(Object piece, PoseStack pose, MultiBufferSource buffer, int light,
                              LivingEntity entity, ItemStack stack) {
        if (stack == null || stack.isEmpty()) return;
        if (CustomGlintRenderer.isInShadowPass()) return;
        CustomGlint.Data glint = CustomGlint.readCached(stack);
        boolean glowing = CustomGlint.isGlowing(stack);
        if (glint == null && !glowing) return;

        Model model = MODEL_ACCESS.computeIfAbsent(piece.getClass(), ImmersiveArmorsGlint::buildAccess).get(piece);
        if (model == null) return;

        long started = GlintProfiler.begin();
        if (glint != null) EntityGlintRender.renderGlint(model, pose, light, buffer, glint, surfaceOf(piece));

        // Keyed on the wearer, so every piece and the body form one ring.
        if (glowing && entity != null) {
            ResourceLocation tex = resolveTexture(piece, stack);
            if (tex != null) {
                EntityGlintRender.captureModelSilhouette(entity, model, tex, pose, light,
                        CustomGlintRenderer.resolveGlowColor(stack), GlowOutlineRenderer.CAT_ARMOR);
            }
        }
        GlintProfiler.end(GlintProfiler.Stat.COMPAT_IMMERSIVE_ARMORS, started);
    }

    // The depth IA's own draw wrote (Piece.renderParts): a translucent piece (the slime set) draws entityTranslucent and
    // a glowing one beaconBeam, neither with a layering shard, so they take the entity glint; the rest draw
    // armorCutoutNoCull. ARMOR on every piece tested at the armor's polygon offset, matched nothing on the slime set,
    // and its glint never showed.
    private static CustomGlintRenderer.GlintSurface surfaceOf(Object piece) {
        Method[] flags = pieceFlags;
        if (flags == null) pieceFlags = flags = new Method[] { booleanGetter(piece, "isTranslucent"), booleanGetter(piece, "isGlowing") };
        if (read(flags[0], piece)) {
            // not entitySurface: see forWornTranslucentGlint
            return CustomGlintRenderer.isShaderPackActive() ? CustomGlintRenderer.ENTITY_TRANSLUCENT_WORN : CustomGlintRenderer.ENTITY;
        }
        return read(flags[1], piece) ? CustomGlintRenderer.ENTITY : CustomGlintRenderer.ARMOR;
    }

    // Piece.isTranslucent / isGlowing, public on the base class every piece extends. null when IA renamed one.
    private static volatile Method[] pieceFlags;

    private static Method booleanGetter(Object piece, String name) {
        try {
            Method m = piece.getClass().getMethod(name);
            return m.getReturnType() == boolean.class ? m : null;
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    private static boolean read(Method flag, Object piece) {
        if (flag == null) return false;
        try {
            return (boolean) flag.invoke(piece, NO_ARGS);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    private static ModelAccess buildAccess(Class<?> pieceClass) {
        for (Class<?> c = pieceClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals("getModel") && m.getParameterCount() == 0
                        && Model.class.isAssignableFrom(m.getReturnType())) {
                    m.setAccessible(true);
                    return new ModelAccess(m, null);
                }
            }
        }
        for (Class<?> c = pieceClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getName().equals("model") && Model.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return new ModelAccess(null, f);
                }
            }
        }
        return ModelAccess.NONE;
    }

    private static ResourceLocation resolveTexture(Object piece, ItemStack stack) {
        Method m = textureMethod;
        if (m == null) {
            if (textureLookupTried) return null;
            textureLookupTried = true;
            for (Class<?> c = piece.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Method cand : c.getDeclaredMethods()) {
                    if (cand.getName().equals("getTexture") && cand.getParameterCount() == 2
                            && cand.getReturnType() == ResourceLocation.class) {
                        cand.setAccessible(true);
                        textureMethod = m = cand;
                        break;
                    }
                }
                if (m != null) break;
            }
            if (m == null) return null;
        }
        Item item = stack.getItem();
        Map<Item, ResourceLocation> known = TEXTURES.computeIfAbsent(piece, p -> new IdentityHashMap<>());
        ResourceLocation tex = known.get(item);
        if (tex != null) return tex;
        try {
            TEXTURE_ARGS[0] = item;
            tex = (ResourceLocation) m.invoke(piece, TEXTURE_ARGS);
        } catch (ReflectiveOperationException | RuntimeException e) {
            // RuntimeException too: invoke throws IllegalArgumentException for an item that is not an
            // ExtendedArmorItem, and that must not reach the render thread.
            return null;
        }
        if (tex != null) known.put(item, tex);
        return tex;
    }
}
