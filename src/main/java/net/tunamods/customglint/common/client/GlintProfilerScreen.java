package net.tunamods.customglint.common.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.armortrim.ArmorTrim;
import net.minecraft.world.item.armortrim.TrimMaterial;
import net.minecraft.world.item.armortrim.TrimMaterials;
import net.minecraft.world.item.armortrim.TrimPattern;
import net.minecraft.world.item.armortrim.TrimPatterns;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.CustomGlint.Layer;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.GlintProfilerClient.Result;
import net.tunamods.customglint.common.client.GlintProfilerClient.Sampler;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.nio.file.Path;
import jdk.jfr.Recording;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * The scripted suite behind /glintprofile: scenarios, each a baseline or a glint / glow variant of one, measured the
 * same way (a warm-up, then a few hundred frames with vsync and the frame limit off). gui draws icons through
 * GuiGraphics.renderItem, inline or batched the way the creative tab and the Glint Table batch them, entity draws
 * mobs as the inventory preview does, world adds client-only mobs and drops in front of the player, hand swaps the
 * held item on the client, and compat is what the full mod adds per installed mod. Nothing is sent to the server,
 * and everything the suite changed is put back when it ends or is closed.
 */
public final class GlintProfilerScreen extends Screen {

    private static final int GRID_ITEMS = 90;      // a player inventory plus a double chest
    private static final int GUI_MOBS = 12;
    private static final int WORLD_MOBS = 24;
    private static final int WORLD_DROPS = 24;
    private static final int MEASURED_FRAMES = 300;
    private static final long WARMUP_NANOS = 750_000_000L;
    private static final int WARMUP_FRAMES = 40;
    // The first scenario of a run also warms the JIT on the whole draw path and settles the vsync and frame-limit
    // switch made just before it: gui_plain, the first, read 2.31 ms in one run and 1.53 ms in the one before,
    // slower than scenarios that draw more. It gets a longer warm-up so its numbers compare with the rest.
    private static final long FIRST_WARMUP_NANOS = 4_000_000_000L;
    private static final int FIRST_WARMUP_FRAMES = 400;
    // Past those minimums a scenario warms up until the world behind it has built every chunk section
    // (LevelRenderer.hasRenderedAllSections, which Sodium answers from isTerrainRenderComplete) and then until its
    // frame time stops moving: the median interval of its last SETTLE_WINDOW frames within SETTLE_TOLERANCE of the
    // window before and its p95 within SETTLE_MAX_SPREAD of its median, counted only from terrain completion. A run
    // started soon after joining a world read its first six GUI scenarios slow (gui_plain 3.0-3.9 ms against 0.84,
    // frame.level 1.4-1.8 ms against 0.22, frames up to 200 ms): a plain run started on joining and JFR runs 13 s and
    // 2 min 47 s after one all did (game logs), the last with every section built. Those stretches are slow and
    // steady in median but jittery (gui_plain p95 4.6x its median; no scenario of a clean run goes past 1.67x), so
    // the spread is what tells them apart. Capped, so a scene that never settles still gets measured; the first
    // scenario waits longest, for a fresh join.
    private static final int SETTLE_WINDOW = 100;
    private static final double SETTLE_TOLERANCE = 0.05;
    private static final double SETTLE_MAX_SPREAD = 2.0;
    private static final long SETTLE_CAP_NANOS = 10_000_000_000L;
    private static final long FIRST_SETTLE_CAP_NANOS = 90_000_000_000L;
    private static final long SCENARIO_CAP_NANOS = 12_000_000_000L;
    private static final int MIN_CANCELLED_FRAMES = 10;
    // Client-only entity ids, far below anything a server hands out.
    private static final int FAKE_ID_BASE = -7_300_000;
    // Compat scenes lay their things out in rows this wide, this far apart past the widest of them.
    private static final int LINE_UP_COLUMNS = 6;
    private static final double LINE_UP_GAP = 0.6;

    private static final Item[] FLAT_ITEMS = {
            Items.DIAMOND_SWORD, Items.DIAMOND_PICKAXE, Items.IRON_AXE, Items.GOLDEN_HELMET, Items.DIAMOND_CHESTPLATE,
            Items.NETHERITE_BOOTS, Items.BOOK, Items.APPLE, Items.ELYTRA, Items.DIAMOND_BLOCK
    };
    private static final Item[] SPECIAL_ITEMS = { Items.TRIDENT, Items.SHIELD };
    private static final Item[] ARMOR = {
            Items.DIAMOND_HELMET, Items.DIAMOND_CHESTPLATE, Items.DIAMOND_LEGGINGS, Items.DIAMOND_BOOTS
    };
    private static final EquipmentSlot[] ARMOR_SLOTS = {
            EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET
    };
    private static final Quaternionf MOB_POSE = new Quaternionf().rotateZ((float) Math.PI);

    /** What a scenario's items and mobs carry. The core scenarios use some of these; a compat scene runs once
     *  per variant it takes, each measured against its {@code PLAIN} run. */
    public enum Variant {
        PLAIN("plain", "no glint"),
        GLINT("glint", "a 2 layer glint"),
        GLOW("glow", "a glow outline, no glint"),
        GLINT_GLOW("glint_glow", "glint and glow"),
        BODY_GLINT_GLOW("body_glint_glow", "glint and glow, and on the mobs' own bodies");

        private final String suffix, note;

        Variant(String suffix, String note) {
            this.suffix = suffix;
            this.note = note;
        }

        // seed varies the design and colours
        public ItemStack item(Item item, int seed) {
            return dress(new ItemStack(item), seed);
        }

        public ItemStack dress(ItemStack stack, int seed) {
            if (this == PLAIN || stack.isEmpty()) return stack;
            if (this != GLOW) CustomGlint.write(stack, layers(seed, 2, 3, false));
            if (this != GLINT) glow(stack, seed);
            return stack;
        }

