package net.tunamods.customglint.module.menu;

import net.tunamods.customglint.module.item.ModItems;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.ContainerLevelAccess;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.DyeItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.network.PacketDistributor;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.advancement.EightByEightTrimTrigger;
import net.tunamods.customglint.module.blueprint.FoundTreasures;
import net.tunamods.customglint.module.advancement.ModTriggers;
import net.tunamods.customglint.module.blueprint.ServerBlueprints;
import net.tunamods.customglint.module.block.ModBlocks;
import net.tunamods.customglint.module.item.GlintLayerTearItem;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.GlowTrimItem;
import net.tunamods.customglint.module.network.GlintApplyPacket;
import net.tunamods.customglint.module.network.GlintPrintedSyncPacket;
import net.tunamods.customglint.module.network.GlintServerBlueprintsSyncPacket;
import net.tunamods.customglint.module.network.GlintStoredSyncPacket;
import net.tunamods.customglint.module.network.ModNetworking;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Container for the Glint Table. The slots mirror every item the trim-modifying recipes consume (dye→color,
 * redstone→speed, slime→scale, glass→opacity, glowstone→glow, name tag→name, a second trim→merge or layer,
 * tears→mode + layers, rainbow dye→custom-hex color). See the SLOT_* constants for the index→role mapping;
 * slots are added in container-index order so {@code menu.slots.get(i) == container slot i}.
 *
 * <p>The menu itself is built on both sides, but every method that mutates state (print, printGlow, the
 * library deposit/withdraw helpers) returns immediately unless the player is a {@link ServerPlayer}. The two
 * {@code show*Dye} flags are the one piece of client-only state: the screen sets them to hide the conditional
 * dye slots, and the server keeps those slots active regardless.
 */
public class GlintTableMenu extends AbstractContainerMenu {

    public static final int SLOT_TRIM      = 0;
    public static final int SLOT_SLIME     = 1;
    public static final int SLOT_REDSTONE  = 2;
    public static final int SLOT_GLASS     = 3;
    public static final int SLOT_GLOWSTONE = 4;
    public static final int SLOT_NAMETAG   = 5;
    public static final int SLOT_TRIM_B    = 6;
    public static final int SLOT_TEAR      = 7;
    public static final int SLOT_DYE_START = 8;
    public static final int SLOT_NAME_DYE  = SLOT_DYE_START + 16; // 24, name-color dye (shown when Name)
    public static final int SLOT_GLOW_DYE  = SLOT_NAME_DYE + 1;   // 25, glow-color dye (shown when Glow + manual)
    public static final int SLOT_LAYER_TEAR = SLOT_GLOW_DYE + 1;  // 26, layer tears (one per extra layer)
    public static final int SLOT_TEAR_SEQ  = SLOT_LAYER_TEAR + 1; // 27, sequential tear (beside SLOT_TEAR, the simultaneous one)
    public static final int SLOT_RAINBOW_DYE = SLOT_TEAR_SEQ + 1; // 28, rainbow dye (17th dye-bar slot, enables custom-hex colors)

    /** Marks a custom-hex colour inside a print packet's shard array ({@code CUSTOM_FLAG | rgb}); costs one
     *  rainbow dye. Mirrors the screen's encoding. */
    private static final int CUSTOM_FLAG = 0x40000000;

    public static final int TABLE_SIZE = SLOT_RAINBOW_DYE + 1;   // 29

    /** Stack cap for every table slot except the name tag (a boolean gate, capped at 1). */
    private static final int SLOT_MAX = 64;

    private static final int INV_START = TABLE_SIZE;          // 29
    private static final int INV_END   = TABLE_SIZE + 36;     // 65

    /** Per-player library caps (stored designs, printed trims); keeps the synced lists and their NBT bounded. */
    private static final int MAX_STORED_DESIGNS = 128;
    private static final int MAX_PRINTED_TRIMS  = 128;

    public boolean showNameDye = false;

    // Indexed by DyeColor.getId().
    public static final Item[] DYE_ITEMS = {
            Items.WHITE_DYE, Items.ORANGE_DYE, Items.MAGENTA_DYE, Items.LIGHT_BLUE_DYE,
            Items.YELLOW_DYE, Items.LIME_DYE, Items.PINK_DYE, Items.GRAY_DYE,
            Items.LIGHT_GRAY_DYE, Items.CYAN_DYE, Items.PURPLE_DYE, Items.BLUE_DYE,
            Items.BROWN_DYE, Items.GREEN_DYE, Items.RED_DYE, Items.BLACK_DYE
    };

    private final Container container;
    private final ContainerLevelAccess access;
    private final Player player;

    /** Client constructor: a transient container; the server syncs the real contents into it. */
    public GlintTableMenu(int containerId, Inventory inventory, FriendlyByteBuf extraData) {
        this(containerId, inventory, new SimpleContainer(TABLE_SIZE) {
            @Override
            public int getMaxStackSize() {
                return SLOT_MAX; // mirror the block entity's raised cap so client/server agree
            }
        }, ContainerLevelAccess.NULL);
    }

