package net.tunamods.customglint.module.compat.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;

/**
 * The glint and glow for a worn piece another mod draws itself (Artifacts, Mekanism, GeckoLib): arm names the stack,
 * wrap swaps the mod's mesh buffer for one that also feeds the glint types and a silhouette recorder, flush queues
 * the ring. One instance per mod, render thread only. Vanilla types only, so there is no mod dep.
 */
public final class WornGlintTee {

    private final CustomGlintRenderer.GlintSurface surface;
    private final GlintProfiler.Stat stat;
    @Nullable private ItemStack stack;
    @Nullable private LivingEntity wearer;

    private record Pending(EntityGlintRender.CapturingModelConsumer recorder, ResourceLocation texture) {}

    private final List<Pending> pending = new ArrayList<>();
    // Recorders flush has emptied, for the next draw, instead of a new 16 KB recorder per draw per frame.
    private final List<EntityGlintRender.CapturingModelConsumer> spare = new ArrayList<>();
    private final List<VertexConsumer> buffers = new ArrayList<>();

    // By name, for a mod's interface this compat can't reference.
    public static boolean implementsNamed(@Nullable Class<?> type, String name) {
        if (type == null) return false;
        if (type.getName().equals(name)) return true;
        for (Class<?> i : type.getInterfaces()) if (implementsNamed(i, name)) return true;
        return implementsNamed(type.getSuperclass(), name);
    }

    // surface has to match the depth the mod's own RenderType writes, not what the piece is called: see the note on
    // each mod's holder class.
    public WornGlintTee(CustomGlintRenderer.GlintSurface surface, GlintProfiler.Stat stat) {
        this.surface = surface;
        this.stat = stat;
        // A render that threw past its RETURN would otherwise stay armed and wrap whatever is drawn next, and
        // a mod that never disarms (GeckoLib has no single point to do it) would hold its last wearer, and
        // through it the level, after the player has left the world.
        CustomGlintRenderer.additionalFrameStart.add(this::disarm);
    }

    // Glints and rings in the world and on a figure in a screen alike; a figure's ring comes from the GUI drain
    // (GlowOutlineRenderer.figureInGui). The glint was once world-only, after the inventory preview stretched a
    // GeckoLib glint into a giant projected ray (2026-07). That left figures with no glint at all: the armor layer's
    // re-render can't reach these meshes (GeoArmorRenderer.renderToBuffer drops the buffer it is handed). None of the
    // three renderers draws item icons, and 1.21.1 glints figures through its tee.
    // wearer may be null; the glint still draws, the glow ring needs one.
    public void arm(@Nullable LivingEntity wearer, ItemStack stack) {
        this.stack = stack;
        this.wearer = wearer;
    }

    public void armWornPiece(@Nullable LivingEntity wearer, ItemStack stack) {
        CustomGlintRenderer.beginWornPiece();
        arm(wearer, stack);
    }

    public void disarm() {
        stack = null;
        wearer = null;
    }

    public boolean isArmed() {
        return stack != null;
    }

    /** The buffer the mod should draw its mesh into: {@code base} plus every glint layer of the armed stack
     *  and, when it glows, a silhouette recorder. {@code base} itself when nothing is armed or the stack has
     *  neither.
     *
     *  <p>{@code source} and {@code type} are where {@code base} came from, when the caller knows: asking the
     *  main source for the glint layers ended the mesh's own buffer if it came from there too, so it is asked
     *  for again. {@code type} also names the texture the glow silhouette traces against, so cutout holes
     *  don't outline. */
    public VertexConsumer wrap(VertexConsumer base, @Nullable MultiBufferSource source, @Nullable RenderType type) {
        ItemStack armed = stack;
        if (armed == null || armed.isEmpty()) return base;
        if (CustomGlintRenderer.isInShadowPass()) return base;
        CustomGlint.Data glint = CustomGlint.readCached(armed);
        boolean glowing = wearer != null && type != null && CustomGlint.isGlowing(armed);
        if (glint == null && !glowing) return base;

        long started = GlintProfiler.begin();
        List<VertexConsumer> list = buffers;
        list.clear();
        list.add(base);
        if (glint != null) {
            MultiBufferSource main = Minecraft.getInstance().renderBuffers().bufferSource();
            List<RenderType> layers = CustomGlintRenderer.glintTypes(glint, surface);
            CustomGlintRenderer.addGlintBuffers(main, layers, list);
            if (list.size() > 1 && source != null && type != null) list.set(0, CustomGlintRenderer.rebegin(source, type));
        }
        if (glowing) {
            EntityGlintRender.CapturingModelConsumer recorder =
                    spare.isEmpty() ? new EntityGlintRender.CapturingModelConsumer() : spare.remove(spare.size() - 1);
            recorder.reset();
            pending.add(new Pending(recorder, GlowOutlineRenderer.resolveRenderTypeTexture(type)));
            list.add(recorder);
        }
        VertexConsumer combined = CustomGlintRenderer.combine(list);
        list.clear();
        GlintProfiler.end(stat, started);
        return combined != null ? combined : base;
    }

    // One ring under the wearer and CAT_ARMOR, so it joins the body ring. A mod that may draw the same piece again
    // before naming another passes disarm false.
    public void flush(boolean disarm) {
        ItemStack armed = stack;
        LivingEntity entity = wearer;
        if (disarm) disarm();
        if (pending.isEmpty()) return;
        try {
            if (armed == null || entity == null) return;
            int color = CustomGlintRenderer.resolveGlowColor(armed);
            for (Pending p : pending) {
                if (p.recorder().count > 0 && p.texture() != null) {
                    EntityGlintRender.queueCapture(p.recorder(), p.texture(), color, entity, GlowOutlineRenderer.CAT_ARMOR);
                }
            }
        } finally {
            // queueCapture copied what each one held
            for (Pending p : pending) spare.add(p.recorder());
            pending.clear();
        }
    }

    public void flushWornPiece() {
        try {
            flush(true);
        } finally {
            CustomGlintRenderer.endWornPiece();
        }
    }
}