        // BODY_GLINT_GLOW only. The attachment syncs from a server level alone, so on these client-only mobs it
        // stays on this client.
        // Offset from the seed the mob's armor gets, so the body glint never matches the armor's own: with the same
        // seed a glinted mount's armor looked exactly like the body glint bleeding onto it. 27 moves both the design
        // (54 of them) and the colors (11).
        private static final int BODY_SEED_OFFSET = 27;

        public void dressBody(LivingEntity mob, int seed) {
            if (this != BODY_GLINT_GLOW) return;
            CustomGlint.writeEntity(mob, layers(seed + BODY_SEED_OFFSET, 2, 3, false));
            CustomGlint.setEntityGlowColors(mob, palette(seed + BODY_SEED_OFFSET, 4));
        }
    }

    // Icon grids other parts of the mod add to the gui group (the full mod's trims), measured against the plain grid.
    private record ExtraGrid(String name, String note, Supplier<List<ItemStack>> stacks) {}
    private static final List<ExtraGrid> EXTRA_GRIDS = new ArrayList<>();

    public static void addGridScenario(String name, String note, Supplier<List<ItemStack>> stacks) {
        EXTRA_GRIDS.add(new ExtraGrid(name, note, stacks));
    }

    /** A compat mod's mobs or things for the world. Hand back new entities dressed for the variant, without
     *  placing them (the suite lines them up in front of the player and gives them ids), or an empty list
     *  when nothing of the mod's can be found, which skips the scenario. */
    public interface WorldScene {
        List<Entity> spawn(ClientLevel level, Variant variant);

        // once they're in the level with their ids: anything keyed by entity id goes here
        default void placed(List<Entity> spawned) {}

        // after the entities leave the level: drop anything kept on the side for them
        default void cleanup(List<Entity> spawned) {}
    }

    /** A compat mod's figures, drawn the way the inventory draws the player. {@code teardown} puts back
     *  anything {@code setup} changed. An empty list skips the scenario, and teardown still runs. */
    public interface FigureScene {
        List<LivingEntity> setup(Minecraft mc, Variant variant);
        void teardown(Minecraft mc);
    }

    private static final List<Function<String, List<Scenario>>> COMPAT = new ArrayList<>();

    // Once per variant but the body one. stacks returns an empty list when the mod's items can't be found.
    public static void addCompatGrid(String id, String note, Function<Variant, List<ItemStack>> stacks) {
        COMPAT.add(group -> expand("gui_" + id, note, false,
                (name, base, v, n) -> new Grid(group, name, base, n, () -> stacks.apply(v), false)));
    }

    // bodies adds the variant with a glint and glow on the mobs themselves.
    public static void addCompatWorld(String id, String note, boolean bodies, WorldScene scene) {
        COMPAT.add(group -> expand("world_" + id, note, bodies, (name, base, v, n) -> new World(group, name, base, n,
                (level, frame) -> {
                    List<Entity> made = scene.spawn(level, v);
                    lineUp(made, frame);
                    return made;
                }, scene::placed, scene::cleanup)));
    }

    // Once per variant but the body one.
    public static void addCompatFigures(String id, String note, FigureScene scene) {
        COMPAT.add(group -> expand("entity_" + id, note, false, (name, base, v, n) -> new Figures(group, name, base, n,
                mc -> scene.setup(mc, v), scene::teardown)));
    }

    private interface VariantScenario {
        Scenario make(String name, @Nullable String baseline, Variant variant, String note);
    }

    private static List<Scenario> expand(String prefix, String note, boolean bodies, VariantScenario make) {
        List<Scenario> out = new ArrayList<>();
        String plain = prefix + "_" + Variant.PLAIN.suffix;
        for (Variant v : Variant.values()) {
            if (v == Variant.BODY_GLINT_GLOW && !bodies) continue;
            out.add(make.make(prefix + "_" + v.suffix, v == Variant.PLAIN ? null : plain, v, note + ", " + v.note));
        }
        return out;
    }

    private abstract static class Scenario {
        final String group, name, note;
        @Nullable final String baseline;
        int units;

        Scenario(String group, String name, @Nullable String baseline, String note) {
            this.group = group;
            this.name = name;
            this.baseline = baseline;
            this.note = note;
        }

        // false skips the scenario, having changed nothing
        boolean setup(Minecraft mc) { return true; }
        void draw(GuiGraphics g, int width, int height) {}
        void teardown(Minecraft mc) {}
        String skipReason() { return "nothing to draw: the mod's content wasn't found"; }
    }

    private static final class Grid extends Scenario {
        private final Supplier<List<ItemStack>> source;
        // batched: the icons' glint goes through the private GUI source and its design atlas, drained once after
        // the grid, as the Glint Table's palettes and the creative tab draw theirs. Else inline, one flush per icon.
        private final boolean batched;
        private List<ItemStack> stacks = List.of();

        Grid(String group, String name, @Nullable String baseline, String note, Supplier<List<ItemStack>> source,
             boolean batched) {
            super(group, name, baseline, note);
            this.source = source;
            this.batched = batched;
        }

        @Override boolean setup(Minecraft mc) {
            stacks = source.get();
            units = stacks.size();
            return !stacks.isEmpty();
        }

        @Override void draw(GuiGraphics g, int width, int height) {
            int cols = Math.max(1, Math.min(18, (width - 16) / 18));
            if (batched) CustomGlintRenderer.guiGlintBatchArmed = true;
            try {
                for (int i = 0; i < stacks.size(); i++) {
                    g.renderItem(stacks.get(i), 8 + (i % cols) * 18, 30 + (i / cols) * 18);
                }
            } finally {
                if (batched) {
                    CustomGlintRenderer.drainGuiGlint();
                    CustomGlintRenderer.guiGlintBatchArmed = false;
                }
            }
        }

