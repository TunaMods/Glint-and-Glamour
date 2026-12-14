package net.tunamods.customglint.module.compat.iceandfire;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.EntityLeaveLevelEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.fml.ModList;
import net.tunamods.customglint.module.compat.CompatGate;

/**
 * Client setup goes through {@link IceAndFireClientCompat} behind DistExecutor, so nothing client-only resolves on a
 * dedicated server. The mount-armor sync listeners run on both sides: the server sends a mount's armor when a player
 * starts tracking it.
 */
public final class IceAndFireCompat {
    private IceAndFireCompat() {}

    static final String MOD_ID = "iceandfire";
    static final String HIPPOGRYPH_CLASS  = "com.github.alexthe666.iceandfire.entity.EntityHippogryph";
    static final String HIPPOCAMPUS_CLASS = "com.github.alexthe666.iceandfire.entity.EntityHippocampus";

    public static void register() {
        // Hippogryphs and hippocampi only exist with the mod, so without it there is nothing to sync and no
        // reason to compare class names on every tracking start on every server.
        if (!ModList.get().isLoaded(MOD_ID)) return;
        CompatGate.enable(MOD_ID, "Ice and Fire compat enabled");

        DistExecutor.safeRunWhenOn(Dist.CLIENT, () -> IceAndFireClientCompat::run);

        MinecraftForge.EVENT_BUS.addListener(IceAndFireCompat::onStartTracking);
        MinecraftForge.EVENT_BUS.addListener(IceAndFireCompat::onEntityLeave);
    }

    private static void onStartTracking(PlayerEvent.StartTracking event) {
        Entity target = event.getTarget();
        String cls = target.getClass().getName();
        String field;
        if (cls.equals(HIPPOGRYPH_CLASS))      field = "hippogryphInventory";
        else if (cls.equals(HIPPOCAMPUS_CLASS)) field = "inventory";
        else return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        ItemStack stack = MountArmorSync.readArmorStack(target, field);
        MountArmorSync.sendTo(sp, target, stack);
    }

    private static void onEntityLeave(EntityLeaveLevelEvent event) {
        if (!event.getLevel().isClientSide) return;
        Entity e = event.getEntity();
        String cls = e.getClass().getName();
        if (cls.equals(HIPPOGRYPH_CLASS) || cls.equals(HIPPOCAMPUS_CLASS)) {
            MountArmorCache.remove(e.getId());
        }
    }
}
