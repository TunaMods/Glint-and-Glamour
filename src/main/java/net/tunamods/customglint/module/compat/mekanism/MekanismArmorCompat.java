package net.tunamods.customglint.module.compat.mekanism;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.tunamods.customglint.module.compat.CompatGate;
import net.tunamods.customglint.module.compat.mekanism.client.MekanismArmorGlint;

/** The Hazmat suit is plain vanilla armor and glints through the core path, so nothing here covers it. */
public final class MekanismArmorCompat {
    private MekanismArmorCompat() {}

    static final String MOD_ID = "mekanism";

    public static void register() {
        if (!CompatGate.enable(MOD_ID, "Mekanism special-armor compat enabled")) return;
        DistExecutor.safeRunWhenOn(Dist.CLIENT, () -> MekanismArmorGlint::wire);
    }
}