        @Override void teardown(Minecraft mc) {
            stacks = List.of();
            CustomGlintRenderer.guiGlintBatchArmed = false;
        }
    }

    private static final class Figures extends Scenario {
        private final Function<Minecraft, List<LivingEntity>> make;
        private final Consumer<Minecraft> cleanup;
        private List<LivingEntity> mobs = List.of();

        Figures(String group, String name, @Nullable String baseline, String note,
                Function<Minecraft, List<LivingEntity>> make, Consumer<Minecraft> cleanup) {
            super(group, name, baseline, note);
            this.make = make;
            this.cleanup = cleanup;
        }

        @Override boolean setup(Minecraft mc) {
            mobs = make.apply(mc);
            units = mobs.size();
            // The ids the world scenes use. A mob built outside a level takes the next id off the global counter, and
            // GeckoLib keeps animation state per armor item per wearer id for good: 12 new entries a piece every run.
            for (int i = 0; i < mobs.size(); i++) mobs.get(i).setId(FAKE_ID_BASE - i);
            if (!mobs.isEmpty()) return true;
            cleanup.accept(mc);
            return false;
        }

        @Override void draw(GuiGraphics g, int width, int height) {
            int cols = Math.max(1, Math.min(GUI_MOBS, (width - 40) / 44));
            for (int i = 0; i < mobs.size(); i++) {
                LivingEntity mob = mobs.get(i);
                // As InventoryScreen.renderEntityInInventoryFollowsAngle centres a figure on its box.
                InventoryScreen.renderEntityInInventory(g, 40 + (i % cols) * 44, 75 + (i / cols) * 80, 30,
                        new Vector3f(0.0f, mob.getBbHeight() / 2.0f + 0.0625f, 0.0f), MOB_POSE, null, mob);
            }
        }

        @Override void teardown(Minecraft mc) {
            mobs = List.of();
            cleanup.accept(mc);
        }
    }

    /** Where a world scenario puts things: ahead of the player, who faces level with the horizon. */
    private record Frame(Vec3 origin, Vec3 forward, Vec3 right, float facing) {
        Vec3 at(double ahead, double side, double up) {
            return origin.add(forward.scale(ahead)).add(right.scale(side)).add(0.0, up, 0.0);
        }
    }

    private interface Spawn {
        List<Entity> make(ClientLevel level, Frame frame);
    }

    private static final class World extends Scenario {
        @Nullable private final Spawn spawn; // null: spawn nothing
        private final Consumer<List<Entity>> placed, cleanup;
        private final List<Entity> spawned = new ArrayList<>();
        private float pitch;

        World(String group, String name, @Nullable String baseline, String note, @Nullable Spawn spawn,
              Consumer<List<Entity>> placed, Consumer<List<Entity>> cleanup) {
            super(group, name, baseline, note);
            this.spawn = spawn;
            this.placed = placed;
            this.cleanup = cleanup;
        }

        @Override boolean setup(Minecraft mc) {
            LocalPlayer player = mc.player;
            ClientLevel level = mc.level;
            pitch = player.getXRot();
            player.setXRot(0.0f); // level with the horizon, so every world scenario frames the same thing
            if (spawn == null) return true;
            float yaw = player.getYRot();
            double rad = Math.toRadians(yaw);
            Vec3 forward = new Vec3(-Math.sin(rad), 0.0, Math.cos(rad));
            Vec3 right = new Vec3(-forward.z, 0.0, forward.x);
            List<Entity> made = spawn.make(level, new Frame(player.position(), forward, right, yaw + 180.0f));
            if (made.isEmpty()) {
                player.setXRot(pitch);
                return false;
            }
            int id = FAKE_ID_BASE;
            for (Entity e : made) {
                e.setId(id--);
                level.addEntity(e);
                spawned.add(e);
            }
            placed.accept(spawned);
            units = spawned.size();
            return true;
        }

        @Override void teardown(Minecraft mc) {
            if (mc.level != null) {
                for (Entity e : spawned) mc.level.removeEntity(e.getId(), Entity.RemovalReason.DISCARDED);
            }
            cleanup.accept(spawned);
            spawned.clear();
            if (mc.player != null) mc.player.setXRot(pitch);
        }
    }

    // ItemPhysic turns a drop in the air by the time since ItemPhysicClient.lastTickTime, which its RenderGuiEvent.Post
    // listener resets. 1.21.1 Gnetum treats that listener as a cached HUD element and runs it only on its own pass (1.20.1
    // Gnetum ran it every frame), so the scenes' floating drops spun many times a second at the uncapped frame rate.
    // Reset once a frame here, as 1.20.1 gets it. Null without ItemPhysic or with the field renamed.
    @Nullable private static final MethodHandle ITEMPHYSIC_CLOCK = itemPhysicClock();

