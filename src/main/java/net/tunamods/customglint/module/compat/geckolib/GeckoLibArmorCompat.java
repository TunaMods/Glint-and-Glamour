package net.tunamods.customglint.module.compat.geckolib;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.tunamods.customglint.module.compat.CompatGate;
import net.tunamods.customglint.module.compat.geckolib.client.GeckoArmorGlint;

/** Covers any mod whose worn armor renders through GeckoLib's GeoArmorRenderer (Iron's Spells 'n Spellbooks, Ars Nouveau). */
public final class GeckoLibArmorCompat {
    private GeckoLibArmorCompat() {}

    static final String MOD_ID = "geckolib";

    public static void register() {
        if (!CompatGate.enable(MOD_ID, "GeckoLib armor compat enabled")) return;
        DistExecutor.safeRunWhenOn(Dist.CLIENT, () -> GeckoArmorGlint::wire);
    }
}
