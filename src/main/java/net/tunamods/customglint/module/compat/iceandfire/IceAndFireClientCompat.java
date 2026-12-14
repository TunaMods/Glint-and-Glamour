package net.tunamods.customglint.module.compat.iceandfire;

import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.common.MinecraftForge;

/**
 * Clears {@link MountArmorCache} on logout. Per-entity-leave eviction covers normal play, but a disconnect or
 * dimension change that doesn't fire EntityLeaveLevelEvent for every tracked mount would leave stale stacks under
 * reusable entity ids. Client only; the rendering is all in the mixins.
 */
public final class IceAndFireClientCompat {
    private IceAndFireClientCompat() {}

    public static void run() {
        MinecraftForge.EVENT_BUS.addListener(
                (ClientPlayerNetworkEvent.LoggingOut e) -> MountArmorCache.clear());
    }
}
