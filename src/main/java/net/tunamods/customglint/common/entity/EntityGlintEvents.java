package net.tunamods.customglint.common.entity;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.network.PacketDistributor;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.network.ApiNetworking;
import net.tunamods.customglint.common.network.GlintEntitySyncPacket;

/**
 * Server-side wiring for per-instance entity glints.
 *
 * <ul>
 *   <li>On start-tracking: push the entity's current glint tag to the new viewer so the client
 *   cache is seeded before the next render.</li>
 *   <li>{@link #broadcast(LivingEntity)}: invoked after any server-side mutation; sends to all
 *   players tracking the entity.</li>
 * </ul>
 *
 * Server-safe: no client classes referenced.
 */
public final class EntityGlintEvents {
    private EntityGlintEvents() {}

    @SubscribeEvent
    public static void onStartTracking(PlayerEvent.StartTracking event) {
        Entity target = event.getTarget();
        if (!(target instanceof LivingEntity le)) return;
        if (!CustomGlint.hasEntity(le)) return;
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        CompoundTag tag = CustomGlint.entityGlintTag(le);
        ApiNetworking.CHANNEL.send(PacketDistributor.PLAYER.with(() -> sp),
                new GlintEntitySyncPacket(le.getId(), tag));
    }

    // A player's glint lives at the top level of their persistent data, which Forge doesn't carry over to the new
    // player entity on respawn or on the way back from the End. The new entity is tracked afresh, which re-sends
    // it to everyone watching.
    @SubscribeEvent
    public static void onPlayerClone(PlayerEvent.Clone event) {
        if (!CustomGlint.hasEntity(event.getOriginal())) return;
        CustomGlint.writeEntityTag(event.getEntity(), CustomGlint.entityGlintTag(event.getOriginal()));
    }

    // A player does not track themselves, so nothing above ever sends them their own glint. Their client also
    // builds a new player entity on login, respawn and dimension change, and drops what the old one cached.
    @SubscribeEvent
    public static void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) { sendOwn(event.getEntity()); }

    @SubscribeEvent
    public static void onPlayerRespawn(PlayerEvent.PlayerRespawnEvent event) { sendOwn(event.getEntity()); }

    @SubscribeEvent
    public static void onPlayerChangedDimension(PlayerEvent.PlayerChangedDimensionEvent event) { sendOwn(event.getEntity()); }

    private static void sendOwn(Entity player) {
        if (!(player instanceof ServerPlayer sp) || !CustomGlint.hasEntity(sp)) return;
        ApiNetworking.CHANNEL.send(PacketDistributor.PLAYER.with(() -> sp),
                new GlintEntitySyncPacket(sp.getId(), CustomGlint.entityGlintTag(sp)));
    }

    public static void broadcast(LivingEntity entity) {
        if (entity.level().isClientSide) return;
        CompoundTag tag = CustomGlint.entityGlintTag(entity);
        // AND_SELF: a player whose own glint changed has to hear of it too. For any other entity it is the same set.
        ApiNetworking.CHANNEL.send(PacketDistributor.TRACKING_ENTITY_AND_SELF.with(() -> entity),
                new GlintEntitySyncPacket(entity.getId(), tag));
    }
}
