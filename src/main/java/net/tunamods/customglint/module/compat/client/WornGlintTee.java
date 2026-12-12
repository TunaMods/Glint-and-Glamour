package net.tunamods.customglint.module.compat.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexMultiConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.client.extensions.common.IClientItemExtensions;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A worn piece another mod draws itself, never through the vanilla armor layer: arm the tee for the span of that
 * draw, {@link #wrap} each buffer the draw takes so the same mesh also feeds the piece's glint types and, when it
 * glows (or, under a shader pack, has a chromatic layer), a silhouette recorder, then {@link #flush} at the draw's
 * RETURN to queue the recorded silhouettes as one ring keyed on the wearer + {@code CAT_ARMOR}, so it folds into the
 * body ring. The captured vertices are camera-relative (the pose is baked in), so no model-view matrix is threaded
 * through. Vanilla types only, so no dependency on the mods it serves.
 */
public final class WornGlintTee {

    // Artifacts (ArtifactRenderer.render, buffers from getFoilBuffer) and Mekanism's special armor
    // (ICustomArmor.render, buffers from getFoilBufferDirect) draw entityCutoutNoCull, no polygon offset.
    public static final WornGlintTee ARTIFACTS = new WornGlintTee(false, GlintProfiler.Stat.COMPAT_ARTIFACTS);
    public static final WornGlintTee MEKANISM = new WornGlintTee(false, GlintProfiler.Stat.COMPAT_MEKANISM);
    // GeckoLib armor draws armorCutoutNoCull, which carries VIEW_OFFSET_Z_LAYERING.
    public static final WornGlintTee GECKOLIB = new WornGlintTee(true, GlintProfiler.Stat.COMPAT_GECKOLIB);

    private static final WornGlintTee[] ALL = { ARTIFACTS, MEKANISM, GECKOLIB };

    static final String GEO_ITEM = "software.bernie.geckolib.animatable.GeoItem";
    private static final String SPECIAL_GEAR = "mekanism.client.render.armor.ISpecialGear";
    private static final Map<Item, Boolean> GEO_ARMOR = new ConcurrentHashMap<>();
    private static final Map<Item, Boolean> SPECIAL = new ConcurrentHashMap<>();
    private static final String IMMERSIVE_ITEM = "immersive_armors.item.ExtendedArmorItem";
    private static final Map<Item, Boolean> IMMERSIVE = new ConcurrentHashMap<>();

    // Client setup. Armor another mod draws itself is glinted and ringed inside that draw, so the vanilla armor layer
    // leaves it alone. Its re-render of a GeckoLib piece ran the Geo render again, which the tee caught as well; on a
    // Mekanism piece it glinted a plain armor model no Mekanism piece is drawn with.
    public static void wireArmorLayerSkips() {
        if (ModList.get().isLoaded("geckolib")) {
            CustomGlintRenderer.addArmorGlintedElsewhere(stack -> GEO_ARMOR.computeIfAbsent(stack.getItem(),
                    item -> implementsNamed(item.getClass(), GEO_ITEM)));
        }
        if (ModList.get().isLoaded("mekanism")) {
            CustomGlintRenderer.addArmorGlintedElsewhere(stack -> SPECIAL.computeIfAbsent(stack.getItem(),
                    item -> implementsNamed(IClientItemExtensions.of(item).getClass(), SPECIAL_GEAR)));
        }
        // Immersive Armors draws its pieces itself (ArmorPieceMixin glints them) and cancels NeoForge's six-argument
        // renderArmorPiece, which on 1.21.1 nothing calls, so the vanilla layer still ran for every piece: a second
        // glint on a model it doesn't draw, and its glint types in Iris's ordering graph (3.2 MB a frame, JFR).
        if (ModList.get().isLoaded("immersive_armors")) {
            CustomGlintRenderer.addArmorGlintedElsewhere(stack -> IMMERSIVE.computeIfAbsent(stack.getItem(),
                    item -> implementsNamed(item.getClass(), IMMERSIVE_ITEM)));
        }
    }

    // By name, for a mod's interface this compat can't reference.
    public static boolean implementsNamed(@Nullable Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            if (c.getName().equals(name)) return true;
            for (Class<?> i : c.getInterfaces()) if (implementsNamed(i, name)) return true;
        }
        return false;
    }

    // true: the worn-armor glint types (EQUAL + VIEW_OFFSET_Z_LAYERING); false: the entity ones (EQUAL, NO_LAYERING).
    // The glint has to test against the depth the piece itself wrote, or it vanishes.
    private final boolean viewOffset;
    private final ThreadLocal<ItemStack> stack = new ThreadLocal<>();
    private final ThreadLocal<LivingEntity> entity = new ThreadLocal<>();
    private final ThreadLocal<List<Pending>> pending = ThreadLocal.withInitial(ArrayList::new);

    private record Pending(EntityGlintRender.CapturingModelConsumer cap, ResourceLocation tex) {}

    private final GlintProfiler.Stat stat;

    private WornGlintTee(boolean viewOffset, GlintProfiler.Stat stat) {
        this.stat = stat;
        this.viewOffset = viewOffset;
    }

    /** Every buffer the draw takes until {@link #flush} belongs to this piece. */
    public void arm(@Nullable LivingEntity wearer, ItemStack piece) {
        stack.set(piece);
        entity.set(wearer);
    }

    /** {@link #arm} for a piece drawn through entity_* types on the wearer's buffer (Mekanism, Artifacts), which keeps
     *  the wearer's body glint off it until {@link #flushWornPiece}. */
    public void armWornPiece(@Nullable LivingEntity wearer, ItemStack piece) {
        CustomGlintRenderer.beginWornPiece();
        arm(wearer, piece);
    }

    public void flushWornPiece() {
        try {
            flush(true);
        } finally {
            CustomGlintRenderer.endWornPiece();
        }
    }

    public boolean isArmed() {
        return stack.get() != null;
    }

    /** {@code base} plus the piece's glint types and, when needed, a recorder, all fed by one walk. {@code base}
     *  itself when the piece has neither glint nor glow. {@code rt} is the type {@code base} draws, whose texture
     *  the silhouette traces. */
    public VertexConsumer wrap(VertexConsumer base, RenderType rt) {
        ItemStack piece = stack.get();
        if (piece == null || piece.isEmpty() || CustomGlintRenderer.isInShadowPass()) return base;
        CustomGlint.Data glint = CustomGlint.readForRender(piece);
        boolean capture = EntityGlintRender.needsArmorCapture(piece);
        if (glint == null && !capture) return base;
        long started = GlintProfiler.begin();
        try {
            return fan(base, rt, glint, capture);
        } finally {
            GlintProfiler.end(stat, started);
        }
    }

    // fan's buffers, reused: a new list grew per worn piece per draw (JFR, Artifacts). Empty between calls; fan only
    // asks for buffers and combines them, it never draws, so it can't run inside itself. Render thread only.
    private static final List<VertexConsumer> FAN = new ArrayList<>();

    private VertexConsumer fan(VertexConsumer base, RenderType rt, @Nullable CustomGlint.Data glint, boolean capture) {
        try {
            return fanInto(FAN, base, rt, glint, capture);
        } finally {
            FAN.clear();
        }
    }

    private VertexConsumer fanInto(List<VertexConsumer> list, VertexConsumer base, RenderType rt,
                                   @Nullable CustomGlint.Data glint, boolean capture) {
        MultiBufferSource source = Minecraft.getInstance().renderBuffers().bufferSource();
        list.add(base);
        if (glint != null) {
            boolean pack = CustomGlintRenderer.irisOverridesShaders();
            CustomGlint.Layer[] layers = glint.layers();
            for (int layerIdx = 0; layerIdx < layers.length; layerIdx++) {
                if (CustomGlint.isChromatic(layers[layerIdx])) {
                    // Under a pack chromatic is captured for the post-Iris overlay (see flush), not in-phase.
                    if (!pack) {
                        RenderType crt = viewOffset ? CustomGlintRenderer.forChromaticArmorGlint(glint, layerIdx)
                                : CustomGlintRenderer.forChromaticEntityGlint(glint, layerIdx);
                        if (crt != null) list.add(CustomGlintRenderer.glintBuffer(source, crt));
                    }
                    continue;
                }
                CustomGlintRenderer.fanLayerBuffers(list, source, glint, layerIdx, viewOffset
                        ? (l, c, i) -> CustomGlintRenderer.forArmorGlint(glint, l, c, i)
                        : (l, c, i) -> CustomGlintRenderer.forHorseArmorGlint(glint, l, c, i));
            }
        }
        if (capture) {
            EntityGlintRender.CapturingModelConsumer cap = EntityGlintRender.frameCapture();
            cap.chainEnd = true;
            pending.get().add(new Pending(cap, GlowOutlineRenderer.resolveRenderTypeTexture(rt)));
            list.add(cap);
        }
        VertexConsumer combined = CustomGlintRenderer.combine(list);
        return combined != null ? combined : base;
    }

    /** Queues what this draw recorded. {@code disarm} ends the span; GeckoLib keeps it, since its render layers
     *  draw the piece again after the first draw returns. */
    public void flush(boolean disarm) {
        List<Pending> list = pending.get();
        LivingEntity wearer = entity.get();
        ItemStack piece = stack.get();
        if (disarm) {
            stack.remove();
            entity.remove();
        }
        if (list.isEmpty()) return;
        long started = GlintProfiler.begin();
        try {
            if (wearer == null || piece == null) return;
            for (Pending p : list) {
                EntityGlintRender.flushArmorCapture(p.cap(), wearer, piece, p.tex(), GlowOutlineRenderer.CAT_ARMOR);
            }
        } finally {
            list.clear();
            GlintProfiler.end(stat, started);
        }
    }

    /** Leaving a world: an armed tee would otherwise keep its wearer, and through it the whole client level. */
    public static void clearAll() {
        for (WornGlintTee tee : ALL) {
            tee.stack.remove();
            tee.entity.remove();
            tee.pending.get().clear();
        }
    }
}