    @Nullable
    private static MethodHandle itemPhysicClock() {
        try {
            Class<?> client = Class.forName("team.creative.itemphysic.client.ItemPhysicClient");
            return MethodHandles.lookup().unreflectSetter(client.getField("lastTickTime"));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void resetItemPhysicClock() {
        if (ITEMPHYSIC_CLOCK == null) return;
        try {
            ITEMPHYSIC_CLOCK.invokeExact(System.nanoTime());
        } catch (Throwable ignored) {}
    }

    private static void put(Entity e, Vec3 p, float yaw) {
        e.setPos(p.x, p.y, p.z);
        e.xo = e.xOld = p.x;
        e.yo = e.yOld = p.y;
        e.zo = e.zOld = p.z;
        e.setYRot(yaw);
        e.yRotO = yaw;
        e.setNoGravity(true);
        e.setDeltaMovement(Vec3.ZERO);
        if (e instanceof LivingEntity living) {
            living.yBodyRot = living.yBodyRotO = living.yHeadRot = living.yHeadRotO = yaw;
        }
    }

    // A compat scene's things in rows across the view, spaced by the widest of them so a dragon and a drop
    // both fit, the first row just clear of the player.
    private static void lineUp(List<Entity> things, Frame frame) {
        double widest = 0.0;
        for (Entity e : things) widest = Math.max(widest, e.getBbWidth());
        double step = widest + LINE_UP_GAP;
        int cols = Math.max(1, Math.min(LINE_UP_COLUMNS, things.size()));
        for (int i = 0; i < things.size(); i++) {
            Entity e = things.get(i);
            boolean drop = e instanceof ItemEntity;
            put(e, frame.at(2.0 + widest + (i / cols) * step, (i % cols - (cols - 1) / 2.0) * step, drop ? 0.6 : 0.0),
                    drop ? 0.0f : frame.facing());
        }
    }

    private static final class Hand extends Scenario {
        private final Supplier<ItemStack> held;
        private ItemStack saved = ItemStack.EMPTY, shown = ItemStack.EMPTY;
        private int slot = -1;

        Hand(String name, @Nullable String baseline, String note, Supplier<ItemStack> held) {
            super("hand", name, baseline, note);
            this.held = held;
        }

        @Override boolean setup(Minecraft mc) {
            if (!mc.options.getCameraType().isFirstPerson() || mc.options.hideGui) return false;
            slot = mc.player.getInventory().selected;
            saved = mc.player.getInventory().items.get(slot);
            // The client's copy only. The server never hears of it, and teardown puts the real stack back.
            shown = held.get();
            mc.player.getInventory().items.set(slot, shown);
            units = 1;
            return true;
        }

        @Override void teardown(Minecraft mc) {
            // Only while the slot still holds our stack: a server update during the scenario put the real one back.
            if (slot >= 0 && mc.player != null && mc.player.getInventory().items.get(slot) == shown) {
                mc.player.getInventory().items.set(slot, saved);
            }
            slot = -1;
            saved = shown = ItemStack.EMPTY;
        }

        @Override String skipReason() { return "needs first person with the HUD shown"; }
    }

    private enum Trims { NONE, TRIM, TRIM_GLINT }

    private static final List<ResourceKey<TrimPattern>> TRIM_PATTERNS =
            List.of(TrimPatterns.COAST, TrimPatterns.SENTRY, TrimPatterns.DUNE, TrimPatterns.WILD);
    private static final List<ResourceKey<TrimMaterial>> TRIM_MATERIALS =
            List.of(TrimMaterials.GOLD, TrimMaterials.REDSTONE, TrimMaterials.AMETHYST, TrimMaterials.EMERALD);

    // seed varies the pattern, material and glint. No-op when the level's registries lack them.
    private static void trim(ItemStack armor, ClientLevel level, int seed, Trims trims) {
        if (trims == Trims.NONE) return;
        RegistryAccess access = level.registryAccess();
        Optional<Holder.Reference<TrimPattern>> pattern = access.registryOrThrow(Registries.TRIM_PATTERN)
                .getHolder(TRIM_PATTERNS.get(Math.floorMod(seed, TRIM_PATTERNS.size())));
        Optional<Holder.Reference<TrimMaterial>> material = access.registryOrThrow(Registries.TRIM_MATERIAL)
                .getHolder(TRIM_MATERIALS.get(Math.floorMod(seed / 4, TRIM_MATERIALS.size())));
        if (pattern.isEmpty() || material.isEmpty()) return;
        armor.set(DataComponents.TRIM, new ArmorTrim(material.get(), pattern.get()));
        if (trims == Trims.TRIM_GLINT) CustomGlint.writeTrim(armor, layers(seed + 11, 2, 3, false));
    }

    private static ItemStack armorPiece(ClientLevel level, int seed, Variant variant, Trims trims) {
        ItemStack piece = variant.item(ARMOR[Math.floorMod(seed, ARMOR.length)], seed);
        trim(piece, level, seed, trims);
        return piece;
    }

    private static Zombie zombie(ClientLevel level, int i, Variant variant, Trims trims) {
        Zombie z = new Zombie(EntityType.ZOMBIE, level);
        for (int s = 0; s < ARMOR.length; s++) {
            z.setItemSlot(ARMOR_SLOTS[s], armorPiece(level, i * 4 + s, variant, trims));
        }
        z.setItemSlot(EquipmentSlot.MAINHAND, variant.item(Items.DIAMOND_SWORD, i));
        variant.dressBody(z, i);
        return z;
    }

    private static Scenario guiMobs(String name, @Nullable String baseline, String note, Variant variant) {
        return guiMobs(name, baseline, note, variant, Trims.NONE);
    }

    // Never in a level: they go with the scenario, their glint attachment with them.
    private static Scenario guiMobs(String name, @Nullable String baseline, String note, Variant variant, Trims trims) {
        return new Figures("entity", name, baseline, note, mc -> {
            List<LivingEntity> made = new ArrayList<>(GUI_MOBS);
            for (int i = 0; i < GUI_MOBS; i++) made.add(zombie(mc.level, i, variant, trims));
            return made;
        }, mc -> {});
    }

    private static Scenario world(String name, @Nullable String baseline, String note, @Nullable Variant variant) {
        return world(name, baseline, note, variant, Trims.NONE);
    }

    private static Scenario world(String name, @Nullable String baseline, String note, @Nullable Variant variant,
                                  Trims trims) {
        Spawn spawn = variant == null ? null : (level, frame) -> {
            List<Entity> made = new ArrayList<>();
            for (int i = 0; i < WORLD_MOBS; i++) {
                Zombie z = zombie(level, i, variant, trims);
                put(z, frame.at(5.0 + (i / 6) * 1.6, (i % 6 - 2.5) * 1.3, 0.0), frame.facing());
                made.add(z);
            }
            for (int i = 0; i < WORLD_DROPS; i++) {
                made.add(drop(level, frame, i, variant.item(FLAT_ITEMS[i % FLAT_ITEMS.length], i)));
            }
            return made;
        };
        return new World("world", name, baseline, note, spawn, spawned -> {}, spawned -> {});
    }

    private static ItemEntity drop(ClientLevel level, Frame frame, int i, ItemStack stack) {
        Vec3 p = frame.at(2.5 + (i / 8) * 0.6, (i % 8 - 3.5) * 0.5, 0.6);
        ItemEntity drop = new ItemEntity(level, p.x, p.y, p.z, stack);
        put(drop, p, 0.0f);
        return drop;
    }

    // Trimmed armor in its item form, where the trim is a layer of the item model: as icons, as drops and in the
    // first-person hand. The world_trims and entity_trims scenarios cover it worn.
    private static Grid guiItemTrims(String name, @Nullable String baseline, String note, Variant variant, Trims trims) {
        return gui(name, baseline, note, () -> {
            ClientLevel level = Minecraft.getInstance().level;
            List<ItemStack> out = new ArrayList<>(GRID_ITEMS);
            for (int i = 0; i < GRID_ITEMS; i++) out.add(armorPiece(level, i, variant, trims));
            return out;
        });
    }

    private static Scenario worldItemTrims(String name, @Nullable String baseline, String note, Variant variant,
                                           Trims trims) {
        return new World("world", name, baseline, note, (level, frame) -> {
            List<Entity> made = new ArrayList<>(WORLD_DROPS);
            for (int i = 0; i < WORLD_DROPS; i++) made.add(drop(level, frame, i, armorPiece(level, i, variant, trims)));
            return made;
        }, spawned -> {}, spawned -> {});
    }

    private static Scenario handItemTrims(String name, @Nullable String baseline, String note, Variant variant,
                                          Trims trims) {
        return new Hand(name, baseline, note, () -> armorPiece(Minecraft.getInstance().level, 1, variant, trims));
    }

    private static ResourceLocation design(int i) {
        // past VANILLA and CHROMATIC, which have paths of their own
        return CustomGlint.PATTERNS[2 + Math.floorMod(i, CustomGlint.PATTERNS.length - 2)];
    }

    private static int[] palette(int seed, int count) {
        int[] colors = new int[count];
        for (int c = 0; c < count; c++) colors[c] = CustomGlint.VIBRANT_COLORS[Math.floorMod(seed + c * 3, CustomGlint.VIBRANT_COLORS.length)];
        return colors;
    }

    private static Layer[] layers(int seed, int layerCount, int colorCount, boolean simultaneous) {
        Layer[] layers = new Layer[layerCount];
        for (int l = 0; l < layerCount; l++) {
            layers[l] = new Layer(design(seed + l * 7), palette(seed + l, colorCount), 1.0f + (l % 3) * 0.5f, true,
                    1.0f, simultaneous, CustomGlint.SCROLL_E + (seed + l) % 8, 0.0f);
        }
        return layers;
    }

    private static void glow(ItemStack stack, int seed) {
        CustomGlint.setGlowColors(stack, palette(seed + 5, 4));
        CustomGlint.setGlowAnim(stack, 1.0f, true);
    }

    private static void chromatic(ItemStack stack, int seed) {
        CustomGlint.write(stack, CustomGlint.CHROMATIC, palette(seed, 4), 1.0f, true, 1.0f, true,
                CustomGlint.SCROLL_E, 0.0f, seed);
    }

    private interface StackMaker {
        void apply(ItemStack stack, int i);
    }

    private static Supplier<List<ItemStack>> grid(Item[] items, int count, StackMaker maker) {
        return () -> {
            List<ItemStack> out = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                ItemStack stack = new ItemStack(items[i % items.length]);
                maker.apply(stack, i);
                out.add(stack);
            }
            return out;
        };
    }

    private static Grid gui(String name, @Nullable String baseline, String note, Supplier<List<ItemStack>> stacks) {
        return new Grid("gui", name, baseline, note, stacks, false);
    }

    private static Grid guiBatched(String name, @Nullable String baseline, String note, Supplier<List<ItemStack>> stacks) {
        return new Grid("gui", name, baseline, note, stacks, true);
    }

    private static List<Scenario> buildSuite() {
        List<Scenario> s = new ArrayList<>();
        String plain = "gui_plain";
        s.add(gui(plain, null, "item icons with no glint", grid(FLAT_ITEMS, GRID_ITEMS, (st, i) -> {})));
        s.add(gui("gui_vanilla_foil", plain, "vanilla enchantment glint",
                grid(FLAT_ITEMS, GRID_ITEMS, (st, i) -> st.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true))));
        s.add(gui("gui_glint_shared", plain, "one layer, one color, every icon the same glint",
                grid(FLAT_ITEMS, GRID_ITEMS, (st, i) -> CustomGlint.write(st, layers(0, 1, 1, false)))));
        s.add(gui("gui_glint_distinct", plain, "one layer, a different design and color per icon",
                grid(FLAT_ITEMS, GRID_ITEMS, (st, i) -> CustomGlint.write(st, layers(i, 1, 1, false)))));
        s.add(gui("gui_glint_8x8_sequential", plain, "8 layers of 8 colors cycling, shared",
                grid(FLAT_ITEMS, GRID_ITEMS, (st, i) -> CustomGlint.write(st, layers(0, 8, 8, false)))));
        s.add(gui("gui_glint_8x8_simultaneous", plain, "8 layers of 8 colors at once, shared",
                grid(FLAT_ITEMS, GRID_ITEMS, (st, i) -> CustomGlint.write(st, layers(0, 8, 8, true)))));
        s.add(gui("gui_glint_8x8_distinct", plain, "8 layers of 8 colors, different per icon (cache stress)",
                grid(FLAT_ITEMS, GRID_ITEMS, (st, i) -> CustomGlint.write(st, layers(i, 8, 8, false)))));
        s.add(gui("gui_chromatic_shared", plain, "chromatic, one seed",
                grid(FLAT_ITEMS, GRID_ITEMS, (st, i) -> chromatic(st, 77))));
        s.add(gui("gui_chromatic_distinct", plain, "chromatic, a seed per icon (a RenderType each)",
                grid(FLAT_ITEMS, GRID_ITEMS, (st, i) -> chromatic(st, 1000 + i))));
        s.add(gui("gui_glow_only", plain, "glow outline, no glint",
                grid(FLAT_ITEMS, GRID_ITEMS, (st, i) -> CustomGlint.setGlowing(st, true))));
        s.add(gui("gui_glint_glow", plain, "one layer plus a 4 color glow outline, different per icon",
                grid(FLAT_ITEMS, GRID_ITEMS, (st, i) -> { CustomGlint.write(st, layers(i, 1, 2, false)); glow(st, i); })));
        // The batched path: one draw per glint type after the grid, and one draw through the design atlas for a
        // single-layer glint whatever its design. Measured against the same inline plain grid.
        s.add(guiBatched("gui_batched_glint_shared", plain, "batched as in the Glint Table, every icon the same glint",
                grid(FLAT_ITEMS, GRID_ITEMS, (st, i) -> CustomGlint.write(st, layers(0, 1, 1, false)))));
        s.add(guiBatched("gui_batched_glint_distinct", plain, "batched, a design and color per icon (the design atlas)",
                grid(FLAT_ITEMS, GRID_ITEMS, (st, i) -> CustomGlint.write(st, layers(i, 1, 1, false)))));
        s.add(guiBatched("gui_batched_glint_8x8_distinct", plain, "batched, 8 layers of 8 colors, different per icon",
                grid(FLAT_ITEMS, GRID_ITEMS, (st, i) -> CustomGlint.write(st, layers(i, 8, 8, false)))));
        s.add(guiBatched("gui_batched_chromatic_distinct", plain, "batched, chromatic, a seed per icon",
                grid(FLAT_ITEMS, GRID_ITEMS, (st, i) -> chromatic(st, 2000 + i))));
        s.add(gui("gui_special_plain", null, "tridents and shields with no glint",
                grid(SPECIAL_ITEMS, GRID_ITEMS, (st, i) -> {})));
        s.add(gui("gui_special_glint_glow", "gui_special_plain", "tridents and shields, glint plus glow",
                grid(SPECIAL_ITEMS, GRID_ITEMS, (st, i) -> { CustomGlint.write(st, layers(i, 2, 2, false)); glow(st, i); })));
        s.add(gui("gui_special_chromatic", "gui_special_plain", "tridents and shields, chromatic",
                grid(SPECIAL_ITEMS, GRID_ITEMS, (st, i) -> chromatic(st, 3000 + i))));
        for (ExtraGrid extra : EXTRA_GRIDS) s.add(gui(extra.name(), plain, extra.note(), extra.stacks()));
        s.add(guiItemTrims("gui_item_trims_plain", null, "trimmed armor icons, no glint", Variant.PLAIN, Trims.TRIM));
        s.add(guiItemTrims("gui_item_trims_glint", "gui_item_trims_plain", "the same with glinted armor",
                Variant.GLINT, Trims.TRIM));
        s.add(guiItemTrims("gui_item_trims_trim_glint", "gui_item_trims_plain",
                "unglinted armor whose trims carry a glint", Variant.PLAIN, Trims.TRIM_GLINT));
        s.add(guiItemTrims("gui_item_trims_both", "gui_item_trims_plain", "glinted armor whose trims carry a glint",
                Variant.GLINT, Trims.TRIM_GLINT));

        s.add(guiMobs("entity_plain", null, "armored zombies, no glint", Variant.PLAIN));
        s.add(guiMobs("entity_armor_glint", "entity_plain", "2 layer glint on every armor piece and the sword", Variant.GLINT));
        s.add(guiMobs("entity_armor_glint_glow", "entity_plain", "the same plus glow on every piece", Variant.GLINT_GLOW));
        s.add(guiMobs("entity_body_glint_glow", "entity_plain", "the same plus a glinted, glowing body", Variant.BODY_GLINT_GLOW));

        s.add(world("world_empty", null, "nothing added: the scene as it stands", null));
        s.add(world("world_plain", null, "24 armored zombies and 24 dropped items, no glint", Variant.PLAIN));
        s.add(world("world_glint", "world_plain", "the same with glints", Variant.GLINT));
        s.add(world("world_glint_glow", "world_plain", "the same with glints and glow", Variant.GLINT_GLOW));
        s.add(world("world_body_glint_glow", "world_plain", "the same plus glinted, glowing bodies", Variant.BODY_GLINT_GLOW));

        // Vanilla armor trims. A piece whose trim has a glint draws the trim again over its own glint (the trim
        // cover) and then the trim glint, each ending batches per piece.
        s.add(world("world_trims_plain", null, "24 zombies in trimmed armor and 24 dropped items, no glint",
                Variant.PLAIN, Trims.TRIM));
        s.add(world("world_trims_glint", "world_trims_plain", "the same with glinted armor",
                Variant.GLINT, Trims.TRIM));
        s.add(world("world_trims_trim_glint", "world_trims_plain", "unglinted armor whose trims carry a glint",
                Variant.PLAIN, Trims.TRIM_GLINT));
        s.add(world("world_trims_both", "world_trims_plain", "glinted, glowing armor whose trims carry a glint",
                Variant.GLINT_GLOW, Trims.TRIM_GLINT));
        s.add(worldItemTrims("world_item_trims_plain", null, "24 dropped pieces of trimmed armor, no glint",
                Variant.PLAIN, Trims.TRIM));
        s.add(worldItemTrims("world_item_trims_glint", "world_item_trims_plain", "the same with glinted armor",
                Variant.GLINT, Trims.TRIM));
        s.add(worldItemTrims("world_item_trims_trim_glint", "world_item_trims_plain",
                "unglinted armor whose trims carry a glint", Variant.PLAIN, Trims.TRIM_GLINT));
        s.add(worldItemTrims("world_item_trims_both", "world_item_trims_plain",
                "glinted armor whose trims carry a glint", Variant.GLINT, Trims.TRIM_GLINT));
        s.add(guiMobs("entity_trims_plain", null, "zombies in trimmed armor, no glint", Variant.PLAIN, Trims.TRIM));
        s.add(guiMobs("entity_trims_both", "entity_trims_plain", "glinted, glowing armor whose trims carry a glint",
                Variant.GLINT_GLOW, Trims.TRIM_GLINT));

        s.add(new Hand("hand_plain", null, "first-person sword, no glint", () -> new ItemStack(Items.DIAMOND_SWORD)));
        s.add(new Hand("hand_glint_glow", "hand_plain", "first-person sword, 8 layers plus glow", () -> {
            ItemStack st = new ItemStack(Items.DIAMOND_SWORD);
            CustomGlint.write(st, layers(3, 8, 4, false));
            glow(st, 3);
            return st;
        }));
        s.add(new Hand("hand_chromatic_glow", "hand_plain", "first-person sword, chromatic plus glow", () -> {
            ItemStack st = new ItemStack(Items.DIAMOND_SWORD);
            chromatic(st, 5);
            glow(st, 5);
            return st;
        }));
        s.add(new Hand("hand_trident_glint_glow", "hand_plain", "first-person trident, glint plus glow", () -> {
            ItemStack st = new ItemStack(Items.TRIDENT);
            CustomGlint.write(st, layers(4, 2, 2, false));
            glow(st, 4);
            return st;
        }));
        s.add(handItemTrims("hand_item_trims_plain", null, "first-person trimmed chestplate, no glint",
                Variant.PLAIN, Trims.TRIM));
        s.add(handItemTrims("hand_item_trims_glint", "hand_item_trims_plain", "the same, glinted",
                Variant.GLINT, Trims.TRIM));
        s.add(handItemTrims("hand_item_trims_trim_glint", "hand_item_trims_plain",
                "unglinted, its trim carrying a glint", Variant.PLAIN, Trims.TRIM_GLINT));
        s.add(handItemTrims("hand_item_trims_both", "hand_item_trims_plain", "glinted, its trim carrying a glint",
                Variant.GLINT, Trims.TRIM_GLINT));

        for (Function<String, List<Scenario>> compat : COMPAT) s.addAll(compat.apply("compat"));
        return s;
    }

