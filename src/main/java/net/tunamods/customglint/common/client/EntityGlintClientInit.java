package net.tunamods.customglint.common.client;

import net.minecraft.client.Minecraft;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.LivingEntity;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.EntityLeaveLevelEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.tunamods.customglint.common.CustomGlint;

import java.util.UUID;

/**
 * Client-side init for entity glints. Installs an instance-resolver hook on
 * {@link EntityGlintRender} that reads from the per-instance sync cache, and clears the cache on
 * logout. Invoked from {@code CustomGlintApiMod} on the client dist.
 *
 * Resolution order on the client:
 *  1. {@link EntityGlintCache}, populated by server broadcasts and start-tracking.
 *  2. Fallback: the entity's persistent NBT directly. Covers client-side mutations, entities
 *     reconstructed from saved NBT (capture/release mods, replay), and previews: anywhere the
 *     server packet path didn't run. On miss-with-NBT we populate the cache so the next frame
 *     hits the fast path; subsequent server broadcasts overwrite as expected.
 */
public final class EntityGlintClientInit {
    private EntityGlintClientInit() {}

    public static void run() {
        EntityGlintRender.instanceResolver = entity -> {
            UUID id = entity.getUUID();
            EntityGlintCache.Entry e = EntityGlintCache.get(id);
            if (e != null) return e.resolution;
            if (!CustomGlint.hasEntity(entity)) return null;
            CompoundTag tag = CustomGlint.entityGlintTag(entity);
            if (tag.isEmpty()) return null;
            EntityGlintCache.put(id, tag);
            e = EntityGlintCache.get(id);
            return e == null ? null : e.resolution;
        };
        MinecraftForge.EVENT_BUS.register(EntityGlintClientInit.class);
    }

    // Client half of GlintEntitySyncPacket. Here, not in the packet class, so that class has no client import
    // and loads on a dedicated server.
    public static void applySync(int entityId, CompoundTag glintTag) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        if (!(mc.level.getEntity(entityId) instanceof LivingEntity le)) return;
        CustomGlint.writeEntityTag(le, glintTag);
        EntityGlintCache.put(le.getUUID(), glintTag);
    }

    @SubscribeEvent
    public static void onLeaveLevel(ClientPlayerNetworkEvent.LoggingOut event) {
        EntityGlintCache.clear();
    }

    /** Evict per-entity cache entries as their entities leave the client level, so the UUID→glint map
     *  stays bounded by currently-loaded entities instead of growing for the whole session. A re-tracked
     *  entity is repopulated by the resolver fallback / next server broadcast. */
    @SubscribeEvent
    public static void onEntityLeave(EntityLeaveLevelEvent event) {
        if (event.getLevel().isClientSide() && event.getEntity() instanceof LivingEntity le)
            EntityGlintCache.remove(le.getUUID());
    }
}
