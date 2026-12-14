package net.tunamods.customglint.module.compat.iceandfire;

import net.minecraft.world.item.ItemStack;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

/** IaF keeps hippogryph and hippocampus armor in a SimpleContainer that doesn't sync (only the armor tier does), so
 *  the client gets the stack through GlintMountArmorSyncPacket. */
public final class MountArmorCache {
    // Keyed by the int itself: the armor layers look a mount up every frame, and an Integer key boxed each one.
    // Synchronized because the sync packet fills it off the render thread.
    private static final Int2ObjectMap<ItemStack> CACHE = Int2ObjectMaps.synchronize(new Int2ObjectOpenHashMap<>());
    private MountArmorCache() {}

    public static void put(int entityId, ItemStack stack) {
        if (stack == null || stack.isEmpty()) CACHE.remove(entityId);
        else CACHE.put(entityId, stack);
    }

    public static ItemStack get(int entityId) {
        ItemStack s = CACHE.get(entityId);
        return s == null ? ItemStack.EMPTY : s;
    }

    public static void remove(int entityId) { CACHE.remove(entityId); }
    public static void clear() { CACHE.clear(); }
}
