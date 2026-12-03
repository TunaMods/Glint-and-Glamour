package net.tunamods.customglint.module.compat.mekanism.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.client.extensions.common.IClientItemExtensions;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.module.compat.client.WornGlintTee;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Mekanism draws the MekaSuit, Jetpacks, Free Runners and the Scuba set through ICustomArmor.render from a layer of its
 * own. They are still ArmorItems, so the vanilla armor layer would glint a plain armor model no Mekanism piece uses;
 * wire has it leave them to this in the world.
 *
 * <p>ENTITY surface (EQUAL, NO_LAYERING): MekanismRenderType sets no layering shard, so it writes raw depth, and
 * ARMOR's VIEW_OFFSET_Z_LAYERING tests at D-epsilon and never matches, which made every layer vanish.
 */
public final class MekanismArmorGlint {
    private MekanismArmorGlint() {}

    private static final ThreadLocal<ItemStack> CURRENT_STACK = new ThreadLocal<>();
    private static final ThreadLocal<LivingEntity> CURRENT_ENTITY = new ThreadLocal<>();
    private static final ThreadLocal<List<Pending>> PENDING = ThreadLocal.withInitial(ArrayList::new);

    /** A recorded silhouette awaiting its glow-ring queue, with the texture its draw traced against. */
    private static final class Pending {
        final EntityGlintRender.CapturingModelConsumer cap;
        final ResourceLocation tex;
        Pending(EntityGlintRender.CapturingModelConsumer cap, ResourceLocation tex) {
            this.cap = cap; this.tex = tex;
        }
    }

    /** Arm for one {@code ICustomArmor.render}. Every {@code getFoilBufferDirect} call until {@link #flush}
     *  belongs to this piece, so {@link #wrap} may fan its glint without catching unrelated draws. */
    public static void arm(LivingEntity entity, ItemStack stack) {
        // Only fan glint / capture glow while the 3D world is rendering. The inventory player preview and
        // GUI item icons also route the MekaSuit through ICustomArmor.render, but under the GUI ortho our
        // entity-space glint/glow would stretch into a giant projected ray, so skip them.
        if (!CustomGlintRenderer.isRenderingWorld()) return;
        CURRENT_STACK.set(stack);
        CURRENT_ENTITY.set(entity);
    }

    public static boolean isArmed() {
        return CURRENT_STACK.get() != null;
    }

    /** Wrap the armor foil buffer so the same mesh also feeds our glint render types and, when glowing, a
     *  record-only silhouette. Returns {@code base} unchanged when the stack has no glint/glow. */
    public static VertexConsumer wrap(VertexConsumer base, RenderType rt) {
        ItemStack stack = CURRENT_STACK.get();
        if (stack == null || stack.isEmpty()) return base;
        CustomGlint.Data glint = CustomGlint.readCached(stack);
        boolean glowing = CustomGlint.isGlowing(stack);
        if (glint == null && !glowing) return base;

        MultiBufferSource bufferSource = Minecraft.getInstance().renderBuffers().bufferSource();
        List<VertexConsumer> list = new ArrayList<>();
        list.add(base);

        if (glint != null) {
            CustomGlint.Layer[] layers = glint.layers();
            float[] buf = CustomGlintRenderer.COLOR_BUF.get();
            for (int layerIdx = 0; layerIdx < layers.length; layerIdx++) {
                // Chromatic has no design PNG, so forHorseArmorGlint returns null and the layer would
                // silently vanish. Mirrors HumanoidArmorLayerMixin's chromatic branch; chromaticWorldBuffer
                // is a plain getBuffer, kept as the single seam for chromatic surfaces.
                if (CustomGlint.isChromatic(layers[layerIdx])) {
                    RenderType crt = CustomGlintRenderer.forChromaticEntityGlint(glint, layerIdx);
                    if (crt != null) list.add(CustomGlintRenderer.chromaticWorldBuffer(bufferSource, crt));
                    continue;
                }
                int[] colors = layers[layerIdx].colors();
                if (layers[layerIdx].simultaneous()) {
                    for (int i = 0; i < colors.length; i++) {
                        CustomGlintRenderer.fillPremul(buf, colors[i]);
                        RenderType rt2 = CustomGlintRenderer.forHorseArmorGlint(glint, layerIdx, buf, i);
                        if (rt2 != null) list.add(bufferSource.getBuffer(rt2));
                    }
                } else {
                    int color = CustomGlintRenderer.computeAnimatedColor(glint, layerIdx);
                    CustomGlintRenderer.fillPremul(buf, color);
                    RenderType rt2 = CustomGlintRenderer.forHorseArmorGlint(glint, layerIdx, buf, 0);
                    if (rt2 != null) list.add(bufferSource.getBuffer(rt2));
                }
            }
        }

        if (glowing) {
            EntityGlintRender.CapturingModelConsumer cap = new EntityGlintRender.CapturingModelConsumer();
            cap.delegate = null;
            PENDING.get().add(new Pending(cap, GlowOutlineRenderer.resolveRenderTypeTexture(rt)));
            list.add(cap);
        }

        if (list.size() == 1) return base;
        return VertexMultiConsumer.create(list.toArray(new VertexConsumer[0]));
    }

    /** Queue every recorded silhouette from this piece as one glow ring (wearer + CAT_ARMOR, so it folds
     *  into the body ring) and disarm. Called at {@code ICustomArmor.render} RETURN. */
    public static void flush() {
        List<Pending> pending = PENDING.get();
        LivingEntity entity = CURRENT_ENTITY.get();
        ItemStack stack = CURRENT_STACK.get();
        CURRENT_STACK.set(null);
        CURRENT_ENTITY.set(null);
        if (pending.isEmpty()) return;
        try {
            if (entity == null || stack == null) return;
            Matrix4f modelView = new Matrix4f(RenderSystem.getModelViewMatrix());
            int color = CustomGlintRenderer.resolveGlowColor(stack);
            int key = GlowOutlineRenderer.glowKeyFor(entity, GlowOutlineRenderer.CAT_ARMOR);
            for (Pending p : pending) {
                if (p.cap.count > 0 && p.tex != null) {
                    GlowOutlineRenderer.queueModelOutline(p.cap.data, p.cap.count, p.tex, modelView, color,
                            key, GlowOutlineRenderer.CAT_ARMOR);
                }
            }
        } finally {
            pending.clear();
        }
    }
}