    public GlintTableMenu(int containerId, Inventory inventory, Container container, ContainerLevelAccess access) {
        super(ModMenuTypes.GLINT_TABLE_MENU.get(), containerId);
        this.container = container;
        this.access = access;
        this.player = inventory.player;

        // Main / merge trim slots reject physical placement (mayPlace=false): the screen turns a placed trim
        // into a library deposit + ghost preview, so these slots never hold a real item and it can't get stuck
        // where it couldn't be pulled back out. They still exist for layout (the ghost draws over them).
        addSlot(new FilteredSlot(container, SLOT_TRIM,      136, 19,  s -> false,                      SLOT_MAX));
        // Speed costs redstone, scale costs slime: one loose item per ± step, capped at a 64 stack.
        addSlot(new FilteredSlot(container, SLOT_SLIME,     90,  154, s -> s.is(Items.SLIME_BALL), SLOT_MAX));
        addSlot(new FilteredSlot(container, SLOT_REDSTONE,  18,  154, s -> s.is(Items.REDSTONE),   SLOT_MAX));
        addSlot(new FilteredSlot(container, SLOT_GLASS,     54,  154, s -> s.is(Items.GLASS),           SLOT_MAX));
        addSlot(new FilteredSlot(container, SLOT_GLOWSTONE, 233, 154, s -> s.is(Items.GLOWSTONE_DUST),  SLOT_MAX));
        addSlot(new FilteredSlot(container, SLOT_NAMETAG,   267, 154, s -> s.is(Items.NAME_TAG),        1));
        addSlot(new FilteredSlot(container, SLOT_TRIM_B,    188, 19,  s -> false,                      SLOT_MAX));
        addSlot(new FilteredSlot(container, SLOT_TEAR,      292, 154, GlintTableMenu::isSimTear,        SLOT_MAX));

        // One slot per vanilla dye, full-width bar (the rainbow dye is the 17th cell, added below).
        for (int i = 0; i < DYE_ITEMS.length; i++) {
            Item dyeItem = DYE_ITEMS[i];
            addSlot(new FilteredSlot(container, SLOT_DYE_START + i, 18 + i * 18, 222, s -> s.getItem() == dyeItem, SLOT_MAX));
        }

        // Conditional color-dye slots. Active client-side only when toggled on; always active server-side.
        addSlot(new ToggleDyeSlot(container, SLOT_NAME_DYE, 195, 184, () -> isServer() || showNameDye));
        addSlot(new ToggleDyeSlot(container, SLOT_GLOW_DYE, 195, 202, () -> false));

        addSlot(new FilteredSlot(container, SLOT_LAYER_TEAR, 162, 20, GlintTableMenu::isLayerTear, SLOT_MAX));
        addSlot(new FilteredSlot(container, SLOT_TEAR_SEQ, 310, 154, GlintTableMenu::isSeqTear, SLOT_MAX));
        addSlot(new FilteredSlot(container, SLOT_RAINBOW_DYE, 18 + DYE_ITEMS.length * 18, 222, GlintTableMenu::isRainbowDye, SLOT_MAX));

        addPlayerInventory(inventory, 90, 252);

        if (player instanceof ServerPlayer sp) {
            emptyRetiredSlots(sp);
            consolidatePrintedLibrary(sp);
            syncStored(sp, GlintTablePlayerData.storedDesigns(sp));
            List<ItemStack> printed = new ArrayList<>();
            for (ItemStack s : GlintTablePlayerData.printedTrims(sp)) if (!s.isEmpty()) printed.add(s);
            syncPrinted(sp, printed);
            // On a dedicated server, push the shared blueprint trims so the client can list them alongside its
            // own personal ones. The integrated (single-player) server skips this: the client's local config
            // scan already covers the very same directory, so syncing would just duplicate every entry.
            if (sp.level().getServer().isDedicatedServer())
                ServerBlueprints.syncTo(sp);
            // Re-check the design-collection advancements on open so a player who already owns designs from
            // before this feature existed (or via another path) still earns them.
            checkDesignAdvancements(sp);
        }
    }

    private static void sendTo(ServerPlayer sp, Object packet) {
        ModNetworking.CHANNEL.send(PacketDistributor.PLAYER.with(() -> sp), packet);
    }

    /** Mirrors the player's whole printed-trim library to their client. The packet keeps its own copy, so the
     *  caller can keep mutating the list it passed in. */
    private static void syncPrinted(ServerPlayer sp, List<ItemStack> printed) {
        sendTo(sp, new GlintPrintedSyncPacket(new ArrayList<>(printed)));
    }

    // On join, for the Glint Guide's design grid, which can be read before any table is opened.
    public static void syncStoredTo(ServerPlayer sp) {
        syncStored(sp, GlintTablePlayerData.storedDesigns(sp));
    }

    private static void syncStored(ServerPlayer sp, List<String> stored) {
        sendTo(sp, new GlintStoredSyncPacket(new ArrayList<>(stored)));
    }

    private void addPlayerInventory(Inventory inv, int x, int y) {
        for (int row = 0; row < 3; row++)
            for (int col = 0; col < 9; col++)
                addSlot(new Slot(inv, col + row * 9 + 9, x + col * 18, y + row * 18));
        for (int col = 0; col < 9; col++)
            addSlot(new Slot(inv, col, x + col * 18, y + 58));
    }

    // Import lock (NBT flag)
    // Forge 1.20.1 has no DataComponent for this: a printed-library trim imported from a config file but not
    // yet crafted carries this NBT flag. It renders dimmed in the right grid and can't be withdrawn until the
    // player prints a matching trim, which clears the flag. Present = locked; absent = a normal owned trim.
    private static final String IMPORT_LOCKED_TAG = "cg_import_locked";

    /** True when a printed-library entry is a not-yet-crafted import (dimmed, non-withdrawable). Public so the
     *  screen can dim / gate the same entries it receives in the printed-sync mirror. */
    public static boolean isImportLocked(ItemStack stack) {
        return stack.hasTag() && stack.getTag().getBoolean(IMPORT_LOCKED_TAG);
    }

    private static void setImportLocked(ItemStack stack) {
        stack.getOrCreateTag().putBoolean(IMPORT_LOCKED_TAG, true);
    }

    private static void clearImportLocked(ItemStack stack) {
        if (stack.hasTag()) stack.getTag().remove(IMPORT_LOCKED_TAG);
    }

    /** A "painted" trim (color applied) lives in the printed library; an empty trim goes to the palette. */
    private static boolean isPainted(ItemStack stack) {
        if (stack.getItem() instanceof GlintTrimItem) {
            return GlintTrimItem.getColors(stack).length > 0 || GlintTrimItem.isGlowing(stack);
        }
        if (stack.getItem() instanceof GlowTrimItem) {
            return GlowTrimItem.getColors(stack).length > 0;
        }
        return false;
    }

    /** Base design names (the built-in {@link CustomGlint#PATTERNS}), the pool the collection advancements
     *  count against. Data-pack designs don't count toward "base" totals. */
    private static Set<String> baseDesignNames() {
        Set<String> set = new HashSet<>();
        for (ResourceLocation d : CustomGlint.PATTERNS)
            set.add(CustomGlint.designName(d));
        return set;
    }

    /** Fire the design-collection advancements with the player's current count of BASE designs owned. Called
     *  after any change to the stored-design set (and on table open). Advancements are idempotent. */
    public static void checkDesignAdvancements(ServerPlayer sp) {
        Set<String> base = baseDesignNames();
        int collected = 0;
        for (String s : GlintTablePlayerData.storedDesigns(sp)) if (base.contains(s)) collected++;
        ModTriggers.DESIGNS_COLLECTED.trigger(sp, collected, base.size());
    }

    // False on a duplicate or at the cap, so a deposit leaves the physical trim in place. A trim matching a
    // locked import (by trimSignature) unlocks it instead of adding a copy.
    private static boolean storePrinted(ServerPlayer sp, ItemStack trim) {
        return storePrinted(sp, trim, true);
    }

