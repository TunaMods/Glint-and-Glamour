package net.tunamods.customglint.module.compat;

import net.minecraftforge.fml.ModList;
import net.tunamods.customglint.CustomGlintMod;

public final class CompatGate {
    private CompatGate() {}

    public static boolean enable(String modId, String message) {
        if (!ModList.get().isLoaded(modId)) return false;
        CustomGlintMod.LOGGER.info("[customglint] {}", message);
        return true;
    }
}