    private final List<Scenario> suite;
    private final List<Result> results = new ArrayList<>();
    private final List<String> skipped = new ArrayList<>();
    private final Sampler sampler = new Sampler(MEASURED_FRAMES);
    private int index = -1;
    private boolean active, measuring, finished;
    private long scenarioStartedAt;
    private int warmupFrames;
    // the warm-up's frame intervals, the last 2 * SETTLE_WINDOW of them, oldest at warmupIntervalCount % length
    private final long[] warmupIntervals = new long[SETTLE_WINDOW * 2];
    private final long[] settleScratch = new long[SETTLE_WINDOW];
    private int warmupIntervalCount;
    private long lastWarmupFrame;
    // /glintprofile jfr: each scenario's measured frames go to a flight recording of their own, in this folder
    @Nullable private final Path jfrDir;
    @Nullable private Recording recording;
    // Runs for the whole suite, so the events are already on when a scenario's own recording starts. Turning them on
    // makes the JVM recompile what it instruments: in a 1.20.1 jfr run the first GUI scenarios read up to twice their
    // plain time (gui_plain 4.3 ms with p95 17 against 2.4, the 8x8 rows 9.4-11.1 against 5.1-6.0). Started before the
    // first warm-up, that lands in the settle wait.
    @Nullable private Recording jfrHold;