    // sync=false stores and persists without telling the client, for a bulk deposit that pushes one combined
    // sync at the end instead of one per item.
    private static boolean storePrinted(ServerPlayer sp, ItemStack trim, boolean sync) {
        List<ItemStack> list = GlintTablePlayerData.printedTrims(sp);
        String sig = trimSignature(trim);

        // First pass: unlock a matching import if one is dimmed in the library.
        List<ItemStack> cleaned = new ArrayList<>();
        boolean unlocked = false;
        for (ItemStack s : list) {
            if (s.isEmpty()) continue;
            if (!unlocked && isImportLocked(s) && trimSignature(s).equals(sig)) {
                ItemStack u = s.copy();
                clearImportLocked(u);
                cleaned.add(u);
                unlocked = true;
            } else {
                cleaned.add(s);
            }
        }
        if (unlocked) {
            cleaned = consolidateGhosts(cleaned); // the just-unlocked real shadows any other matching ghost
            GlintTablePlayerData.setPrintedTrims(sp, cleaned);
            if (sync) syncPrinted(sp, cleaned);
            return true;
        }

        for (ItemStack s : cleaned) if (ItemStack.isSameItemSameTags(s, trim)) return false; // already have this config
        if (cleaned.size() >= MAX_PRINTED_TRIMS) return false;
        ItemStack one = trim.copy();
        one.setCount(1);
        cleaned.add(one);
        cleaned = consolidateGhosts(cleaned); // the new real shadows any matching import ghost
        GlintTablePlayerData.setPrintedTrims(sp, cleaned);
        if (sync) syncPrinted(sp, cleaned);
        return true;
    }

    /** Real (unlocked) trims always take priority: drop any import-locked ghost whose signature matches a real
     *  entry, so the two never coexist as a duplicate. Returns the same list when nothing changed. */
    private static List<ItemStack> consolidateGhosts(List<ItemStack> list) {
        Set<String> real = new HashSet<>();
        for (ItemStack s : list) if (!s.isEmpty() && !isImportLocked(s)) real.add(trimSignature(s));
        if (real.isEmpty()) return list;
        List<ItemStack> out = new ArrayList<>(list.size());
        boolean changed = false;
        for (ItemStack s : list) {
            if (!s.isEmpty() && isImportLocked(s) && real.contains(trimSignature(s))) { changed = true; continue; }
            out.add(s);
        }
        return changed ? out : list;
    }

    /** Consolidate the player's printed library in place (drop ghosts shadowed by a real trim) and persist it. */
    private static void consolidatePrintedLibrary(ServerPlayer sp) {
        List<ItemStack> list = GlintTablePlayerData.printedTrims(sp);
        List<ItemStack> cleaned = consolidateGhosts(list);
        if (cleaned != list) GlintTablePlayerData.setPrintedTrims(sp, cleaned);
    }

    /** A trim's identity for import matching: its glint layers (design + colors + timing/flags, seed excluded
     *  so a rolled chromatic seed doesn't block the match) plus the glow flag and glow colors. The custom name
     *  is intentionally left out: reproducing the glint and glow is enough to "craft" an import. */
    private static String trimSignature(ItemStack stack) {
        StringBuilder sb = new StringBuilder();
        CustomGlint.Data d = CustomGlint.read(stack);
        if (d != null) {
            for (CustomGlint.Layer l : d.layers()) {
                sb.append(l.design()).append('|');
                for (int c : l.colors()) sb.append(Integer.toHexString(c)).append(',');
                // A single-colour layer renders identically whether "simultaneous" or not, and the two build
                // paths set that flag differently for such layers. Canonicalize it to false so the same trim,
                // imported vs printed, hashes the same.
                boolean sim = l.simultaneous() && l.colors().length >= 2;
                sb.append(';').append(l.speed()).append(';').append(l.interpolate())
                  .append(';').append(l.patternScale()).append(';').append(sim)
                  .append(';').append(l.scrollDir()).append(';').append(l.scrollOffset()).append('#');
            }
        }
        sb.append("glow=").append(CustomGlint.isGlowing(stack)).append(';');
        for (int c : CustomGlint.getGlowColors(stack)) sb.append(Integer.toHexString(c)).append(',');
        return sb.toString();
    }

    /**
     * Import a premade trim from a config file (sent by the client's Import list): rebuild it and drop it into
     * the printed library as a LOCKED (dimmed, non-withdrawable) entry. The lock clears only when the player
     * prints a matching trim, so importing hands out a build target, not a free finished trim. No-op if an
     * identical trim is already in the library.
     */
    public void importTrim(CustomGlint.Layer[] layers, boolean glowing, int[] glowColors, String name, int nameColor) {
        if (!(player instanceof ServerPlayer sp)) return;
        if (layers.length == 0) return;
        layers = sanitizeLayers(layers);
        CustomGlint.Layer[] withSeeds = CustomGlint.ensureChromaticSeeds(layers);
        // A single-color layer is always sequential (simultaneous needs 2+ colors to mean anything, and print()
        // builds it that way), so store the import the same way it will be crafted, otherwise the exact-match
        // unlock would never fire on a 1-color import.
        for (int i = 0; i < withSeeds.length; i++) {
            CustomGlint.Layer l = withSeeds[i];
            if (l.simultaneous() && l.colors().length < 2)
                withSeeds[i] = new CustomGlint.Layer(l.design(), l.colors(), l.speed(), l.interpolate(),
                        l.patternScale(), false, l.scrollDir(), l.scrollOffset(), l.seed());
        }

        ItemStack trim = GlintTrimItem.finishedTrim(withSeeds, glowing, glowColors, name, GlintApplyPacket.nameRgb(nameColor));

        storePrintedImport(sp, trim);
    }

    /** Adds an imported trim to the printed library as a locked (dimmed) entry, deduped by signature so a trim
     *  the player already owns or already imported isn't added again. Capped with the library. */
    private static boolean storePrintedImport(ServerPlayer sp, ItemStack trim) {
        List<ItemStack> list = GlintTablePlayerData.printedTrims(sp);
        String sig = trimSignature(trim);
        List<ItemStack> updated = new ArrayList<>();
        for (ItemStack s : list) {
            if (s.isEmpty()) continue;
            if (trimSignature(s).equals(sig)) return false; // already imported or already owned
            updated.add(s);
        }
        if (updated.size() >= MAX_PRINTED_TRIMS) return false;
        ItemStack one = trim.copy();
        one.setCount(1);
        setImportLocked(one);
        updated.add(one);
        GlintTablePlayerData.setPrintedTrims(sp, updated);
        syncPrinted(sp, updated);
        return true;
    }

