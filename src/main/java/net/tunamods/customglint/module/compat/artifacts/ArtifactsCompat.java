package net.tunamods.customglint.module.compat.artifacts;

import net.tunamods.customglint.module.compat.CompatGate;

public final class ArtifactsCompat {
    private ArtifactsCompat() {}

    static final String MOD_ID = "artifacts";

    public static void register() {
        CompatGate.enable(MOD_ID, "Artifacts compat enabled");
    }
}
