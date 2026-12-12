package net.tunamods.customglint.module.compat.immersivearmors.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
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
 * Glue for the Immersive Armors compat. IA cancels the vanilla armor layer and draws each slot as a list
 * of {@code Piece}s; every piece draws its model through {@code Piece.renderParts} (called one-or-more
 * times per piece, since {@code LayerPiece} stacks three texture layers), and each {@code renderParts}
 * picks a RenderType off the piece's own {@code isTranslucent()} / {@code isGlowing()} flags.
 *
 * <p>{@code ArmorPieceMixin} brackets one {@code Piece.render} (HEAD {@link #begin}, RETURN {@link #finish})
 * to record the wearer/stack and, on RETURN, queue the glow ring. {@code PieceRenderMixin} wraps the
 * {@code EntityModel.renderToBuffer} call inside {@code renderParts} and swaps in {@link #fanGlint}'s buffer,
 * which fans the glint into that SAME draw via a {@link VertexMultiConsumer} (identical pose and vertices as the armor),
 * so the EQUAL-depth glint never z-fights. The glint RenderType's polygon offset is chosen to match IA's
 * per-piece pick (NO_LAYERING for translucent / glowing pieces, VIEW_OFFSET for plain armorCutoutNoCull).
 *
 * <p>All reflection into IA members lives here, so there is no compile or runtime dep on Immersive Armors.
 */
public final class ImmersiveArmorsGlint {
    private ImmersiveArmorsGlint() {}

    private static final ThreadLocal<ItemStack> CURRENT_STACK = new ThreadLocal<>();
    private static final ThreadLocal<LivingEntity> CURRENT_ENTITY = new ThreadLocal<>();
    private static final ThreadLocal<Object> CURRENT_PIECE = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> CURRENT_NO_OFFSET = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static final ThreadLocal<Boolean> CURRENT_TRANSLUCENT = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /** HEAD of {@code Piece.render}: record the piece being drawn so the {@code renderParts} wrap can fan
     *  its glint, and RETURN can queue its glow ring. Only arms when the stack has glint or glow. Every piece is
     *  marked a worn piece until {@link #finish}: a translucent one (the slime set) draws through an entity_*
     *  type on the wearer's buffer, and the body glint wrapper drew the wearer's glint again for each of its layers,
     *  which under a pack lands on the body through the layers' empty texels. */
    public static void begin(Object piece, LivingEntity entity, ItemStack stack) {
        CustomGlintRenderer.beginWornPiece();
        CURRENT_STACK.set(null);
        CURRENT_ENTITY.set(null);
        CURRENT_PIECE.set(null);
        if (stack == null || stack.isEmpty()) return;
        if (CustomGlint.readForRender(stack) == null && !CustomGlint.hasGlowEffect(stack)) return;
        CURRENT_STACK.set(stack);
        CURRENT_ENTITY.set(entity);
        CURRENT_PIECE.set(piece);
        // Match IA's per-piece depth offset: translucent (entityTranslucent) and IA-glowing (beaconBeam)
        // pieces draw with NO polygon offset, plain pieces with armorCutoutNoCull (VIEW_OFFSET_Z_LAYERING).
        boolean translucent = readBool(piece, IS_TRANSLUCENT);
        CURRENT_TRANSLUCENT.set(translucent);
        CURRENT_NO_OFFSET.set(translucent || readBool(piece, IS_GLOWING));
    }

    /** For the wrap on {@code EntityModel.renderToBuffer} inside {@code renderParts}: the buffer to draw the
     *  armor into, which is IA's own {@code base} plus the glint fanned into the same submission. */
    public static VertexConsumer fanGlint(VertexConsumer base) {
        ItemStack stack = CURRENT_STACK.get();
        CustomGlint.Data glint = stack == null || CustomGlintRenderer.isInShadowPass() ? null : CustomGlint.readForRender(stack);
        if (glint == null) return base;
        long started = GlintProfiler.begin();
        try {
            return fan(base, glint);
        } finally {
            GlintProfiler.end(GlintProfiler.Stat.COMPAT_IMMERSIVE_ARMORS, started);
        }
    }

    private static VertexConsumer fan(VertexConsumer base, CustomGlint.Data glint) {
        boolean noOffset = CURRENT_NO_OFFSET.get();
        // The slime set's entityTranslucent under a pack is deferred and re-sorted there, so an opaque EQUAL glint
        // flushed before the piece and vanished. TRIED: the slime shell's variant (forEntityGlintTranslucent), whose
        // LEQUAL passed through the layers' empty texels and put the glint on the wearer's skin; see
        // forWornTranslucentGlint.
        boolean translucent = CURRENT_TRANSLUCENT.get() && CustomGlintRenderer.irisOverridesShaders();
        MultiBufferSource bufferSource = Minecraft.getInstance().renderBuffers().bufferSource();
        CustomGlint.Layer[] layers = glint.layers();
        List<VertexConsumer> list = new ArrayList<>();
        list.add(base);
        for (int layerIdx = 0; layerIdx < layers.length; layerIdx++) {
            if (CustomGlint.isChromatic(layers[layerIdx])) {
                // Under a pack chromatic is captured for the post-Iris overlay (see finish), not in-phase.
                if (!CustomGlintRenderer.irisOverridesShaders()) {
                    RenderType crt = noOffset
                            ? CustomGlintRenderer.forChromaticEntityGlint(glint, layerIdx)
                            : CustomGlintRenderer.forChromaticArmorGlint(glint, layerIdx);
                    if (crt != null) list.add(CustomGlintRenderer.glintBuffer(bufferSource, crt));
                }
                continue;
            }
            CustomGlintRenderer.fanLayerBuffers(list, bufferSource, glint, layerIdx,
                    (l, c, i) -> glintRt(glint, l, c, i, noOffset, translucent));
        }
        VertexConsumer combined = CustomGlintRenderer.combine(list);
        return combined != null ? combined : base;
    }

    /** The 1.9.0 form, kept for mods that call it: draws {@code model} into {@link #fanGlint(VertexConsumer)}'s
     *  buffer. */
    public static void fanGlint(Model model, PoseStack pose, VertexConsumer base, int light, int overlay, int color) {
        model.renderToBuffer(pose, fanGlint(base), light, overlay, color);
    }

    /** RETURN of {@code Piece.render}: queue the glow ring (keyed on the wearer + CAT_ARMOR so every piece
     *  and the body fold into one ring) and disarm. */
    public static void finish(PoseStack pose, int light) {
        CustomGlintRenderer.endWornPiece();
        ItemStack stack = CURRENT_STACK.get();
        LivingEntity entity = CURRENT_ENTITY.get();
        Object piece = CURRENT_PIECE.get();
        CURRENT_STACK.set(null);
        CURRENT_ENTITY.set(null);
        CURRENT_PIECE.set(null);
        if (stack == null || entity == null || piece == null) return;
        if (!EntityGlintRender.needsArmorCapture(stack)) return;
        long started = GlintProfiler.begin();
        try {
            capture(pose, light, stack, entity, piece);
        } finally {
            GlintProfiler.end(GlintProfiler.Stat.COMPAT_IMMERSIVE_ARMORS, started);
        }
    }

    private static void capture(PoseStack pose, int light, ItemStack stack, LivingEntity entity, Object piece) {
        Model model = MODEL_ACCESS.computeIfAbsent(piece.getClass(), ImmersiveArmorsGlint::buildAccess).get(piece);
        if (model == null) return;
        ResourceLocation tex = resolveTexture(piece, stack);
        if (tex == null) return;
        if (CustomGlint.hasGlowEffect(stack)) {
            EntityGlintRender.captureModelSilhouette(entity, entity, model, tex, pose, light,
                    CustomGlintRenderer.resolveGlowColor(stack), GlowOutlineRenderer.CAT_ARMOR, 0);
        }
        // Under a pack the in-phase chromatic is hijacked; re-render the piece into the post-Iris overlay.
        if (CustomGlintRenderer.irisOverridesShaders()) {
            CustomGlint.Data glint = CustomGlint.readForRender(stack);
            if (glint != null) {
                CustomGlint.Layer[] cls = glint.layers();
                for (int li = 0; li < cls.length; li++) {
                    if (CustomGlint.isChromatic(cls[li])) {
                        EntityGlintRender.captureChromaticModel(entity, model, tex, pose, light, glint, li);
                    }
                }
            }
        }
    }

    /** EQUAL-depth glint RT matching the piece's polygon offset: NO_LAYERING (horse/entity factory) for
     *  translucent / IA-glowing pieces, VIEW_OFFSET_Z_LAYERING (armor factory) for plain armorCutoutNoCull. */
    private static RenderType glintRt(CustomGlint.Data glint, int layerIdx, float[] buf, int colorIdx, boolean noOffset,
            boolean translucent) {
        if (translucent) return CustomGlintRenderer.forWornTranslucentGlint(glint, layerIdx, buf, colorIdx);
        return noOffset
                ? CustomGlintRenderer.forHorseArmorGlint(glint, layerIdx, buf, colorIdx)
                : CustomGlintRenderer.forArmorGlint(glint, layerIdx, buf, colorIdx);
    }

    /** How to recover the drawn {@link Model} from a concrete piece class: a {@code getModel()} method
     *  (LayerPiece) or a {@code model} field (ModelPiece). {@code NONE} marks classes we can't read. */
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
    private static volatile boolean textureLookupTried = false;
    private static Method textureMethod;
    /** Sentinel for "this piece class has no such getter", so a failed lookup caches a miss instead of
     *  rescanning the class hierarchy on every frame. Any always-present Method works. */
    private static final Method NO_METHOD;
    static { Method n = null; try { n = Object.class.getMethod("hashCode"); } catch (NoSuchMethodException ignored) {} NO_METHOD = n; }
    // Per piece class: a getter found on one class can't be invoked on a piece of another, and a subclass may
    // declare its own.
    private static final ClassValue<Method> IS_TRANSLUCENT = boolGetter("isTranslucent");
    private static final ClassValue<Method> IS_GLOWING = boolGetter("isGlowing");

    private static ClassValue<Method> boolGetter(String name) {
        return new ClassValue<>() {
            @Override protected Method computeValue(Class<?> type) { return findBool(type, name); }
        };
    }

    // false (the offset armor path) when the piece has no such getter or it can't be read.
    private static boolean readBool(Object piece, ClassValue<Method> getter) {
        Method m = getter.get(piece.getClass());
        if (m == NO_METHOD) return false;
        try {
            return Boolean.TRUE.equals(m.invoke(piece, NO_ARGS));
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    private static Method findBool(Class<?> pieceClass, String name) {
        for (Class<?> c = pieceClass; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method cand : c.getDeclaredMethods()) {
                if (cand.getName().equals(name) && cand.getParameterCount() == 0
                        && (cand.getReturnType() == boolean.class || cand.getReturnType() == Boolean.class)) {
                    cand.setAccessible(true);
                    return cand;
                }
            }
        }
        return NO_METHOD;
    }

    /** Find how to read the drawn model off this piece class: prefer a no-arg {@code getModel()}
     *  (LayerPiece), fall back to a {@code model} field (ModelPiece). */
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
        Item item = stack.getItem();
        Map<Item, ResourceLocation> known = TEXTURES.computeIfAbsent(piece, p -> new IdentityHashMap<>());
        ResourceLocation tex = known.get(item);
        if (tex != null) return tex;
        try {
            TEXTURE_ARGS[0] = item;
            tex = (ResourceLocation) m.invoke(piece, TEXTURE_ARGS);
        } catch (ReflectiveOperationException | ClassCastException | IllegalArgumentException e) {
            return null;
        }
        if (tex != null) known.put(item, tex);
        return tex;
    }

    // Piece.getTexture joins the material's name and the piece's texture name into a string and looks that up, on
    // every call (per piece per frame, JFR). Both names are set in constructors (javap, 1.7.7), so the answer for a
    // piece and an item never changes. Render thread only.
    private static final Map<Object, Map<Item, ResourceLocation>> TEXTURES = new IdentityHashMap<>();
}