    /** Clamps client-supplied extra layers (NaN/Infinity speed/scale/offset → defaults, &gt;8 colors truncated)
     *  so a crafted print packet can't persist garbage into the broadcast trim. */
    private static CustomGlint.Layer[] sanitizeLayers(CustomGlint.Layer[] in) {
        if (in == null) return new CustomGlint.Layer[0];
        CustomGlint.Layer[] out = new CustomGlint.Layer[in.length];
        for (int i = 0; i < in.length; i++) {
            CustomGlint.Layer l = in[i];
            int[] colors = l.colors();
            if (colors.length > CustomGlint.MAX_COLORS_PER_LAYER)
                colors = Arrays.copyOf(colors, CustomGlint.MAX_COLORS_PER_LAYER);
            float speed = (Float.isFinite(l.speed()) && l.speed() > 0) ? Math.min(8.0f, l.speed()) : 1.0f;
            float scale = Float.isFinite(l.patternScale()) ? Math.max(0.10f, Math.min(8.0f, l.patternScale())) : 1.0f;
            float offset = Float.isFinite(l.scrollOffset()) ? Math.max(0.0f, Math.min(1.0f, l.scrollOffset())) : 0.0f;
            out[i] = new CustomGlint.Layer(l.design(), colors, speed, l.interpolate(), scale,
                    l.simultaneous(), l.scrollDir(), offset, l.seed());
        }
        return out;
    }

    /**
     * Print a finished trim: build it from the sent params + the dye/material slots, validate and consume
     * the cost, then give it to the player and store it in the printed library. No-op on validation fail.
     */
    public void print(String designId, float speed, float scale, int opacity,
                      boolean glow, boolean glowAuto, boolean named, String name, boolean simultaneous,
                      int scrollDir, float scrollOffset, boolean interpolate, int nameHex, int[][] shardDyes,
                      CustomGlint.Layer[] belowLayers, CustomGlint.Layer[] aboveLayers, int[][] glowShardDyes) {
        if (!(player instanceof ServerPlayer sp)) return;
        ResourceLocation design = ResourceLocation.tryParse(designId);
        if (design == null) return;
        // Opacity is 0..8 glass levels; out of range it would wrap the alpha byte and dodge the glass cost.
        opacity = Math.max(0, Math.min(8, opacity));

        // The active layer's speed/scale are clamped below; the below/above layers arrive straight from
        // GlintPrintPacket, so sanitize them the same way (finite floats, 8-color cap) before they persist
        // into the printed trim and get broadcast to tracking clients.
        belowLayers = sanitizeLayers(belowLayers);
        aboveLayers = sanitizeLayers(aboveLayers);

        int extraLayers = belowLayers.length + aboveLayers.length;
        // The active layer counts as one, so the extras can't push the total past MAX_LAYERS. The editor never
        // sends more, but a crafted GlintPrintPacket could, and CustomGlint.write has no cap, so the surplus
        // would bloat the trim NBT (broadcast to every tracking client) and burn layer tears for no effect.
        if (extraLayers > CustomGlint.MAX_LAYERS - 1) return;
        if (extraLayers > 0) {
            if (container.getItem(SLOT_LAYER_TEAR).getCount() < extraLayers) return;
            for (CustomGlint.Layer l : belowLayers) if (!ownsDesign(sp, l.design())) return;
            for (CustomGlint.Layer l : aboveLayers) if (!ownsDesign(sp, l.design())) return;
        }

        if (!ownsDesign(sp, design)) return;

        // Cumulative dye cost: every colour shard on every layer charges its own dye. A shade reused across
        // shards / layers costs one of that dye each time, no de-duplication. dyeUsed tracks the running
        // per-shade count so each colour validates against what the slot still holds after earlier claims.
        int[] dyeUsed = new int[DYE_ITEMS.length];
        // The active layer's colours, from the selected dye shards with the opacity applied. rainbowNeeded counts
        // the custom-hex colours, each consuming one rainbow dye.
        List<Integer> newColors = new ArrayList<>();
        int rainbowNeeded = collectColors(shardDyes, CustomGlint.opacityAlpha(opacity), newColors, dyeUsed, 0);
        // The committed layers' dyes stack on top of the active layer's.
        int committedRainbow = 0;
        for (CustomGlint.Layer l : belowLayers) committedRainbow += PrintCost.tallyLayerDyes(l, dyeUsed);
        for (CustomGlint.Layer l : aboveLayers) committedRainbow += PrintCost.tallyLayerDyes(l, dyeUsed);
        for (int i = 0; i < DYE_ITEMS.length; i++) {
            if (dyeUsed[i] == 0) continue;
            ItemStack ds = container.getItem(SLOT_DYE_START + i);
            if (dyeOf(ds) == null || ds.getCount() < dyeUsed[i]) return;
        }
        if (container.getItem(SLOT_RAINBOW_DYE).getCount() < rainbowNeeded + committedRainbow) return;
        rainbowNeeded += committedRainbow;

        if (newColors.isEmpty()) return;

        // The same cost the screen shows (PrintCost). Two or more colours on the active layer take a mode tear.
        boolean activeMulti = newColors.size() >= 2;
        PrintCost cost = PrintCost.glint(speed, scale, opacity, simultaneous, activeMulti, glow,
                Arrays.asList(belowLayers), Arrays.asList(aboveLayers));

        if (container.getItem(SLOT_REDSTONE).getCount() < cost.redstone()) return;
        if (container.getItem(SLOT_SLIME).getCount() < cost.slime()) return;
        if (container.getItem(SLOT_GLASS).getCount() < cost.glass()) return;
        if (container.getItem(SLOT_GLOWSTONE).getCount() < cost.glowstone()) return;
        if (container.getItem(SLOT_TEAR).getCount() < cost.simTears()) return;
        if (container.getItem(SLOT_TEAR_SEQ).getCount() < cost.seqTears()) return;
        if (named && container.getItem(SLOT_NAMETAG).isEmpty()) return;
        DyeColor nameDye = dyeOf(container.getItem(SLOT_NAME_DYE));
        boolean nameRainbow = isRainbowDye(container.getItem(SLOT_NAME_DYE));
        int nameColor = nameRainbow ? nameHex : dyeColor(nameDye);

        // Manual glow colours, from the glow shards, under the same per-layer cap. Auto glow and glow off have
        // none.
        List<Integer> glowColors = new ArrayList<>();
        if (glow && !glowAuto) {
            rainbowNeeded = collectColors(glowShardDyes, 0xFF, glowColors, dyeUsed, rainbowNeeded);
            if (glowColors.isEmpty()) return;
        }

        ItemStack trim = new ItemStack(ModItems.GLINT_TRIM.get());
        for (int c : newColors) GlintTrimItem.addColor(trim, c);
        float safeSpeed = Float.isFinite(speed) ? Math.max(0.10f, Math.min(8.0f, speed)) : 1.0f;
        float safeScale = Float.isFinite(scale) ? Math.max(0.10f, Math.min(8.0f, scale)) : 1.0f;
        GlintTrimItem.setSpeed(trim, safeSpeed);
        GlintTrimItem.setScale(trim, safeScale);
        GlintTrimItem.setScrollDir(trim, scrollDir);
        GlintTrimItem.setScrollOffset(trim, Float.isFinite(scrollOffset) ? Math.max(0.0f, Math.min(1.0f, scrollOffset)) : 0.0f);
        GlintTrimItem.setPattern(trim, design);
        // The active layer keeps its chosen mode, so a missing mode tear blocked the print above rather than
        // printing the other mode.
        GlintTrimItem.setGlowing(trim, glow);
        CustomGlint.setGlowing(trim, glow);
        if (glow && !glowAuto && !glowColors.isEmpty())
            CustomGlint.setGlowColors(trim, glowColors.stream().mapToInt(Integer::intValue).toArray());
        if (named && !name.isEmpty()) {
            int rgb = nameColor >= 0 ? nameColor : 0xFFFFFF;
            trim.setHoverName(GlintTrimItem.coloredName(name, rgb));
        }
        // Final active-layer Data write carrying the chosen interpolation (and simultaneous when a tear is
        // present). Written LAST: setGlowing/setPattern reset interpolate/simultaneous.
        CustomGlint.write(trim, design, GlintTrimItem.getColors(trim), safeSpeed, interpolate, safeScale,
                simultaneous && activeMulti, GlintTrimItem.getScrollDir(trim), GlintTrimItem.getScrollOffset(trim));

        if (extraLayers > 0) {
            CustomGlint.Data activeData = CustomGlint.read(trim);
            List<CustomGlint.Layer> all = new ArrayList<>();
            Collections.addAll(all, belowLayers);
            if (activeData != null) Collections.addAll(all, activeData.layers());
            Collections.addAll(all, aboveLayers);
            CustomGlint.write(trim, all.toArray(new CustomGlint.Layer[0]));
        }

        // Roll a stable oil-slick seed into any unseeded chromatic layer once, so the printed trim keeps one
        // pattern (the editor builds layers without a seed; only re-write when something actually changed).
        CustomGlint.Data printed = CustomGlint.read(trim);
        if (printed != null) {
            CustomGlint.Layer[] seeded = CustomGlint.ensureChromaticSeeds(printed.layers());
            if (seeded != printed.layers()) CustomGlint.write(trim, seeded);
        }

        if (cost.redstone() > 0) container.removeItem(SLOT_REDSTONE, cost.redstone());
        if (cost.slime() > 0) container.removeItem(SLOT_SLIME, cost.slime());
        if (cost.glass() > 0) container.removeItem(SLOT_GLASS, cost.glass());
        for (int i = 0; i < DYE_ITEMS.length; i++) if (dyeUsed[i] > 0) container.removeItem(SLOT_DYE_START + i, dyeUsed[i]);
        if (rainbowNeeded > 0) container.removeItem(SLOT_RAINBOW_DYE, rainbowNeeded);
        if (cost.glowstone() > 0) container.removeItem(SLOT_GLOWSTONE, cost.glowstone());
        // The name tag is a gate, not an ingredient: it's never consumed.
        if (cost.simTears() > 0) container.removeItem(SLOT_TEAR, cost.simTears());
        if (cost.seqTears() > 0) container.removeItem(SLOT_TEAR_SEQ, cost.seqTears());
        if (named && !name.isEmpty() && (nameDye != null || nameRainbow)) container.removeItem(SLOT_NAME_DYE, 1);
        if (cost.layerTears() > 0) container.removeItem(SLOT_LAYER_TEAR, cost.layerTears());

        ItemStack given = trim.copy(); // addItem empties the stack it is handed, and trim is read below
        if (!sp.addItem(given)) sp.drop(given, false);
        storePrinted(sp, trim);

        ModTriggers.triggerTrimMilestones(sp, trim);
    }

