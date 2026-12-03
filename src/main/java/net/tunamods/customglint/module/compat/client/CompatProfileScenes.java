package net.tunamods.customglint.module.compat.client;

import com.mojang.authlib.GameProfile;
import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.items.IItemHandlerModifiable;
import net.minecraftforge.registries.ForgeRegistries;
import net.tunamods.customglint.common.client.EntityGlintCache;
import net.tunamods.customglint.common.client.GlintProfilerScreen;
import net.tunamods.customglint.common.client.GlintProfilerScreen.Variant;
import net.tunamods.customglint.module.compat.iceandfire.MountArmorCache;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * The /glintprofile scenes for each installed supported mod. Content is found by registry name and reflection, so no
 * mod is needed to build. Epic Fight has no scene: it takes over every humanoid's rendering, so the core zombies
 * already go through it. Epic Knights decorations need a tag this suite doesn't write, so only the armor is drawn.
 */
public final class CompatProfileScenes {
    private CompatProfileScenes() {}

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final int MOBS = 12;
    private static final int GRID = 90;
    private static final int DROPS = 24;
    private static final EquipmentSlot[] ARMOR_SLOTS = {
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
    };

    // Ice and Fire. A dragon at this age is stage 3, big enough that its armor covers a good share of the view.
    private static final int DRAGON_AGE_DAYS = 50;
    private static final String[] DRAGONS = { "fire_dragon", "ice_dragon", "lightning_dragon" };
    private static final String[] DRAGON_ARMOR = { "iron", "gold", "diamond", "silver", "copper", "dragonsteel_fire" };
    private static final String[] DRAGON_ARMOR_PIECES = { "head", "neck", "body", "tail" };
    private static final String[] HIPPOGRYPH_ARMOR = { "iron_hippogryph_armor", "gold_hippogryph_armor", "diamond_hippogryph_armor" };
    private static final Item[] HIPPOCAMPUS_ARMOR = { Items.IRON_HORSE_ARMOR, Items.GOLDEN_HORSE_ARMOR, Items.DIAMOND_HORSE_ARMOR };

    public static void register() {
        if (loaded("iceandfire")) iceAndFire();
        if (loaded("magistuarmory")) wornArmor("epicknights", "Epic Knights armor", item -> inNamespace(item, "magistuarmory"));
        if (loaded("immersive_armors")) wornArmor("immersive_armors", "Immersive Armors armor", item -> inNamespace(item, "immersive_armors"));
        if (loaded("mekanism")) wornArmor("mekanism", "Mekanism armor (MekaSuit, jetpack, free runners, scuba)", item -> inNamespace(item, "mekanism"));
        if (loaded("geckolib")) wornArmor("geckolib", "GeckoLib armor from any mod", CompatProfileScenes::isGeoItem);
        if (loaded("sophisticatedbackpacks")) backpacks();
        if (loaded("curios")) {
            if (loaded("artifacts")) curios("artifacts", "Artifacts in their Curios slots",
                    item -> inNamespace(item, "artifacts"));
            if (loaded("elytraslot")) curios("elytraslot", "an elytra in ElytraSlot's Curios slot",
                    item -> item == Items.ELYTRA);
        }
    }

    private static boolean loaded(String modId) {
        return ModList.get().isLoaded(modId);
    }

    private static boolean inNamespace(Item item, String namespace) {
        ResourceLocation id = ForgeRegistries.ITEMS.getKey(item);
        return id != null && id.getNamespace().equals(namespace);
    }

    @Nullable
    private static Item item(String namespace, String path) {
        Item item = ForgeRegistries.ITEMS.getValue(new ResourceLocation(namespace, path));
        return item == null || item == Items.AIR ? null : item;
    }

    private static List<Item> items(Predicate<Item> pick) {
        List<Item> out = new ArrayList<>();
        for (Item item : ForgeRegistries.ITEMS) if (pick.test(item)) out.add(item);
        return out;
    }

    private static final String GEO_ITEM = "software.bernie.geckolib.animatable.GeoItem";

    private static boolean isGeoItem(Item item) {
        return item instanceof ArmorItem && WornGlintTee.implementsNamed(item.getClass(), GEO_ITEM);
    }

    private static List<ItemStack> repeat(List<Item> items, int count, Variant variant) {
        List<ItemStack> out = new ArrayList<>(count);
        if (items.isEmpty()) return out;
        for (int i = 0; i < count; i++) out.add(variant.item(items.get(i % items.size()), i));
        return out;
    }

