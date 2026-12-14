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
 * The resolver reads {@link EntityGlintCache} first, then the entity's own persistent NBT. That covers
 * client-side changes, entities rebuilt from saved NBT (capture mods, replays) and previews: anywhere the server
 * packet never ran. A hit there fills the cache for the next frame.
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

    // Keeps the cache bounded by loaded entities. A re-tracked entity is filled again by the resolver fallback or
    // the next broadcast.
    @SubscribeEvent
    public static void onEntityLeave(EntityLeaveLevelEvent event) {
        if (event.getLevel().isClientSide() && event.getEntity() instanceof LivingEntity le)
            EntityGlintCache.remove(le.getUUID());
    }
}