    /**
     * Print a Glow Trim: a glow-only trim carries no glint design, layers, speed/scale or opacity, just its
     * glow colours. The colours come from the selected dye shards (one dye per shade, one rainbow dye per
     * custom colour, exactly like the glint print), the dyes are consumed, and the finished Glow Trim is given
     * to the player + stored in the printed library. No-op on validation fail.
     */
    public void printGlow(int[][] shardDyes, float speed, boolean interpolate, boolean named, String name, int nameHex) {
        if (!(player instanceof ServerPlayer sp)) return;
        float safeSpeed = Float.isFinite(speed) ? Math.max(0.10f, Math.min(8.0f, speed)) : 1.0f;
        int redCost = PrintCost.glowTrim(safeSpeed).redstone(); // speed off 1x costs redstone, like a glint layer
        if (redCost > 0 && container.getItem(SLOT_REDSTONE).getCount() < redCost) return;

        // Resolve the glow colours from the selected shards (opaque: glow has no opacity dimension), tracking
        // which dyes to consume. A shard whose dye isn't present is skipped; a custom-hex shard costs a rainbow.
        List<Integer> colors = new ArrayList<>();
        int[] dyeUsed = new int[DYE_ITEMS.length];
        int rainbowNeeded = collectColors(shardDyes, 0xFF, colors, dyeUsed, 0);
        if (colors.isEmpty()) return;

        // Optional custom name (name tag is a gate, not consumed; the name dye supplies the colour).
        DyeColor nameDye = dyeOf(container.getItem(SLOT_NAME_DYE));
        boolean nameRainbow = isRainbowDye(container.getItem(SLOT_NAME_DYE));
        int nameColor = nameRainbow ? nameHex : dyeColor(nameDye);
        if (named && !name.isEmpty() && container.getItem(SLOT_NAMETAG).isEmpty()) return;

        ItemStack trim = new ItemStack(ModItems.GLOW_TRIM.get());
        for (int c : colors) GlowTrimItem.addColor(trim, c); // stores under COLORS_TAG + writes the glow preview
        CustomGlint.setGlowing(trim, true);
        CustomGlint.setGlowAnim(trim, safeSpeed, interpolate); // speed + interpolation drive the glow cycle
        if (named && !name.isEmpty()) {
            int rgb = nameColor >= 0 ? nameColor : 0xFFFFFF;
            trim.setHoverName(GlintTrimItem.coloredName(name, rgb));
        }

        // Consume the cost.
        if (redCost > 0) container.removeItem(SLOT_REDSTONE, redCost);
        for (int i = 0; i < DYE_ITEMS.length; i++) if (dyeUsed[i] > 0) container.removeItem(SLOT_DYE_START + i, dyeUsed[i]);
        if (rainbowNeeded > 0) container.removeItem(SLOT_RAINBOW_DYE, rainbowNeeded);
        if (named && !name.isEmpty() && (nameDye != null || nameRainbow)) container.removeItem(SLOT_NAME_DYE, 1);

        ItemStack given = trim.copy(); // addItem empties the stack it is handed, and trim is read below
        if (!sp.addItem(given)) sp.drop(given, false);
        storePrinted(sp, trim);
    }