    private static void wornArmor(String id, String note, Predicate<Item> pick) {
        GlintProfilerScreen.addCompatWorld(id, MOBS + " zombies in " + note, true,
                (level, variant) -> new ArrayList<>(armoredZombies(level, pick, variant)));
        List<Zombie> shown = new ArrayList<>();
        GlintProfilerScreen.addCompatFigures(id, MOBS + " zombies in " + note + ", drawn as in the inventory",
                new GlintProfilerScreen.FigureScene() {
                    @Override public List<LivingEntity> setup(Minecraft mc, Variant variant) {
                        shown.addAll(armoredZombies(mc.level, pick, variant));
                        return List.copyOf(shown);
                    }

                    @Override public void teardown(Minecraft mc) {
                        // never in a level, so nothing else evicts their cached glint
                        for (Zombie z : shown) EntityGlintCache.remove(z.getUUID());
                        shown.clear();
                    }
                });
    }

    // Zombie i wears the i-th piece the mod has for each slot, so a dozen zombies show a spread of its sets.
    private static List<Zombie> armoredZombies(ClientLevel level, Predicate<Item> pick, Variant variant) {
        Map<EquipmentSlot, List<Item>> bySlot = new EnumMap<>(EquipmentSlot.class);
        for (Item item : items(it -> it instanceof ArmorItem && pick.test(it))) {
            bySlot.computeIfAbsent(((ArmorItem) item).getEquipmentSlot(), s -> new ArrayList<>()).add(item);
        }
        List<Zombie> out = new ArrayList<>();
        if (bySlot.isEmpty()) return out;
        for (int i = 0; i < MOBS; i++) {
            Zombie z = new Zombie(EntityType.ZOMBIE, level);
            for (int s = 0; s < ARMOR_SLOTS.length; s++) {
                List<Item> pieces = bySlot.get(ARMOR_SLOTS[s]);
                if (pieces != null) z.setItemSlot(ARMOR_SLOTS[s], variant.item(pieces.get(i % pieces.size()), i * 4 + s));
            }
            variant.dressBody(z, i);
            out.add(z);
        }
        return out;
    }

    private static void iceAndFire() {
        GlintProfilerScreen.addCompatWorld("iceandfire_dragons",
                "fire, ice and lightning dragons in full dragon armor", true, CompatProfileScenes::dragons);

        Map<Entity, ItemStack> mountArmor = new IdentityHashMap<>();
        GlintProfilerScreen.addCompatWorld("iceandfire_mounts", "armored hippogryphs and hippocampi", true,
                new GlintProfilerScreen.WorldScene() {
                    @Override public List<Entity> spawn(ClientLevel level, Variant variant) {
                        return mounts(level, variant, mountArmor);
                    }

                    // IaF syncs only the armor tier to a client; the compat layer reads the stack itself from
                    // MountArmorCache by entity id, which a server packet fills in a real game.
                    @Override public void placed(List<Entity> spawned) {
                        for (Entity e : spawned) {
                            ItemStack stack = mountArmor.get(e);
                            if (stack != null) MountArmorCache.put(e.getId(), stack);
                        }
                    }

                    @Override public void cleanup(List<Entity> spawned) {
                        for (Entity e : spawned) MountArmorCache.remove(e.getId());
                        mountArmor.clear();
                    }
                });

        GlintProfilerScreen.addCompatGrid("iceandfire_weapons", "troll weapons and deathworm gauntlets (their own item renderers)",
                variant -> repeat(items(it -> inNamespace(it, "iceandfire") && isIceAndFireBewlr(it)), GRID, variant));
    }

    private static boolean isIceAndFireBewlr(Item item) {
        String path = ForgeRegistries.ITEMS.getKey(item).getPath();
        return path.startsWith("troll_weapon_") || path.startsWith("deathworm_gauntlet_");
    }

    private static List<Entity> dragons(ClientLevel level, Variant variant) {
        List<Entity> out = new ArrayList<>();
        for (int i = 0; i < DRAGONS.length * 2; i++) {
            EntityType<?> type = ForgeRegistries.ENTITY_TYPES.getValue(new ResourceLocation("iceandfire", DRAGONS[i % DRAGONS.length]));
            if (type == null) continue;
            Entity dragon = type.create(level);
            if (!(dragon instanceof LivingEntity living)) continue;
            invoke(dragon, "setAgeInDays", int.class, DRAGON_AGE_DAYS);
            dragon.refreshDimensions();
            // IaF's dragon armor lives in dragonInventory, slot = the piece's own dragonSlot (head, neck, body,
            // tail); getItemBySlot, which LayerDragonArmor and the compat layer read, maps onto those slots.
            SimpleContainer inventory = field(dragon, "dragonInventory", SimpleContainer.class);
            if (inventory != null) {
                String material = DRAGON_ARMOR[i % DRAGON_ARMOR.length];
                for (int p = 0; p < DRAGON_ARMOR_PIECES.length; p++) {
                    Item piece = item("iceandfire", "dragonarmor_" + material + "_" + DRAGON_ARMOR_PIECES[p]);
                    if (piece == null) continue;
                    Integer slot = field(piece, "dragonSlot", Integer.class);
                    if (slot != null && slot >= 0 && slot < inventory.getContainerSize()) {
                        inventory.setItem(slot, variant.item(piece, i * 4 + p));
                    }
                }
            }
            variant.dressBody(living, i);
            out.add(dragon);
        }
        return out;
    }

