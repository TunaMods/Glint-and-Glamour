package net.tunamods.customglint.module.advancement;

import net.minecraft.advancements.CriteriaTriggers;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;

/**
 * 1.20.1 has no TRIGGER_TYPE DeferredRegister (that's 1.20.2+), so these go straight into {@link CriteriaTriggers}
 * (made public by the access transformer), once, in common setup.
 */
public final class ModTriggers {
    private ModTriggers() {}

    public static EightColorTrimTrigger EIGHT_COLOR_TRIM;
    public static LayeredTrimTrigger LAYERED_TRIM;
    public static EightLayerTrimTrigger EIGHT_LAYER_TRIM;
    public static EightByEightTrimTrigger EIGHT_BY_EIGHT_TRIM;
    public static DesignsCollectedTrigger DESIGNS_COLLECTED;

    public static void register() {
        EIGHT_COLOR_TRIM    = CriteriaTriggers.register(new EightColorTrimTrigger());
        LAYERED_TRIM        = CriteriaTriggers.register(new LayeredTrimTrigger());
        EIGHT_LAYER_TRIM    = CriteriaTriggers.register(new EightLayerTrimTrigger());
        EIGHT_BY_EIGHT_TRIM = CriteriaTriggers.register(new EightByEightTrimTrigger());
        DESIGNS_COLLECTED   = CriteriaTriggers.register(new DesignsCollectedTrigger());
    }

    public static void triggerTrimMilestones(ServerPlayer player, ItemStack trim) {
        if (GlintTrimItem.getColors(trim).length >= CustomGlint.MAX_COLORS_PER_LAYER) EIGHT_COLOR_TRIM.trigger(player);
        CustomGlint.Data data = CustomGlint.read(trim);
        int layers = data != null ? data.layers().length : 0;
        if (layers >= 2) LAYERED_TRIM.trigger(player);
        if (layers >= CustomGlint.MAX_LAYERS) EIGHT_LAYER_TRIM.trigger(player);
        if (EightByEightTrimTrigger.matches(data)) EIGHT_BY_EIGHT_TRIM.trigger(player);
    }
}