    /** Storage-library name for a trim stack (a Glint design name, or the Glow Trim sentinel), or null. */
    private static String designName(ItemStack stack) {
        if (stack.getItem() instanceof GlowTrimItem) return GlowTrimItem.STORAGE_KEY;
        ResourceLocation pattern = GlintTrimItem.getPattern(stack);
        if (pattern == null) return null;
        return CustomGlint.designName(pattern);
    }

    // Every design the trim carries, so the ghost it leaves in the library stays re-printable.
    private static void storeTrimDesigns(ServerPlayer sp, ItemStack trim) {
        storeTrimDesigns(sp, trim, true);
    }

    private static void storeTrimDesigns(ServerPlayer sp, ItemStack trim, boolean sync) {
        if (trim.getItem() instanceof GlowTrimItem) { storeDesign(sp, GlowTrimItem.STORAGE_KEY, sync); return; }
        CustomGlint.Data d = CustomGlint.read(trim);
        if (d != null) {
            for (CustomGlint.Layer l : d.layers()) {
                String dn = CustomGlint.designName(l.design());
                if (dn != null) storeDesign(sp, dn, sync);
            }
        }
        String base = designName(trim); // fallback for a trim with no glint Data yet
        if (base != null) storeDesign(sp, base, sync);
    }

    // False on a duplicate or a full library; the caller must not consume the source stack then.
    private static boolean storeDesign(ServerPlayer sp, String name) {
        return storeDesign(sp, name, true);
    }

    private static boolean storeDesign(ServerPlayer sp, String name, boolean sync) {
        List<String> stored = GlintTablePlayerData.storedDesigns(sp);
        if (stored.contains(name) || stored.size() >= MAX_STORED_DESIGNS) return false;
        List<String> updated = new ArrayList<>(stored);
        updated.add(name);
        GlintTablePlayerData.setStoredDesigns(sp, updated);
        if (sync) {
            syncStored(sp, updated);
            checkDesignAdvancements(sp);
        }
        return true;
    }

    private static DyeColor dyeOf(ItemStack stack) {
        return stack.getItem() instanceof DyeItem di ? di.getDyeColor() : null;
    }

    private static int dyeColor(DyeColor dye) {
        if (dye == null) return -1;
        int idx = dye.ordinal();
        if (idx < 0 || idx >= GlintTrimItem.DYE_COLORS.length) return -1;
        return GlintTrimItem.DYE_COLORS[idx] & 0xFFFFFF;
    }

    private boolean isServer() {
        return !player.level().isClientSide();
    }

    /** Right-click on a dye slot is reserved for the screen's color-selection gesture, so block its
     *  pickup/place at the menu level (runs on both sides). Left-click and shift still behave normally. */
    @Override
    public void clicked(int slotId, int button, ClickType clickType, Player clicker) {
        if (clickType == ClickType.PICKUP && button == 1
                && slotId >= SLOT_DYE_START && slotId < SLOT_DYE_START + DYE_ITEMS.length) {
            return;
        }
        super.clicked(slotId, button, clickType, clicker);
    }

    // A shard is dye-slot indices to average, or one custom-hex entry flagged with CUSTOM_FLAG. -1 when it is
    // empty or a dye it needs isn't left in the slot after the running tallies. Charges nothing; collectColors does.
    private int shardRgb(int[] shard, int[] dyeUsed, int rainbowSoFar) {
        if (shard.length == 0) return -1;
        if (shard.length == 1 && (shard[0] & CUSTOM_FLAG) != 0) {
            if (container.getItem(SLOT_RAINBOW_DYE).getCount() < rainbowSoFar + 1) return -1;
            return shard[0] & 0xFFFFFF;
        }
        int r = 0, g = 0, b = 0;
        for (int idx : shard) {
            if (idx < 0 || idx >= DYE_ITEMS.length) return -1;
            ItemStack ds = container.getItem(SLOT_DYE_START + idx);
            if (dyeOf(ds) == null || ds.getCount() < dyeUsed[idx] + 1) return -1;
            int rgb = GlintTrimItem.DYE_COLORS[idx] & 0xFFFFFF;
            r += (rgb >> 16) & 0xFF; g += (rgb >> 8) & 0xFF; b += rgb & 0xFF;
        }
        int n = shard.length;
        return ((r / n) << 16) | ((g / n) << 8) | (b / n);
    }

    // Charges each kept shard's dyes into dyeUsed and returns the rainbow-dye count so far. Glint colours take
    // the opacity's alpha; glow colours are opaque.
    private int collectColors(int[][] shardDyes, int alpha, List<Integer> out, int[] dyeUsed, int rainbowSoFar) {
        for (int[] shard : shardDyes) {
            if (shard.length == 0 || out.size() >= CustomGlint.MAX_COLORS_PER_LAYER) continue;
            int rgb = shardRgb(shard, dyeUsed, rainbowSoFar);
            if (rgb < 0) continue;
            out.add((alpha << 24) | rgb);
            if (isRainbowShard(shard)) rainbowSoFar++;
            else for (int idx : shard) dyeUsed[idx]++;
        }
        return rainbowSoFar;
    }

    /** True when a shard resolves through the single custom-hex entry (costs a rainbow dye) rather than an
     *  average of vanilla dye slots. */
    private static boolean isRainbowShard(int[] shard) {
        return shard.length == 1 && (shard[0] & CUSTOM_FLAG) != 0;
    }

    private static boolean ownsDesign(ServerPlayer sp, ResourceLocation design) {
        String dn = CustomGlint.designName(design);
        return GlintTablePlayerData.storedDesigns(sp).contains(dn);
    }

    private static boolean isAnyTrim(ItemStack stack) {
        return stack.getItem() instanceof GlintTrimItem || stack.getItem() instanceof GlowTrimItem;
    }

    private static boolean isSimTear(ItemStack stack) {
        return stack.getItem() == ModItems.GLINT_TEAR_SIMULTANEOUS.get();
    }