    // match keeps the scenarios whose name contains it or whose group it names (only compat), and their baselines,
    // in suite order.
    public GlintProfilerScreen(@Nullable String match, boolean jfr) {
        super(Component.literal("Glint profile"));
        this.jfrDir = jfr ? GlintProfilerJfr.newRunDir() : null;
        List<Scenario> all = buildSuite();
        if (match == null || match.isEmpty()) {
            suite = all;
            return;
        }
        Set<String> keep = new HashSet<>();
        for (Scenario s : all) {
            if (!s.name.contains(match) && !s.group.equals(match)) continue;
            keep.add(s.name);
            if (s.baseline != null) keep.add(s.baseline);
        }
        List<Scenario> picked = new ArrayList<>();
        for (Scenario s : all) if (keep.contains(s.name)) picked.add(s);
        suite = picked;
    }

    @Override
    protected void init() {
        if (index >= 0 || finished) return; // a window resize re-runs init mid-suite
        Minecraft mc = Minecraft.getInstance();
        mc.getWindow().updateVsync(false);
        mc.getWindow().setFramerateLimit(260); // vanilla's "unlimited"
        GlintProfiler.start();
        if (jfrDir != null) jfrHold = GlintProfilerJfr.hold();
        advance(mc);
    }

    private void advance(Minecraft mc) {
        if (active) suite.get(index).teardown(mc);
        active = false;
        measuring = false;
        while (++index < suite.size()) {
            Scenario next = suite.get(index);
            boolean ready;
            try {
                ready = next.setup(mc);
            } catch (RuntimeException | LinkageError e) {
                // A compat scene builds another mod's entities by name, and a version of that mod we never saw
                // may refuse; skip the scenario rather than leave the suite stuck.
                GlintProfilerClient.LOGGER.warn("[customglint] profile scenario {} failed to set up", next.name, e);
                next.teardown(mc);
                skipped.add(next.name + " (failed to set up: " + e + ")");
                continue;
            }
            if (ready) {
                active = true;
                scenarioStartedAt = System.nanoTime();
                warmupFrames = 0;
                warmupIntervalCount = 0;
                lastWarmupFrame = 0L;
                return;
            }
            skipped.add(next.name + " (" + next.skipReason() + ")");
        }
        finish(mc, true, true);
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        Minecraft mc = Minecraft.getInstance();
        if (finished || mc.level == null || mc.player == null) { if (!finished) finish(mc, false, true); return; }
        resetItemPhysicClock();
        long now = System.nanoTime();
        if (measuring) {
            sampler.frame(now);
            if (sampler.full() || now - scenarioStartedAt > SCENARIO_CAP_NANOS) {
                Scenario done = suite.get(index);
                results.add(sampler.finish(done.group, done.name, done.baseline, done.note, done.units));
                if (recording != null) {
                    GlintProfilerJfr.stop(recording, jfrDir, done.name);
                    recording = null;
                }
                advance(mc);
                if (finished) return;
                now = System.nanoTime();
            }
        } else if (warmedUp(mc, now)) {
            measuring = true;
            if (jfrDir != null) recording = GlintProfilerJfr.start();
            scenarioStartedAt = System.nanoTime(); // after the recording's start, which takes a moment
            now = scenarioStartedAt;
            sampler.start();
            sampler.frame(now);
        }

        Scenario current = suite.get(index);
        long drawStart = System.nanoTime();
        current.draw(g, width, height);
        g.flush();
        if (measuring) sampler.addDraw(System.nanoTime() - drawStart);

        g.drawString(font, "Glint profile " + (index + 1) + "/" + suite.size() + ": " + current.name
                + (measuring ? "  " + sampler.count() + "/" + MEASURED_FRAMES : "  warming up"), 8, 6, 0xFFFFFF);
        g.drawString(font, "Keep still. Esc cancels.", 8, 17, 0xA0A0A0);
    }

