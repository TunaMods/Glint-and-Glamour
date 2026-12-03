package net.tunamods.customglint.module.compat.iceandfire;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.network.PacketDistributor;
import net.tunamods.customglint.module.network.GlintMountArmorSyncPacket;
import net.tunamods.customglint.module.network.ModNetworking;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Reflective, so there is no compileOnly dep on IaF. */
public final class MountArmorSync {
    private static final Map<Class<?>, Object> INV_FIELD_CACHE = new ConcurrentHashMap<>();
    private static final Object NO_FIELD = new Object();

    private MountArmorSync() {}

    // Slot 2 is IaF's mount-armor slot.
    public static ItemStack readArmorStack(Entity entity, String invFieldName) {
        Object f = INV_FIELD_CACHE.get(entity.getClass());
        if (f == null) {
            try {
                Field field = entity.getClass().getField(invFieldName);
                field.setAccessible(true);
                f = field;
            } catch (Throwable t) {
                f = NO_FIELD; // a renamed field is looked up once, not on every sync
            }
            INV_FIELD_CACHE.put(entity.getClass(), f);
        }
        if (f == NO_FIELD) return ItemStack.EMPTY;
        try {
            Container inv = (Container) ((Field) f).get(entity);
            return inv == null ? ItemStack.EMPTY : inv.getItem(2);
        } catch (Throwable t) {
            return ItemStack.EMPTY;
        }
    }

    /** Broadcasts to all players tracking the entity. */
    public static void broadcast(Entity entity, ItemStack stack) {
        if (entity.level().isClientSide) return;
        ModNetworking.CHANNEL.send(
                PacketDistributor.TRACKING_ENTITY.with(() -> entity),
                new GlintMountArmorSyncPacket(entity.getId(), stack));
    }

    /** Sends current state to a single newly-tracking player. */
    public static void sendTo(ServerPlayer player, Entity entity, ItemStack stack) {
        ModNetworking.CHANNEL.send(
                PacketDistributor.PLAYER.with(() -> player),
                new GlintMountArmorSyncPacket(entity.getId(), stack));
    }
}