    private static List<Entity> mounts(ClientLevel level, Variant variant, Map<Entity, ItemStack> armor) {
        List<Entity> out = new ArrayList<>();
        for (int i = 0; i < HIPPOGRYPH_ARMOR.length; i++) {
            Item piece = item("iceandfire", HIPPOGRYPH_ARMOR[i]);
            if (piece != null) addMount(level, "hippogryph", piece, i, variant, armor, out);
        }
        for (int i = 0; i < HIPPOCAMPUS_ARMOR.length; i++) {
            addMount(level, "hippocampus", HIPPOCAMPUS_ARMOR[i], i + HIPPOGRYPH_ARMOR.length, variant, armor, out);
        }
        return out;
    }

    private static void addMount(ClientLevel level, String typeId, Item piece, int i, Variant variant,
                                 Map<Entity, ItemStack> armor, List<Entity> out) {
        EntityType<?> type = ForgeRegistries.ENTITY_TYPES.getValue(new ResourceLocation("iceandfire", typeId));
        if (type == null) return;
        Entity mount = type.create(level);
        if (!(mount instanceof LivingEntity living)) return;
        ItemStack stack = variant.item(piece, i);
        // The tier the layer picks its texture by (getIntFromArmor is IaF's own stack-to-tier mapping).
        Object tier = invokeStatic(mount.getClass(), "getIntFromArmor", ItemStack.class, stack);
        if (!(tier instanceof Integer t) || t == 0) return;
        invoke(mount, "setArmor", int.class, t);
        variant.dressBody(living, i);
        armor.put(mount, stack);
        out.add(mount);
    }

    private static void backpacks() {
        Predicate<Item> pick = it -> inNamespace(it, "sophisticatedbackpacks")
                && ForgeRegistries.ITEMS.getKey(it).getPath().endsWith("backpack");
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

    // Curios: players that exist only on this client, in the world, wearing the items. The worn tee is off
    // outside the world (see WornGlintTee.arm), so a scene drawn as the inventory draws the player measured no
    // Artifacts glint at all.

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

            Object handler = ((LazyOptional<?>) inventoryOf.invoke(null, player)).resolve().orElse(null);
            if (handler == null) return false;
            Map<IItemHandlerModifiable, boolean[]> used = new IdentityHashMap<>();
            int placed = 0;
            for (int i = 0; i < items.size(); i++) {
                ItemStack stack = variant.item(items.get(i), seed * items.size() + i);
                Map<?, ?> slotTypes = (Map<?, ?>) slotsFor.invoke(null, stack, player);
                for (Object slotId : slotTypes.keySet()) {
                    Object sh = ((Optional<?>) stacksHandler.invoke(handler, slotId)).orElse(null);
                    if (sh == null) continue;
                    IItemHandlerModifiable stacks = (IItemHandlerModifiable) stacksOf.invoke(sh);
                    boolean[] taken = used.computeIfAbsent(stacks, s -> new boolean[s.getSlots()]);
                    int free = -1;
                    for (int s = 0; s < taken.length; s++) if (!taken[s]) { free = s; break; }
                    if (free < 0) continue;
                    taken[free] = true;
                    stacks.setStackInSlot(free, stack);
                    placed++;
                    break;
                }
            }
            return placed > 0;
        } catch (ReflectiveOperationException | ClassCastException e) {
            LOGGER.warn("[customglint] profile: could not reach the Curios slots", e);
            return false;
        }
    }

    private static void invoke(Object target, String name, Class<?> param, Object arg) {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, param);
                m.setAccessible(true);
                m.invoke(target, arg);
                return;
            } catch (NoSuchMethodException ignored) {
            } catch (ReflectiveOperationException e) {
                LOGGER.warn("[customglint] profile: {}.{} failed", c.getName(), name, e);
                return;
            }
        }
    }

    @Nullable
    private static Object invokeStatic(Class<?> type, String name, Class<?> param, Object arg) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, param);
                m.setAccessible(true);
                return m.invoke(null, arg);
            } catch (NoSuchMethodException ignored) {
            } catch (ReflectiveOperationException e) {
                LOGGER.warn("[customglint] profile: {}.{} failed", c.getName(), name, e);
                return null;
            }
        }
        return null;
    }

    @Nullable
    private static <T> T field(Object target, String name, Class<T> type) {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                Object value = f.get(target);
                return type.isInstance(value) ? type.cast(value) : null;
            } catch (NoSuchFieldException ignored) {
            } catch (ReflectiveOperationException e) {
                return null;
            }
        }
        return null;
    }
}