    private static boolean isSeqTear(ItemStack stack) {
        return stack.getItem() == ModItems.GLINT_TEAR_SEQUENTIAL.get();
    }

    private static boolean isRainbowDye(ItemStack stack) {
        return stack.getItem() == ModItems.RAINBOW_DYE.get();
    }

    private static boolean isLayerTear(ItemStack stack) {
        return stack.getItem() instanceof GlintLayerTearItem;
    }

    private static int[] candidateSlots(ItemStack stack) {
        if (isLayerTear(stack))             return new int[]{SLOT_LAYER_TEAR};
        if (isSimTear(stack))               return new int[]{SLOT_TEAR};
        if (isSeqTear(stack))               return new int[]{SLOT_TEAR_SEQ};
        if (stack.is(Items.SLIME_BALL))  return new int[]{SLOT_SLIME};
        if (stack.is(Items.REDSTONE))    return new int[]{SLOT_REDSTONE};
        if (stack.is(Items.GLASS))          return new int[]{SLOT_GLASS};
        if (stack.is(Items.GLOWSTONE_DUST)) return new int[]{SLOT_GLOWSTONE};
        if (stack.is(Items.NAME_TAG))       return new int[]{SLOT_NAMETAG};
        if (isRainbowDye(stack))            return new int[]{SLOT_RAINBOW_DYE};
        DyeColor dye = dyeOf(stack);
        if (dye != null)                    return new int[]{SLOT_DYE_START + dye.getId()};
        return new int[0];
    }

    /** Drag-in deposit (server): the cursor-held trim is dropped onto a scrollable grid. */
    public void depositCarried() {
        if (!(player instanceof ServerPlayer sp)) return;
        ItemStack carried = getCarried();
        if (carried.isEmpty() || !isAnyTrim(carried)) return;
        if (!depositTrim(sp, carried)) return;
        carried.shrink(1);
        setCarried(carried);
    }

    // One trim into the libraries: a painted one into the printed library, a blank one's design into the palette.
    // False when it isn't a trim the libraries take, or they already hold it or are full.
    private static boolean depositTrim(ServerPlayer sp, ItemStack trim) {
        FoundTreasures.note(sp, trim); // a treasure trim stored before the once-a-second scan saw it still counts
        if (isPainted(trim)) {
            boolean stored = storePrinted(sp, trim);
            // A painted trim's design is owned via the printed library, so teach its designs too, keeping the
            // ghost it leaves behind fully re-printable.
            storeTrimDesigns(sp, trim);
            return stored;
        }
        String name = designName(trim);
        return name != null && storeDesign(sp, name);
    }

    // Slots an older table used and this one never fills: a real trim in the main or merge slot (before 1.7.0)
    // and a dye in the glow-colour slot (before manual glow took its colours from the shard strip). Nothing can
    // reach them now, so a trim left in one goes into the libraries like a drag-in deposit, and whatever the
    // libraries refuse, and any dye, goes back to the player.
    private void emptyRetiredSlots(ServerPlayer sp) {
        for (int idx : new int[]{SLOT_TRIM, SLOT_TRIM_B, SLOT_GLOW_DYE}) {
            ItemStack left = container.getItem(idx);
            if (left.isEmpty()) continue;
            ItemStack rest = left.copy();
            container.setItem(idx, ItemStack.EMPTY); // saves the emptied table to the player's data
            if (isAnyTrim(rest) && depositTrim(sp, rest)) rest.shrink(1);
            if (!rest.isEmpty() && !sp.addItem(rest)) sp.drop(rest, false);
        }
    }

    // Only the first copy of each new design or config leaves the bag; the duplicates have nothing to teach.
    public static void depositBagContents(ServerPlayer sp, ItemStack bag) {
        IItemHandler handler = bag.getCapability(ForgeCapabilities.ITEM_HANDLER).orElse(null);
        if (handler == null) return;

        // A bag can carry dozens of trims; syncing on every store would burst a packet per deposit. Defer the
        // library sync through the loop, then push the stored/printed state once at the end.
        int storedBefore = GlintTablePlayerData.storedDesigns(sp).size();
        boolean printedChanged = false;
        for (int i = 0; i < handler.getSlots(); i++) {
            if (!isAnyTrim(handler.getStackInSlot(i))) continue;
            FoundTreasures.note(sp, handler.getStackInSlot(i));
            // Deposit one at a time; each newly-stored copy is consumed, and the moment a copy is a
            // duplicate (or the library is full) it stops on this slot, leaving the rest in the bag.
            while (true) {
                ItemStack s = handler.getStackInSlot(i);
                if (s.isEmpty()) break;
                boolean stored;
                if (isPainted(s)) {
                    stored = storePrinted(sp, s, false);
                    storeTrimDesigns(sp, s, false);
                    if (stored) printedChanged = true;
                } else if (designName(s) != null) {
                    stored = storeDesign(sp, designName(s), false);
                } else break;
                if (!stored) break;
                handler.extractItem(i, 1, false);
            }
        }

        if (GlintTablePlayerData.storedDesigns(sp).size() != storedBefore) {
            syncStored(sp, GlintTablePlayerData.storedDesigns(sp));
            checkDesignAdvancements(sp);
        }
        if (printedChanged) {
            List<ItemStack> printed = new ArrayList<>();
            for (ItemStack s : GlintTablePlayerData.printedTrims(sp)) if (!s.isEmpty()) printed.add(s);
            syncPrinted(sp, printed);
        }

        depositBagMaterials(sp, handler);
    }

    /**
     * Move the bag's table materials (dyes, redstone, slime, glass, glowstone, name tag, tears, rainbow dye)
     * into the player's Glint Table slots, so shift-right-clicking the table also stocks it. Trims are handled
     * by the library deposit above and skipped here. Each material fills its own slot up to the slot's cap; the
     * remainder stays in the bag.
     */
    private static void depositBagMaterials(ServerPlayer sp, IItemHandler handler) {
        SimpleContainer table = new SimpleContainer(TABLE_SIZE);
        GlintTablePlayerData.loadContents(sp, table);
        boolean changed = false;
        for (int i = 0; i < handler.getSlots(); i++) {
            ItemStack s = handler.getStackInSlot(i);
            if (s.isEmpty() || isAnyTrim(s)) continue; // trims go to the library, not the build slots
            int[] targets = candidateSlots(s);
            if (targets.length == 0) continue; // not a table material (e.g. a Black Tear)
            int slot = targets[0];
            int cap = slot == SLOT_NAMETAG ? 1 : SLOT_MAX;
            ItemStack cur = table.getItem(slot);
            if (!cur.isEmpty() && !ItemStack.isSameItemSameTags(cur, s)) continue; // occupied by something else
            int space = cap - cur.getCount();
            if (space <= 0) continue;
            ItemStack pulled = handler.extractItem(i, Math.min(space, s.getCount()), false);
            if (pulled.isEmpty()) continue;
            if (cur.isEmpty()) {
                table.setItem(slot, pulled);
            } else {
                cur.grow(pulled.getCount());
                table.setItem(slot, cur);
            }
            changed = true;
        }
        if (changed) GlintTablePlayerData.saveContents(sp, table);
    }

