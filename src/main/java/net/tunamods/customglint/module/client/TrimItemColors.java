package net.tunamods.customglint.module.client;

import net.minecraft.world.item.ItemStack;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.RegisterColorHandlersEvent;
import net.tunamods.customglint.CustomGlintMod;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.GlowTrimItem;
import net.tunamods.customglint.module.item.ModItems;

/**
 * Item colour handlers for the two trim items. Both tint only tintIndex 0 (the glowing edge layer of the
 * model) and leave every other tint index white, so the trim's base art is untouched.
 */
@EventBusSubscriber(modid = CustomGlintMod.MOD_ID, bus = EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
public final class TrimItemColors {
    private TrimItemColors() {}

    // Vanilla asks a tint handler once per tinted quad (Sodium's own encoder only takes over for a builder it writes,
    // which a glinted icon isn't), and a flat item model is around thirty of those. The answer is the same for every
    // quad of one icon, so the last stack's is kept for the rest of the frame. Render thread only.
    private static ItemStack lastStack;
    private static int lastFrame = -1, lastTint;

    // TRIM_TINT counts the tints asked for past the tint-index and glowing checks, cached or not.
    private static int glowTint(ItemStack stack, boolean glintTrim) {
        int frame = CustomGlintRenderer.glintFrame();
        if (stack == lastStack && frame == lastFrame) return lastTint;
        GlintProfiler.count(GlintProfiler.Stat.TRIM_TINT);
        int tint = glintTrim ? glintTrimTint(stack) : glowTrimTint(stack);
        lastStack = stack;
        lastFrame = frame;
        lastTint = tint;
        return tint;
    }

    // The authoritative glow colours (the glowColors component) win: the Glint Table live preview and the print/recipe
    // both write them via CustomGlint.setGlowColors, where the trim's own colours tag isn't set (so reading only that
    // tag left the preview edge untinted white). Fall back to the trim's own storage so a bare Glow Trim item still
    // tints. Animate on the same GAME clock as the outline ring but at phase 0 (the ring runs at
    // GLOW_RING_PHASE_OFFSET), so the tinted edge sits a stable half-step behind the ring (edge red while the ring is
    // blue and back) instead of drifting.
    private static int glowTrimTint(ItemStack stack) {
        int[] colors = CustomGlint.getGlowColors(stack);
        if (colors.length == 0) colors = GlowTrimItem.getColors(stack);
        if (colors.length == 0) return 0xFFFFFFFF;
        return 0xFF000000 | (CustomGlintRenderer.computeAnimatedGlowColor(colors,
                CustomGlint.getGlowSpeed(stack), CustomGlint.getGlowInterpolate(stack)) & 0xFFFFFF);
    }

    // Resolve the glow tint like the outline (explicit glow colours, else glint layer 0) but at phase 0, so the tinted
    // edge sits a stable half-step (GLOW_RING_PHASE_OFFSET) behind the ring: same clock per branch as the ring, so the
    // two show different colours at once without drifting.
    private static int glintTrimTint(ItemStack stack) {
        return 0xFF000000 | (CustomGlintRenderer.resolveGlowColorTint(stack) & 0xFFFFFF);
    }

    @SubscribeEvent
    public static void onRegisterItemColors(RegisterColorHandlersEvent.Item event) {
        event.register((stack, tintIndex) -> tintIndex != 0 ? 0xFFFFFFFF : glowTint(stack, false),
                ModItems.GLOW_TRIM.get());
        event.register((stack, tintIndex) -> tintIndex != 0 || !GlintTrimItem.isGlowing(stack)
                ? 0xFFFFFFFF : glowTint(stack, true), ModItems.GLINT_TRIM.get());
    }
}
