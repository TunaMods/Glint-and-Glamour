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
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Glue for {@code ArmorPieceMixin}. Given an Immersive Armors {@code Piece} that just finished drawing,
 * re-render its (still-posed) model with our glint render types and, when the stack glows, trace the model
 * silhouette into the glow mask keyed on the wearer + {@code CAT_ARMOR} so it composes with the body ring.
 *
 * The piece's drawn model and its resolved texture are private IA members, reached reflectively (cached per
 * concrete piece class) so there is no dep on Immersive Armors:
 * <ul>
 *   <li>{@code LayerPiece} draws a shared {@code HumanoidModel} exposed via {@code getModel()};</li>
 *   <li>{@code ModelPiece} draws a {@code DecoModel} held in a private {@code model} field.</li>
 * </ul>
 * Both extend {@link Model}, so the same re-render + capture works for either. The texture comes from
 * {@code Piece.getTexture(ExtendedArmorItem, boolean)} (base layer, second-layer flag false).
 */
public final class ImmersiveArmorsGlint {
    private ImmersiveArmorsGlint() {}

    /** How to recover the drawn {@link Model} from a concrete piece class: a {@code getModel()} method
     *  (LayerPiece) or a {@code model} field (ModelPiece). {@code NONE} marks classes we can't read. */
    private static final class ModelAccess {
        static final ModelAccess NONE = new ModelAccess(null, null);
        final Method method;
        final Field field;
        ModelAccess(Method method, Field field) { this.method = method; this.field = field; }

        Model get(Object piece) {
            try {
                Object m = method != null ? method.invoke(piece) : field != null ? field.get(piece) : null;
                return m instanceof Model ? (Model) m : null;
            } catch (ReflectiveOperationException e) {
                return null;
            }
        }
    }

    private static final Map<Class<?>, ModelAccess> MODEL_ACCESS = new ConcurrentHashMap<>();
    // Resolved lazily off the first piece: Piece.getTexture(ExtendedArmorItem, boolean).
    private static volatile boolean textureLookupTried = false;
    private static Method textureMethod;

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
        if (glint != null) EntityGlintRender.renderGlint(model, pose, light, buffer, glint, CustomGlintRenderer.ARMOR);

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

    /** {@code Piece.getTexture(ExtendedArmorItem, boolean)} → base-layer ResourceLocation. Resolved once
     *  by scanning the piece class hierarchy for the private 2-arg {@code getTexture}. */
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
        try {
            return (ResourceLocation) m.invoke(piece, stack.getItem(), Boolean.FALSE);
        } catch (ReflectiveOperationException | RuntimeException e) {
            // RuntimeException too: invoke throws IllegalArgumentException for an item that is not an
            // ExtendedArmorItem, and that must not reach the render thread.
            return null;
        }
    }
}
