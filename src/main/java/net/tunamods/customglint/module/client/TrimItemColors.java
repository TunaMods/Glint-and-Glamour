package net.tunamods.customglint.module.client;

import net.minecraft.world.item.ItemStack;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterColorHandlersEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.tunamods.customglint.CustomGlintMod;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.GlowTrimItem;
import net.tunamods.customglint.module.item.ModItems;

@Mod.EventBusSubscriber(modid = CustomGlintMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.MOD, value = Dist.CLIENT)
public final class TrimItemColors {
    private TrimItemColors() {}

    // Vanilla asks a tint handler once per tinted quad, and a flat item model is around a hundred of those. The
    // answer is the same for every quad of one icon, so the last stack's is kept for the rest of the frame.
    private static ItemStack lastStack;
    private static int lastFrame = -1, lastTint;

    // Explicit glow colours win. Without them a Glow Trim uses its own colours, and a Glint Trim's auto glow follows
    // layer 1's glint colours (never the focused-layer editing colours the flat getColors returns).
    private static int glowTint(ItemStack stack, boolean glintTrim) {
        int frame = CustomGlintRenderer.glintFrame();
        if (stack == lastStack && frame == lastFrame) return lastTint;
        GlintProfiler.count(GlintProfiler.Stat.TRIM_TINT);
        int[] glow = CustomGlint.getGlowColors(stack);
        if (glow.length == 0) glow = glintTrim ? GlintTrimItem.getBaseLayerColorsCached(stack) : GlowTrimItem.getColors(stack);
        int tint = glow.length == 0 ? 0xFFFFFFFF
                : 0xFF000000 | (CustomGlintRenderer.computeAnimatedGlowColor(glow,
                        CustomGlint.getGlowSpeed(stack), CustomGlint.getGlowInterpolate(stack)) & 0xFFFFFF);
        lastStack = stack;
        lastFrame = frame;
        lastTint = tint;
        return tint;
    }

    @SubscribeEvent
    public static void onRegisterItemColors(RegisterColorHandlersEvent.Item event) {
        // Only the white outline (layer1 / tintindex 1, texture glow_glint_trim_edge) is recoloured; the grey
        // body (layer0 / tintindex 0) stays untinted (returns white = the identity multiply). A single multiply
        // over the whole sprite would darken the grey body toward the glow colour.
        event.register((stack, tintIndex) -> {
            if (tintIndex != 1) return 0xFFFFFFFF;
            return glowTint(stack, false);
        }, ModItems.GLOW_TRIM.get());
        event.register((stack, tintIndex) -> {
            // The glowing trim uses the single-layer glint_trim_glow model (layer0 / tintindex 0, the combined
            // glow_glint_trim sprite), so tint that layer, not tintindex 1. A two-layer body/edge model would
            // double-render the edge under the Glint Table preview (which composites its own glow overlay).
            if (tintIndex != 0) return 0xFFFFFFFF;
            if (!GlintTrimItem.isGlowing(stack)) return 0xFFFFFFFF;
            return glowTint(stack, true);
        }, ModItems.GLINT_TRIM.get());
    }
}
