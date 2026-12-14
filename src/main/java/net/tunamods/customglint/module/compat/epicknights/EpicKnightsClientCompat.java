package net.tunamods.customglint.module.compat.epicknights;

import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.common.MinecraftForge;
import net.tunamods.customglint.common.client.CustomGlintRenderer;

/** Client-only, apart from EpicKnightsCompat so a dedicated server never loads the renderer. Clears EpicKnightsGlintRT's
 *  caches on logout: they key partly on the per-frame stencil slot, and reload cleanup doesn't cover a logout. */
public final class EpicKnightsClientCompat {
    private EpicKnightsClientCompat() {}

    public static void wire() {
        MinecraftForge.EVENT_BUS.addListener(
                (ClientPlayerNetworkEvent.LoggingOut e) -> EpicKnightsGlintRT.clearCaches());
    }
}
