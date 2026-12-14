package net.tunamods.customglint.module.compat.immersivearmors;

import net.tunamods.customglint.module.compat.CompatGate;

public final class ImmersiveArmorsCompat {
    private ImmersiveArmorsCompat() {}

    static final String MOD_ID = "immersive_armors";

    public static void register() {
        CompatGate.enable(MOD_ID, "Immersive Armors compat enabled");
    }
}
