package net.tunamods.customglint.module.advancement;

import net.minecraft.advancements.triggers.CriterionTrigger;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.tunamods.customglint.common.CustomGlint;

import javax.annotation.Nullable;
import java.util.function.Supplier;

import static net.tunamods.customglint.CustomGlintMod.MOD_ID;

public final class ModTriggers {
    private ModTriggers() {}

    public static final DeferredRegister<CriterionTrigger<?>> TRIGGERS =
            DeferredRegister.create(Registries.TRIGGER_TYPE, MOD_ID);

    public static final Supplier<EightColorTrimTrigger> EIGHT_COLOR_TRIM =
            TRIGGERS.register("eight_color_trim", EightColorTrimTrigger::new);

    public static final Supplier<LayeredTrimTrigger> LAYERED_TRIM =
            TRIGGERS.register("layered_trim", LayeredTrimTrigger::new);

    public static final Supplier<EightLayerTrimTrigger> EIGHT_LAYER_TRIM =
            TRIGGERS.register("eight_layer_trim", EightLayerTrimTrigger::new);

    public static final Supplier<EightByEightTrimTrigger> EIGHT_BY_EIGHT_TRIM =
            TRIGGERS.register("eight_by_eight_trim", EightByEightTrimTrigger::new);

    public static final Supplier<DesignsCollectedTrigger> DESIGNS_COLLECTED =
            TRIGGERS.register("designs_collected", DesignsCollectedTrigger::new);

    // For a Glint Trim just made. colors is how many colors its config (the active layer) holds.
    public static void triggerTrimMilestones(ServerPlayer sp, int colors, @Nullable CustomGlint.Data data) {
        if (colors >= CustomGlint.MAX_COLORS_PER_LAYER) EIGHT_COLOR_TRIM.get().trigger(sp);
        int layers = data != null ? data.layers().length : 0;
        if (layers >= 2) LAYERED_TRIM.get().trigger(sp);
        if (layers >= CustomGlint.MAX_LAYERS) EIGHT_LAYER_TRIM.get().trigger(sp);
        if (EightByEightTrimTrigger.matches(data)) EIGHT_BY_EIGHT_TRIM.get().trigger(sp);
    }

    public static void register(IEventBus modEventBus) {
        TRIGGERS.register(modEventBus);
    }
}
