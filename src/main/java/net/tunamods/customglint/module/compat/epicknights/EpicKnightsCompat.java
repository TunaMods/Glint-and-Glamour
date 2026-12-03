package net.tunamods.customglint.module.compat.epicknights;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.tunamods.customglint.module.compat.CompatGate;

/** Client wiring goes through EpicKnightsClientCompat, so a dedicated server never loads the renderer. */
public final class EpicKnightsCompat {
    private EpicKnightsCompat() {}

    static final String MOD_ID = "magistuarmory";

    public static void register() {
        if (!CompatGate.enable(MOD_ID, "Epic Knights compat enabled")) return;
        DistExecutor.safeRunWhenOn(Dist.CLIENT, () -> EpicKnightsClientCompat::wire);
    }
}
