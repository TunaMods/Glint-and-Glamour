package net.tunamods.customglint.module.compat.client;

import com.mojang.authlib.GameProfile;
import com.mojang.logging.LogUtils;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.fml.ModList;
import net.tunamods.customglint.common.client.GlintProfilerScreen;
import net.tunamods.customglint.common.client.GlintProfilerScreen.Variant;
import org.slf4j.Logger;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * The /glintprofile scenes for each installed supported mod. Content is found by registry name and reflection, so no
 * mod is needed to build.
 */
public final class CompatProfileScenes {
    private CompatProfileScenes() {}

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int MOBS = 12;
    // The core suite's own grid and drop counts, so a compat row reads against its core counterpart.
    private static final int GRID = GlintProfilerScreen.GRID_ITEMS;
    private static final int DROPS = GlintProfilerScreen.WORLD_DROPS;

    public static void register() {
        if (loaded("sophisticatedbackpacks")) backpacks();
        if (loaded("curios") && loaded("artifacts")) {
            curios("artifacts", "Artifacts in their Curios slots", item -> inNamespace(item, "artifacts"));
        }
        if (loaded("elytraslot")) elytraSlot();
    }

    private static boolean loaded(String modId) {
        return ModList.get().isLoaded(modId);
    }

    private static boolean inNamespace(Item item, String namespace) {
        return BuiltInRegistries.ITEM.getKey(item).getNamespace().equals(namespace);
    }

    private static List<Item> items(Predicate<Item> pick) {
        List<Item> out = new ArrayList<>();
        for (Item item : BuiltInRegistries.ITEM) if (pick.test(item)) out.add(item);
        return out;
    }

    private static List<ItemStack> repeat(List<Item> items, int count, Variant variant) {
        List<ItemStack> out = new ArrayList<>(count);
        if (items.isEmpty()) return out;
        for (int i = 0; i < count; i++) out.add(variant.item(items.get(i % items.size()), i));
        return out;
    }

    private static void backpacks() {
        Predicate<Item> pick = it -> inNamespace(it, "sophisticatedbackpacks")
                && BuiltInRegistries.ITEM.getKey(it).getPath().endsWith("backpack");
        GlintProfilerScreen.addCompatGrid("sophisticatedbackpacks", "backpacks (their own item renderer)",
                variant -> repeat(items(pick), GRID, variant));
        GlintProfilerScreen.addCompatWorld("sophisticatedbackpacks", DROPS + " dropped backpacks", false,
                (level, variant) -> {
                    List<Entity> out = new ArrayList<>();
                    for (ItemStack stack : repeat(items(pick), DROPS, variant)) {
                        out.add(new ItemEntity(level, 0.0, 0.0, 0.0, stack));
                    }
                    return out;
                });
    }

    // Curios: players that exist only on this client, in the world, wearing the items. Curios draws its render
    // layer for any player, so these show what the worn glint costs on other players in a server.
    private static void curios(String id, String note, Predicate<Item> pick) {
        GlintProfilerScreen.addCompatWorld(id, MOBS + " players with " + note, false, (level, variant) -> {
            List<Item> worn = items(pick);
            List<Entity> out = new ArrayList<>(MOBS);
            for (int i = 0; i < MOBS; i++) {
                // An empty name leaves nothing in the name tag.
                RemotePlayer player = new RemotePlayer(level, new GameProfile(UUID.randomUUID(), ""));
                if (equipCurios(player, worn, variant, i)) out.add(player);
            }
            return out;
        });
    }