    // Counts this warm-up frame. True once the minimums are met, the world's chunks are built and the frame time has
    // settled, or the cap is reached.
    private boolean warmedUp(Minecraft mc, long now) {
        boolean first = results.isEmpty();
        long elapsed = now - scenarioStartedAt;
        boolean capped = elapsed >= (first ? FIRST_SETTLE_CAP_NANOS : SETTLE_CAP_NANOS);
        if (!mc.levelRenderer.hasRenderedAllSections()) {
            // the settle window counts from terrain completion
            warmupIntervalCount = 0;
            lastWarmupFrame = 0L;
            ++warmupFrames;
            return capped;
        }
        if (lastWarmupFrame != 0L) {
            warmupIntervals[warmupIntervalCount++ % warmupIntervals.length] = now - lastWarmupFrame;
        }
        lastWarmupFrame = now;
        if (++warmupFrames < (first ? FIRST_WARMUP_FRAMES : WARMUP_FRAMES)
                || elapsed < (first ? FIRST_WARMUP_NANOS : WARMUP_NANOS)) return false;
        return settled() || capped;
    }

    private boolean settled() {
        int len = warmupIntervals.length;
        if (warmupIntervalCount < len) return false;
        int oldest = warmupIntervalCount % len;
        long older = sortedWindow(oldest)[SETTLE_WINDOW / 2];
        long[] newerWindow = sortedWindow(oldest + SETTLE_WINDOW);
        long newer = newerWindow[SETTLE_WINDOW / 2];
        long newerP95 = newerWindow[SETTLE_WINDOW * 95 / 100];
        return Math.abs(newer - older) <= older * SETTLE_TOLERANCE && newerP95 <= newer * SETTLE_MAX_SPREAD;
    }