    /** Withdraw (server): shift-click a trim in the printed library pulls one copy into the player's inventory. */
    public void withdrawPrinted(int index) {
        if (!(player instanceof ServerPlayer sp)) return;
        List<ItemStack> list = GlintTablePlayerData.printedTrims(sp);
        if (index < 0 || index >= list.size()) return;
        ItemStack trim = list.get(index);
        if (trim.isEmpty()) return;
        if (isImportLocked(trim)) return; // an imported trim stays in the library until it's actually crafted
        ItemStack one = trim.copy();
        one.setCount(1);
        if (!sp.addItem(one)) return;

        List<ItemStack> updated = removeAt(list, index);
        GlintTablePlayerData.setPrintedTrims(sp, updated);
        syncPrinted(sp, updated);
    }

    /** The printed library minus the entry at {@code index}, dropping any empties. */
    private static List<ItemStack> removeAt(List<ItemStack> list, int index) {
        List<ItemStack> updated = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            if (i == index) continue;
            ItemStack s = list.get(i);
            if (!s.isEmpty()) updated.add(s);
        }
        return updated;
    }

    /** Delete (server): shift-click a still-locked imported trim in the printed library removes it outright.
     *  Only import-locked (un-crafted) entries can be deleted this way; a real printed trim is withdrawn. */
    public void deletePrinted(int index) {
        if (!(player instanceof ServerPlayer sp)) return;
        List<ItemStack> list = GlintTablePlayerData.printedTrims(sp);
        if (index < 0 || index >= list.size()) return;
        ItemStack trim = list.get(index);
        if (trim.isEmpty() || !isImportLocked(trim)) return; // only imported, un-crafted entries are deletable

        List<ItemStack> updated = removeAt(list, index);
        GlintTablePlayerData.setPrintedTrims(sp, updated);
        syncPrinted(sp, updated);
    }

    /** Delete (server): an op removes one of the server's shared blueprint trims. Requires op permission on a
     *  dedicated server; deletes the matching config file and re-syncs the shared list to the player. */
    public void deleteServerBlueprint(ServerPlayer sp, String name) {
        if (!sp.level().getServer().isDedicatedServer()) return; // single-player uses the client store
        if (!sp.hasPermissions(2)) return; // ops only (level 2)
        if (!ServerBlueprints.safeName(name)) return;
        ServerBlueprints.delete(name);
        ServerBlueprints.syncTo(sp);
    }

    /** Give the player a free blank trim of a palette design (shift-click in the left grid). */
    public void giveDesignCopy(String name) {
        if (!(player instanceof ServerPlayer sp)) return;
        // The left palette is built from the player's stored designs, so only hand out a design they've
        // actually stored. A forged packet can't mint an unowned design. The glow-trim template is always
        // craftable, so it's allowed unconditionally.
        if (!GlowTrimItem.STORAGE_KEY.equals(name) && !GlintTablePlayerData.storedDesigns(sp).contains(name)) return;
        ItemStack stack;
        if (GlowTrimItem.STORAGE_KEY.equals(name)) {
            stack = new ItemStack(ModItems.GLOW_TRIM.get());
        } else {
            stack = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(stack, CustomGlint.designFromName(name));
        }
        if (!sp.addItem(stack)) sp.drop(stack, false); // don't void the trim on a full inventory (matches print())
    }

    @Override
    public ItemStack quickMoveStack(Player player, int index) {
        Slot slot = this.slots.get(index);
        if (slot == null || !slot.hasItem()) return ItemStack.EMPTY;

        ItemStack stack = slot.getItem();
        ItemStack original = stack.copy();

        if (index < TABLE_SIZE) {
            if (!moveItemStackTo(stack, INV_START, INV_END, true)) return ItemStack.EMPTY;
        } else if (isAnyTrim(stack) && (isPainted(stack) || designName(stack) != null)) {
            if (player instanceof ServerPlayer sp && !depositTrim(sp, stack)) return ItemStack.EMPTY;
            stack.shrink(1);
            if (stack.isEmpty()) slot.set(ItemStack.EMPTY);
            else slot.setChanged();
            return ItemStack.EMPTY;
        } else {
            int[] candidates = candidateSlots(stack);
            if (candidates.length == 0) return ItemStack.EMPTY;
            boolean moved = false;
            for (int c : candidates) {
                if (moveItemStackTo(stack, c, c + 1, false)) {
                    moved = true;
                    if (stack.isEmpty()) break;
                }
            }
            if (!moved) return ItemStack.EMPTY;
        }

        if (stack.isEmpty()) slot.set(ItemStack.EMPTY);
        else slot.setChanged();

        if (stack.getCount() == original.getCount()) return ItemStack.EMPTY;
        slot.onTake(player, stack);
        return original;
    }

    @Override
    public boolean stillValid(Player player) {
        return stillValid(access, player, ModBlocks.GLINT_TABLE_BLOCK.get());
    }

    private static final class ToggleDyeSlot extends Slot {
        private final BooleanSupplier active;

        ToggleDyeSlot(Container container, int index, int x, int y, BooleanSupplier active) {
            super(container, index, x, y);
            this.active = active;
        }

        @Override
        public boolean mayPlace(ItemStack stack) {
            return dyeOf(stack) != null || isRainbowDye(stack);
        }

        @Override
        public int getMaxStackSize() {
            return SLOT_MAX;
        }

        @Override
        public boolean isActive() {
            return active.getAsBoolean();
        }
    }

    /** Slot that only accepts items matching a predicate and caps its own stack size. */
    private static final class FilteredSlot extends Slot {
        private final Predicate<ItemStack> filter;
        private final int max;

        FilteredSlot(Container container, int index, int x, int y, Predicate<ItemStack> filter, int max) {
            super(container, index, x, y);
            this.filter = filter;
            this.max = max;
        }

        @Override
        public boolean mayPlace(ItemStack stack) {
            return filter.test(stack);
        }

        @Override
        public int getMaxStackSize() {
            return max;
        }
    }
}