    // Elytra Slot 3 keeps its elytra wherever its host for the side puts it (ElytraHosts.forSide): the player's
    // body slot, or a Curios slot with Curios installed. Players that exist only on this client, each with an
    // elytra there, set without the equip sound.
    private static void elytraSlot() {
        GlintProfilerScreen.addCompatWorld("elytraslot", MOBS + " players with an elytra in Elytra Slot's slot", false,
                (level, variant) -> {
                    List<Entity> out = new ArrayList<>(MOBS);
                    try {
                        Method hostFor = Class.forName("com.warwa.elytraslot.host.ElytraHosts")
                                .getMethod("forSide", Entity.class);
                        Method setElytra = Class.forName("com.warwa.elytraslot.host.ElytraHost")
                                .getMethod("set", Player.class, ItemStack.class, boolean.class);
                        for (int i = 0; i < MOBS; i++) {
                            RemotePlayer player = new RemotePlayer(level, new GameProfile(UUID.randomUUID(), ""));
                            setElytra.invoke(hostFor.invoke(null, player), player, variant.item(Items.ELYTRA, i), true);
                            out.add(player);
                        }
                    } catch (ReflectiveOperationException | ClassCastException | IllegalArgumentException e) {
                        LOGGER.warn("[customglint] profile: could not reach Elytra Slot's slot", e);
                        out.clear();
                    }
                    return out;
                });
    }

    // Puts each item in the first free Curios slot it fits. False when nothing went on.
    private static boolean equipCurios(LivingEntity player, List<Item> items, Variant variant, int seed) {
        try {
            Class<?> api = Class.forName("top.theillusivec4.curios.api.CuriosApi");
            Class<?> handlerType = Class.forName("top.theillusivec4.curios.api.type.capability.ICuriosItemHandler");
            Class<?> stacksHandlerType = Class.forName("top.theillusivec4.curios.api.type.inventory.ICurioStacksHandler");
            Method inventoryOf = api.getMethod("getCuriosInventory", LivingEntity.class);
            Method slotsFor = api.getMethod("getItemStackSlots", ItemStack.class, LivingEntity.class);
            Method stacksHandler = handlerType.getMethod("getStacksHandler", String.class);
            Method stacksOf = stacksHandlerType.getMethod("getStacks");
            // The slot container by its method names: its type comes from NeoForge's item handler API, which 26.3 dropped,
            // so a Curios for this line returns something else. A Curios without these lands in the catch below.
            Method slotCount = stacksOf.getReturnType().getMethod("getSlots");
            Method setSlot = stacksOf.getReturnType().getMethod("setStackInSlot", int.class, ItemStack.class);

            Object handler = ((Optional<?>) inventoryOf.invoke(null, player)).orElse(null);
            if (handler == null) {
                LOGGER.warn("[customglint] profile: Curios gave no inventory for a client-only player");
                return false;
            }
            // A player the server never sent has an inventory with no slots in it; reset builds the entity's
            // default ones from the slot data this client already holds.
            if (((Map<?, ?>) handlerType.getMethod("getCurios").invoke(handler)).isEmpty()) {
                handlerType.getMethod("reset").invoke(handler);
            }
            Map<Object, boolean[]> used = new IdentityHashMap<>();
            int placed = 0, fitting = 0;
            for (int i = 0; i < items.size(); i++) {
                ItemStack stack = variant.item(items.get(i), seed * items.size() + i);
                Map<?, ?> slotTypes = (Map<?, ?>) slotsFor.invoke(null, stack, player);
                if (!slotTypes.isEmpty()) fitting++;
                for (Object slotId : slotTypes.keySet()) {
                    Object sh = ((Optional<?>) stacksHandler.invoke(handler, slotId)).orElse(null);
                    if (sh == null) continue;
                    Object stacks = stacksOf.invoke(sh);
                    boolean[] taken = used.get(stacks);
                    if (taken == null) used.put(stacks, taken = new boolean[(int) slotCount.invoke(stacks)]);
                    int free = -1;
                    for (int s = 0; s < taken.length; s++) if (!taken[s]) { free = s; break; }
                    if (free < 0) continue;
                    taken[free] = true;
                    setSlot.invoke(stacks, free, stack);
                    placed++;
                    break;
                }
            }
            if (placed == 0) {
                LOGGER.warn("[customglint] profile: no Curios slot took any of {} items ({} of them fit a slot type)",
                        items.size(), fitting);
            }
            return placed > 0;
        } catch (ReflectiveOperationException | ClassCastException e) {
            LOGGER.warn("[customglint] profile: could not reach the Curios slots", e);
            return false;
        }
    }
}