    // SETTLE_WINDOW intervals starting at ring position from, sorted, in the shared scratch.
    private long[] sortedWindow(int from) {
        long[] w = settleScratch;
        for (int i = 0; i < SETTLE_WINDOW; i++) w[i] = warmupIntervals[(from + i) % warmupIntervals.length];
        Arrays.sort(w);
        return w;
    }

    // closeScreen is false when the screen is already on its way out (removed), so it isn't closed twice.
    private void finish(Minecraft mc, boolean complete, boolean closeScreen) {
        if (finished) return;
        finished = true;
        // A run is usually cancelled because the scenario on screen crawls, so that one is kept, recording included.
        if (measuring && sampler.count() >= MIN_CANCELLED_FRAMES) {
            Scenario cut = suite.get(index);
            results.add(sampler.finish(cut.group, cut.name, cut.baseline, cut.note + ", cancelled part way", cut.units));
            if (recording != null) {
                GlintProfilerJfr.stop(recording, jfrDir, cut.name);
                recording = null;
            }
        }
        GlintProfilerJfr.discard(recording);
        recording = null;
        GlintProfilerJfr.discard(jfrHold);
        jfrHold = null;
        if (jfrDir != null && !results.isEmpty()) GlintProfilerClient.say("Flight recordings: " + jfrDir);
        if (active && index >= 0 && index < suite.size()) suite.get(index).teardown(mc);
        active = false;
        GlintProfiler.stop();
        mc.getWindow().updateVsync(mc.options.enableVsync().get());
        mc.getWindow().setFramerateLimit(mc.options.framerateLimit().get());
        if (!results.isEmpty()) GlintProfilerClient.writeReport(results, complete ? "suite" : "suite-partial");
        if (!skipped.isEmpty()) GlintProfilerClient.say("Skipped: " + String.join(", ", skipped));
        if (!complete) GlintProfilerClient.say("Profile run cancelled.");
        if (closeScreen && mc.screen == this) mc.setScreen(null);
    }

    @Override
    public void removed() {
        finish(Minecraft.getInstance(), false, false);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
