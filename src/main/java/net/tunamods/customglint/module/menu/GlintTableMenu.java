package net.tunamods.customglint.module.menu;

import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.Container;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.ContainerLevelAccess;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.neoforged.neoforge.items.IItemHandler;
import net.tunamods.customglint.module.item.GlintBagItem;
import net.minecraft.world.item.Items;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.advancement.EightByEightTrimTrigger;
import net.tunamods.customglint.module.advancement.ModTriggers;
import net.tunamods.customglint.module.block.ModBlocks;
import net.tunamods.customglint.module.item.ModComponents;
import net.tunamods.customglint.module.item.ModItems;
import net.tunamods.customglint.module.item.GlintLayerTearItem;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.GlowTrimItem;
import net.tunamods.customglint.module.blueprint.FoundTreasures;
import net.tunamods.customglint.module.blueprint.ServerBlueprints;
import net.tunamods.customglint.module.network.GlintApplyPacket;
import net.tunamods.customglint.module.network.GlintPrintedSyncPacket;
import net.tunamods.customglint.module.network.GlintStoredSyncPacket;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Server-side container for the Glint Table.
 *
 * Slot layout (table container, size {@value #TABLE_SIZE}):
 * <pre>
 *   0          main trim slot: retired, the screen draws the build's ghost over it
 *   1..5       slime (scale) / redstone (speed) / glass (opacity) / glowstone (glow) / name tag (name)
 *   6          merge / layer slot: retired, the screen draws the picked donor's ghost over it
 *   7          simultaneous-tear slot (paired with slot 27, the sequential tear, under a shared toggle)
 *   8..23      16 dye slots (one per {@link DyeColor})
 *   24         name-color dye (shown when Name)
 *   25         glow-color dye: retired, manual glow takes its colors from the shard strip
 *   26         layer-tear slot (one consumed per extra layer)
 *   27         sequential-tear slot (paired with slot 7 under the shared Sim/Seq toggle)
 *   28         rainbow dye, the 17th dye-bar cell: pays for custom-hex colors
 * </pre>
 * followed by the standard 36 player-inventory slots.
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
    public static final int SLOT_NAME_DYE  = SLOT_DYE_START + 16;
    public static final int SLOT_GLOW_DYE  = SLOT_NAME_DYE + 1;
    public static final int SLOT_LAYER_TEAR = SLOT_GLOW_DYE + 1;
    public static final int SLOT_TEAR_SEQ  = SLOT_LAYER_TEAR + 1;
    public static final int SLOT_RAINBOW_DYE = SLOT_TEAR_SEQ + 1;

    // Marks a custom-hex color in a print packet's shard array (CUSTOM_FLAG | rgb), as the screen encodes it.
    private static final int CUSTOM_FLAG = 0x40000000;

    public static final int TABLE_SIZE = SLOT_RAINBOW_DYE + 1;

    // Every table slot but the name tag, which holds one.
    private static final int SLOT_MAX = 64;

    private static final int INV_START = TABLE_SIZE;
    private static final int INV_END   = TABLE_SIZE + 36;

    // Both libraries fill from client-sent data and are saved with the player.
    private static final int MAX_LIBRARY_ENTRIES = 128;
    private static final int MAX_STORED_DESIGNS = MAX_LIBRARY_ENTRIES;
    private static final int MAX_PRINTED_TRIMS = MAX_LIBRARY_ENTRIES;

    // Data-pack designs don't count toward the collection advancements.
    private static final Set<String> BASE_DESIGN_NAMES = baseDesignNames();

    // Set only inside depositBagContents: the store helpers skip their own sync and one goes out at the end.
    private static boolean deferLibrarySync = false;

    // Client side: the screen shows the name dye slot while Name is on.
    public boolean showNameDye = false;

    // By DyeColor.getId().
    public static final Item[] DYE_ITEMS = {
            Items.WHITE_DYE, Items.ORANGE_DYE, Items.MAGENTA_DYE, Items.LIGHT_BLUE_DYE,
            Items.YELLOW_DYE, Items.LIME_DYE, Items.PINK_DYE, Items.GRAY_DYE,
            Items.LIGHT_GRAY_DYE, Items.CYAN_DYE, Items.PURPLE_DYE, Items.BLUE_DYE,
            Items.BROWN_DYE, Items.GREEN_DYE, Items.RED_DYE, Items.BLACK_DYE
    };

    // On the server GlintTableBlockEntity.createMenu builds it from the player's GLINT_TABLE_CONTENTS attachment
    // and saves it back on every change. The client's is a transient mirror.
    private final Container container;
    private final ContainerLevelAccess access;
    private final Player player;

    public GlintTableMenu(int containerId, Inventory inventory, RegistryFriendlyByteBuf extraData) {
        this(containerId, inventory, new SimpleContainer(TABLE_SIZE) {
            @Override
            public int getMaxStackSize() {
                return SLOT_MAX; // the server container's cap
            }
        }, ContainerLevelAccess.NULL);
    }

    public GlintTableMenu(int containerId, Inventory inventory, Container container, ContainerLevelAccess access) {
        super(ModMenuTypes.GLINT_TABLE_MENU.get(), containerId);
        this.container = container;
        this.access = access;
        this.player = inventory.player;

        // Slots are added in container-index order, so menu.slots.get(i) is container slot i: the screen looks
        // slots up by SLOT_* constant. Only x and y vary. Keep the add order.
        // The main and merge trim slots refuse placement: the screen turns a placed trim into a library deposit
        // and a ghost preview, so neither ever holds a real item. They stay for layout, the ghost draws over them.
        addSlot(new FilteredSlot(container, SLOT_TRIM,      136, 19,  s -> false,                      SLOT_MAX));
        addSlot(new FilteredSlot(container, SLOT_SLIME,     90,  154, s -> s.is(Items.SLIME_BALL), SLOT_MAX));
        addSlot(new FilteredSlot(container, SLOT_REDSTONE,  18,  154, s -> s.is(Items.REDSTONE),   SLOT_MAX));
        addSlot(new FilteredSlot(container, SLOT_GLASS,     54,  154, s -> s.is(Items.GLASS),           SLOT_MAX));
        addSlot(new FilteredSlot(container, SLOT_GLOWSTONE, 233, 154, s -> s.is(Items.GLOWSTONE_DUST),  SLOT_MAX));
        addSlot(new FilteredSlot(container, SLOT_NAMETAG,   267, 154, s -> s.is(Items.NAME_TAG),         1));
        addSlot(new FilteredSlot(container, SLOT_TRIM_B,    188, 19,  s -> false,                      SLOT_MAX));
        addSlot(new FilteredSlot(container, SLOT_TEAR,      292, 154, GlintTableMenu::isSimTear,        SLOT_MAX));

        // 17 cells with the rainbow dye, centered: 17 * 18 = 306 wide, so x starts at 18.
        for (int i = 0; i < 16; i++) {
            Item dyeItem = DYE_ITEMS[i];
            addSlot(new FilteredSlot(container, SLOT_DYE_START + i, 18 + i * 18, 222, s -> s.getItem() == dyeItem, SLOT_MAX));
        }

        // Active client-side only when toggled on; always active server-side so placement is accepted.
        addSlot(new ToggleDyeSlot(container, SLOT_NAME_DYE, 195, 184, () -> isServer() || showNameDye));
        addSlot(new ToggleDyeSlot(container, SLOT_GLOW_DYE, 195, 202, () -> false)); // retired, see emptyRetiredSlots

        addSlot(new FilteredSlot(container, SLOT_LAYER_TEAR, 162, 20, GlintTableMenu::isLayerTear, SLOT_MAX));
        addSlot(new FilteredSlot(container, SLOT_TEAR_SEQ, 310, 154, GlintTableMenu::isSeqTear, SLOT_MAX));
        addSlot(new FilteredSlot(container, SLOT_RAINBOW_DYE, 18 + 16 * 18, 222, GlintTableMenu::isRainbowDye, SLOT_MAX));

        addStandardInventorySlots(inventory, 90, 252);

        if (player instanceof ServerPlayer sp) {
            emptyRetiredSlots(sp);
            consolidatePrintedLibrary(sp); // drop any leftover ghost that a real trim already covers
            syncStoredTo(sp);
            syncPrintedTo(sp);
            // On a dedicated server, push the shared blueprint trims so the client can list them alongside its
            // own personal ones. The integrated (single-player) server skips this: the client's local config
            // scan already covers the very same directory, so syncing would just duplicate every entry.
            if (sp.level().getServer().isDedicatedServer()) ServerBlueprints.syncTo(sp);
            // Re-check the design-collection advancements on open so a player who already owns designs from
            // before this feature existed (or via another path) still earns them.
            checkDesignAdvancements(sp);
        }
    }

    // On join, for the Glint Guide's design grid, which can be read before any table is opened.
    public static void syncStoredTo(ServerPlayer sp) {
        PacketDistributor.sendToPlayer(sp, new GlintStoredSyncPacket(new ArrayList<>(sp.getData(ModAttachments.STORED_DESIGNS.get()))));
    }

    private static void syncPrintedTo(ServerPlayer sp) {
        List<ItemStack> printed = new ArrayList<>();
        for (ItemStack s : sp.getData(ModAttachments.PRINTED_TRIMS.get())) if (!s.isEmpty()) printed.add(s);
        PacketDistributor.sendToPlayer(sp, new GlintPrintedSyncPacket(printed));
    }

    private static Set<String> baseDesignNames() {
        Set<String> set = new HashSet<>();
        for (Identifier d : CustomGlint.PATTERNS)
            set.add(CustomGlint.designName(d));
        return set;
    }

    public static void checkDesignAdvancements(ServerPlayer sp) {
        int collected = 0;
        for (String s : sp.getData(ModAttachments.STORED_DESIGNS.get())) if (BASE_DESIGN_NAMES.contains(s)) collected++;
        ModTriggers.DESIGNS_COLLECTED.get().trigger(sp, collected, BASE_DESIGN_NAMES.size());
    }

    // A painted trim goes into the printed library. A blank one teaches its design to the left palette.
    public static boolean isPainted(ItemStack stack) {
        if (stack.getItem() instanceof GlintTrimItem) {
            return GlintTrimItem.getColors(stack).length > 0 || GlintTrimItem.isGlowing(stack);
        }
        if (stack.getItem() instanceof GlowTrimItem) {
            return GlowTrimItem.getColors(stack).length > 0;
        }
        return false;
    }

    /** Records one finished painted trim into the player's printed library (deduped, capped) + syncs.
     *  Returns true only if it actually stored: false on a dedup hit or at the cap, so deposit callers can
     *  leave the physical trim in place instead of consuming it for nothing.
     *
     *  Crafting a trim that matches a dimmed IMPORTED entry clears its lock (un-dims it, makes it
     *  withdrawable) instead of appending a duplicate, so importing a trim then building it "pays off" the
     *  import. Matching is by {@link #trimSignature} (glint layers + glow, ignoring seed / custom name). */
    private static boolean storePrinted(ServerPlayer sp, ItemStack trim) {
        List<ItemStack> list = sp.getData(ModAttachments.PRINTED_TRIMS.get());
        String sig = trimSignature(trim);

        // First pass: unlock a matching import if one is dimmed in the library.
        List<ItemStack> cleaned = new ArrayList<>();
        boolean unlocked = false;
        for (ItemStack s : list) {
            if (s.isEmpty()) continue;
            if (!unlocked && isImportLocked(s) && trimSignature(s).equals(sig)) {
                ItemStack u = s.copy();
                u.remove(ModComponents.IMPORT_LOCKED.get());
                cleaned.add(u);
                unlocked = true;
            } else {
                cleaned.add(s);
            }
        }
        if (unlocked) {
            cleaned = consolidateGhosts(cleaned); // the just-unlocked real shadows any other matching ghost
            sp.setData(ModAttachments.PRINTED_TRIMS.get(), cleaned);
            if (!deferLibrarySync) syncPrintedTo(sp);
            return true;
        }

        for (ItemStack s : cleaned) if (ItemStack.isSameItemSameComponents(s, trim)) return false;
        if (cleaned.size() >= MAX_PRINTED_TRIMS) return false;
        ItemStack one = trim.copy();
        one.setCount(1);
        cleaned.add(one);
        cleaned = consolidateGhosts(cleaned); // the new real shadows any matching import ghost
        sp.setData(ModAttachments.PRINTED_TRIMS.get(), cleaned);
        if (!deferLibrarySync) syncPrintedTo(sp);
        return true;
    }

    private static boolean isImportLocked(ItemStack stack) {
        return Boolean.TRUE.equals(stack.get(ModComponents.IMPORT_LOCKED.get()));
    }

    // A real trim wins over an import ghost of the same signature. The same list comes back when nothing changed.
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

    private static void consolidatePrintedLibrary(ServerPlayer sp) {
        List<ItemStack> list = sp.getData(ModAttachments.PRINTED_TRIMS.get());
        List<ItemStack> cleaned = consolidateGhosts(list);
        if (cleaned != list) sp.setData(ModAttachments.PRINTED_TRIMS.get(), cleaned);
    }

    // Seed and custom name are left out: a rolled chromatic seed must not block the match, and reproducing the
    // glint and glow is enough to craft an import.
    private static String trimSignature(ItemStack stack) {
        StringBuilder sb = new StringBuilder();
        CustomGlint.Data d = CustomGlint.read(stack);
        if (d != null) {
            for (CustomGlint.Layer l : d.layers()) {
                sb.append(l.design()).append('|');
                for (int c : l.colors()) sb.append(Integer.toHexString(c)).append(',');
                // A single-colour layer renders identically whether "simultaneous" or not, and the two build
                // paths set that flag differently for such layers (import normalizes every layer, print only
                // the active one). Canonicalize it to false so the same trim, imported vs printed, hashes the
                // same, otherwise it shows up as a duplicate the print-unlock never consolidates.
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

    public static void withOpenMenu(IPayloadContext ctx, BiConsumer<ServerPlayer, GlintTableMenu> action) {
        ctx.enqueueWork(() -> {
            if (ctx.player() instanceof ServerPlayer sp && sp.containerMenu instanceof GlintTableMenu m) {
                action.accept(sp, m);
            }
        });
    }

    public void importTrim(CustomGlint.Layer[] layers, boolean glowing, int[] glowColors, String name, int nameColor) {
        if (!(player instanceof ServerPlayer sp)) return;
        if (layers.length == 0) return;
        CustomGlint.Layer[] withSeeds = CustomGlint.ensureChromaticSeeds(layers);
        // A single-color layer is always sequential (simultaneous needs 2+ colors to mean anything, and
        // print() builds it that way), so store the import the same way it will be crafted, otherwise the
        // exact-match unlock would never fire on a 1-color import.
        for (int i = 0; i < withSeeds.length; i++) {
            CustomGlint.Layer l = withSeeds[i];
            if (l.simultaneous() && l.colors().length < 2) withSeeds[i] = l.withSimultaneous(false);
        }

        ItemStack trim = GlintTrimItem.finishedTrim(withSeeds, glowing, glowColors, name, GlintApplyPacket.nameRgb(nameColor));

        // Owning the designs makes the trim buildable; without this the print's ownsDesign gate would keep the
        // import permanently locked. Blank designs are already freely craftable, so this leaks only the pattern.
        for (CustomGlint.Layer l : withSeeds) storeDesign(sp, CustomGlint.designName(l.design()));

        storePrintedImport(sp, trim);
    }

    private static boolean storePrintedImport(ServerPlayer sp, ItemStack trim) {
        List<ItemStack> list = sp.getData(ModAttachments.PRINTED_TRIMS.get());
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
        one.set(ModComponents.IMPORT_LOCKED.get(), true);
        updated.add(one);
        sp.setData(ModAttachments.PRINTED_TRIMS.get(), updated);
        syncPrintedTo(sp);
        return true;
    }

    // Builds the trim from the sent values and the dye and material slots, charges the cost and gives it to the
    // player. Does nothing when a check fails.
    public void print(String designId, float speed, float scale, int opacity,
                      boolean glow, boolean glowAuto, boolean named, String name, boolean simultaneous,
                      int scrollDir, float scrollOffset, boolean interpolate, int nameHex, int[][] shardDyes,
                      CustomGlint.Layer[] belowLayers, CustomGlint.Layer[] aboveLayers, int[][] glowShardDyes) {
        if (!(player instanceof ServerPlayer sp)) return;
        // Out of range it would wrap the alpha byte and dodge the glass cost.
        opacity = Math.max(0, Math.min(8, opacity));
        speed = CustomGlint.clampStep(speed);
        scale = CustomGlint.clampStep(scale);
        scrollOffset = CustomGlint.clampOffset(scrollOffset);
        if (scrollDir < CustomGlint.SCROLL_STATIC || scrollDir > CustomGlint.SCROLL_SE) scrollDir = CustomGlint.SCROLL_E;
        Identifier design = Identifier.tryParse(designId);
        if (design == null || !ownsDesign(sp, design)) return;
        // The screen refuses this build too, and the packet carries more layers a side than a trim may hold.
        if (belowLayers.length + aboveLayers.length + 1 > CustomGlint.MAX_LAYERS) return;
        for (CustomGlint.Layer l : belowLayers) if (!ownsDesign(sp, l.design())) return;
        for (CustomGlint.Layer l : aboveLayers) if (!ownsDesign(sp, l.design())) return;

        // Every color shard on every layer charges its own dye: a shade used twice costs two. dyeUsed is the
        // running count per shade, so each color is checked against what the slot still holds.
        int[] dyeUsed = new int[DYE_ITEMS.length];
        List<Integer> newColors = new ArrayList<>();
        int rainbowNeeded = collectColors(shardDyes, CustomGlint.opacityAlpha(opacity), newColors, dyeUsed, 0);
        if (newColors.isEmpty()) return;
        // The committed layers' dyes stack on top of the active layer's.
        int committedRainbow = 0;
        for (CustomGlint.Layer l : belowLayers) committedRainbow += PrintCost.tallyLayerDyes(l, dyeUsed);
        for (CustomGlint.Layer l : aboveLayers) committedRainbow += PrintCost.tallyLayerDyes(l, dyeUsed);
        for (int i = 0; i < DYE_ITEMS.length; i++) {
            if (dyeUsed[i] == 0) continue;
            ItemStack ds = container.getItem(SLOT_DYE_START + i);
            if (ds.get(DataComponents.DYE) == null || ds.getCount() < dyeUsed[i]) return;
        }
        if (container.getItem(SLOT_RAINBOW_DYE).getCount() < rainbowNeeded + committedRainbow) return;
        rainbowNeeded += committedRainbow;

        // The same cost the screen shows. Two or more colors on the active layer take a mode tear, and the
        // layer keeps its chosen mode: a missing tear blocks the print, it never prints the other mode.
        boolean activeMulti = newColors.size() >= 2;
        PrintCost cost = PrintCost.glint(speed, scale, opacity, simultaneous, activeMulti, glow,
                Arrays.asList(belowLayers), Arrays.asList(aboveLayers));
        if (container.getItem(SLOT_REDSTONE).getCount() < cost.redstone()) return;
        if (container.getItem(SLOT_SLIME).getCount() < cost.slime()) return;
        if (container.getItem(SLOT_GLASS).getCount() < cost.glass()) return;
        if (container.getItem(SLOT_GLOWSTONE).getCount() < cost.glowstone()) return;
        if (container.getItem(SLOT_LAYER_TEAR).getCount() < cost.layerTears()) return;
        if (container.getItem(SLOT_TEAR).getCount() < cost.simTears()) return;
        if (container.getItem(SLOT_TEAR_SEQ).getCount() < cost.seqTears()) return;
        if (named && container.getItem(SLOT_NAMETAG).isEmpty()) return;
        DyeColor nameDye = container.getItem(SLOT_NAME_DYE).get(DataComponents.DYE);
        boolean nameRainbow = isRainbowDye(container.getItem(SLOT_NAME_DYE));
        int nameColor = nameRainbow ? nameHex : dyeColor(nameDye);

        // Manual glow colors come from the glow shards, under the same per-layer cap. Auto glow and glow off
        // have none.
        List<Integer> glowColors = new ArrayList<>();
        if (glow && !glowAuto) {
            rainbowNeeded = collectColors(glowShardDyes, 0xFF, glowColors, dyeUsed, rainbowNeeded);
            if (glowColors.isEmpty()) return;
        }

        ItemStack trim = new ItemStack(ModItems.GLINT_TRIM.get());
        for (int c : newColors) GlintTrimItem.addColor(trim, c);
        GlintTrimItem.setSpeed(trim, speed);
        GlintTrimItem.setScale(trim, scale);
        GlintTrimItem.setScrollDir(trim, scrollDir);
        GlintTrimItem.setScrollOffset(trim, scrollOffset);
        GlintTrimItem.setPattern(trim, design);
        GlintTrimItem.setGlowing(trim, glow);
        CustomGlint.setGlowing(trim, glow);
        if (!glowColors.isEmpty())
            CustomGlint.setGlowColors(trim, glowColors.stream().mapToInt(Integer::intValue).toArray());
        if (named && !name.isEmpty()) setCustomName(trim, name, nameColor >= 0 ? nameColor : 0xFFFFFF);
        // The active layer goes in last with its smooth-or-step and mode; write() keeps the glow set above.
        int seed = CustomGlint.isChromatic(design) ? CustomGlint.randomChromaticSeed() : 0;
        CustomGlint.Layer active = new CustomGlint.Layer(design, GlintTrimItem.getColors(trim), speed, interpolate,
                scale, simultaneous && activeMulti, scrollDir, scrollOffset, seed);
        if (seed != 0) GlintTrimItem.setSeed(trim, seed);
        List<CustomGlint.Layer> all = new ArrayList<>();
        Collections.addAll(all, belowLayers);
        all.add(active);
        Collections.addAll(all, aboveLayers);
        CustomGlint.write(trim, CustomGlint.ensureChromaticSeeds(all.toArray(new CustomGlint.Layer[0])));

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

        ModTriggers.triggerTrimMilestones(sp, newColors.size(), CustomGlint.read(trim));
    }

    // A Glow Trim carries no design, layers, scale or opacity, only its glow colors and their cycle.
    public void printGlow(int[][] shardDyes, float speed, boolean interpolate, boolean named, String name, int nameHex) {
        if (!(player instanceof ServerPlayer sp)) return;
        float safeSpeed = CustomGlint.clampStep(speed);
        int redCost = PrintCost.glowTrim(safeSpeed).redstone();
        if (container.getItem(SLOT_REDSTONE).getCount() < redCost) return;

        List<Integer> colors = new ArrayList<>();
        int[] dyeUsed = new int[DYE_ITEMS.length];
        int rainbowNeeded = collectColors(shardDyes, 0xFF, colors, dyeUsed, 0);
        if (colors.isEmpty()) return;

        // The name tag is a gate and is not consumed; the name dye supplies the color.
        DyeColor nameDye = container.getItem(SLOT_NAME_DYE).get(DataComponents.DYE);
        boolean nameRainbow = isRainbowDye(container.getItem(SLOT_NAME_DYE));
        int nameColor = nameRainbow ? nameHex : dyeColor(nameDye);
        if (named && !name.isEmpty() && container.getItem(SLOT_NAMETAG).isEmpty()) return;

        ItemStack trim = new ItemStack(ModItems.GLOW_TRIM.get());
        for (int c : colors) GlowTrimItem.addColor(trim, c);
        CustomGlint.setGlowing(trim, true);
        CustomGlint.setGlowAnim(trim, safeSpeed, interpolate);
        if (named && !name.isEmpty()) setCustomName(trim, name, nameColor >= 0 ? nameColor : 0xFFFFFF);

        if (redCost > 0) container.removeItem(SLOT_REDSTONE, redCost);
        for (int i = 0; i < DYE_ITEMS.length; i++) if (dyeUsed[i] > 0) container.removeItem(SLOT_DYE_START + i, dyeUsed[i]);
        if (rainbowNeeded > 0) container.removeItem(SLOT_RAINBOW_DYE, rainbowNeeded);
        if (named && !name.isEmpty() && (nameDye != null || nameRainbow)) container.removeItem(SLOT_NAME_DYE, 1);

        ItemStack given = trim.copy(); // addItem empties the stack it is handed, and trim is stored below
        if (!sp.addItem(given)) sp.drop(given, false);
        storePrinted(sp, trim);
    }

    private static void setCustomName(ItemStack trim, String name, int rgb) {
        trim.set(DataComponents.CUSTOM_NAME, GlintTrimItem.coloredName(name, rgb));
    }

    @Nullable
    private static String designName(ItemStack stack) {
        if (stack.getItem() instanceof GlowTrimItem) return GlowTrimItem.STORAGE_KEY;
        Identifier pattern = GlintTrimItem.getPattern(stack);
        if (pattern == null) return null;
        return CustomGlint.designName(pattern);
    }

    // Every layer's design, so a trim left in the library can be printed again from its ghost.
    private static void storeTrimDesigns(ServerPlayer sp, ItemStack trim) {
        if (trim.getItem() instanceof GlowTrimItem) { storeDesign(sp, GlowTrimItem.STORAGE_KEY); return; }
        CustomGlint.Data d = CustomGlint.read(trim);
        if (d != null) {
            for (CustomGlint.Layer l : d.layers()) storeDesign(sp, CustomGlint.designName(l.design()));
        }
        String base = designName(trim); // fallback for a trim with no glint Data yet
        if (base != null) storeDesign(sp, base);
    }

    private static boolean storeDesign(ServerPlayer sp, String name) {
        List<String> stored = sp.getData(ModAttachments.STORED_DESIGNS.get());
        if (stored.contains(name) || stored.size() >= MAX_STORED_DESIGNS) return false;
        // Copy before mutating, the decoded attachment list is immutable.
        List<String> updated = new ArrayList<>(stored);
        updated.add(name);
        sp.setData(ModAttachments.STORED_DESIGNS.get(), updated);
        if (!deferLibrarySync) syncStoredTo(sp);
        checkDesignAdvancements(sp);
        return true;
    }

    // 0xRRGGBB, or -1 for none.
    private static int dyeColor(DyeColor dye) {
        if (dye == null) return -1;
        int idx = dye.ordinal();
        if (idx < 0 || idx >= GlintTrimItem.DYE_COLORS.length) return -1;
        return GlintTrimItem.DYE_COLORS[idx] & 0xFFFFFF;
    }

    // A shard is dye-slot indices to average, or one custom-hex entry flagged with CUSTOM_FLAG. -1 when it is
    // empty or a dye it needs isn't left in the slot after the running tallies. Charges nothing; collectColors does.
    private int shardRgb(int[] shard, int[] dyeUsed, int rainbowSoFar) {
        if (shard.length == 0) return -1;
        if (isRainbowShard(shard)) {
            return container.getItem(SLOT_RAINBOW_DYE).getCount() < rainbowSoFar + 1 ? -1 : shard[0] & 0xFFFFFF;
        }
        int r = 0, g = 0, b = 0;
        for (int idx : shard) {
            if (idx < 0 || idx >= DYE_ITEMS.length) return -1;
            ItemStack ds = container.getItem(SLOT_DYE_START + idx);
            if (ds.get(DataComponents.DYE) == null || ds.getCount() < dyeUsed[idx] + 1) return -1;
            int rgb = GlintTrimItem.DYE_COLORS[idx] & 0xFFFFFF;
            r += (rgb >> 16) & 0xFF; g += (rgb >> 8) & 0xFF; b += rgb & 0xFF;
        }
        int n = shard.length;
        return ((r / n) << 16) | ((g / n) << 8) | (b / n); // equal-weight blend (matches the client)
    }

    private static boolean isRainbowShard(int[] shard) {
        return shard.length == 1 && (shard[0] & CUSTOM_FLAG) != 0;
    }

    // Charges each kept shard's dyes into dyeUsed and returns the rainbow-dye count so far. Glint colors take
    // the opacity's alpha; glow colors are opaque.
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

    private boolean isServer() {
        return !player.level().isClientSide();
    }

    // Right-click on a dye slot is the screen's color-selection gesture. Blocked here, on both sides, because the
    // screen's own click-swallow misses release and drag edge cases under fast spam.
    @Override
    public void clicked(int slotId, int button, ContainerInput input, Player clicker) {
        if (input == ContainerInput.PICKUP && button == 1
                && slotId >= SLOT_DYE_START && slotId < SLOT_DYE_START + 16) {
            return;
        }
        super.clicked(slotId, button, input, clicker);
    }

    private static boolean ownsDesign(ServerPlayer sp, Identifier design) {
        String dn = CustomGlint.designName(design);
        return sp.getData(ModAttachments.STORED_DESIGNS.get()).contains(dn);
    }

    public static boolean isAnyTrim(ItemStack stack) {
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
        if (stack.is(Items.SLIME_BALL))     return new int[]{SLOT_SLIME};
        if (stack.is(Items.REDSTONE))       return new int[]{SLOT_REDSTONE};
        if (stack.is(Items.GLASS))          return new int[]{SLOT_GLASS};
        if (stack.is(Items.GLOWSTONE_DUST)) return new int[]{SLOT_GLOWSTONE};
        if (stack.is(Items.NAME_TAG))       return new int[]{SLOT_NAMETAG};
        if (isRainbowDye(stack))            return new int[]{SLOT_RAINBOW_DYE};
        DyeColor dye = stack.get(DataComponents.DYE);
        if (dye != null)                    return new int[]{SLOT_DYE_START + dye.getId()};
        return new int[0];
    }

    // The grids aren't real slots, so dropping the cursor-held trim on one is the drag form of a shift-click.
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

    // Slots an older table used and this one never fills: a real trim in the main or merge slot (1.6.0) and a
    // dye in the glow-color slot (before manual glow took its colors from the shard strip). Nothing can reach
    // them now, so a trim left in one goes into the libraries like a drag-in deposit, and whatever the libraries
    // refuse, and any dye, goes back to the player.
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

    // Only the first of each new design or painted trim is taken from the bag. Duplicates stay in it.
    public static void depositBagContents(ServerPlayer sp, ItemStack bag) {
        IItemHandler handler = GlintBagItem.createHandler(bag);

        int storedBefore = sp.getData(ModAttachments.STORED_DESIGNS.get()).size();
        boolean printedChanged = false;
        deferLibrarySync = true;
        try {
            for (int i = 0; i < handler.getSlots(); i++) {
                if (!isAnyTrim(handler.getStackInSlot(i))) continue;
                FoundTreasures.note(sp, handler.getStackInSlot(i));
                // Deposit one at a time; each newly-stored copy is consumed, and the moment a copy is a
                // duplicate (or the library is full) we stop on this slot, leaving the rest in the bag.
                while (true) {
                    ItemStack s = handler.getStackInSlot(i);
                    if (s.isEmpty()) break;
                    boolean stored;
                    if (isPainted(s)) {
                        stored = storePrinted(sp, s);
                        storeTrimDesigns(sp, s);
                        if (stored) printedChanged = true;
                    } else if (designName(s) != null) {
                        stored = storeDesign(sp, designName(s));
                    } else break;
                    if (!stored) break;
                    handler.extractItem(i, 1, false);
                }
            }
        } finally {
            deferLibrarySync = false;
        }

        if (sp.getData(ModAttachments.STORED_DESIGNS.get()).size() != storedBefore) {
            syncStoredTo(sp);
            checkDesignAdvancements(sp);
        }
        if (printedChanged) syncPrintedTo(sp);

        depositBagMaterials(sp, handler);
    }

    // Each material fills its own table slot up to the slot's cap. The rest stays in the bag.
    private static void depositBagMaterials(ServerPlayer sp, IItemHandler handler) {
        SimpleContainer table = new SimpleContainer(TABLE_SIZE);
        sp.getData(ModAttachments.GLINT_TABLE_CONTENTS.get()).copyInto(table.getItems());
        boolean changed = false;
        for (int i = 0; i < handler.getSlots(); i++) {
            ItemStack s = handler.getStackInSlot(i);
            if (s.isEmpty() || isAnyTrim(s)) continue;
            int[] targets = candidateSlots(s);
            if (targets.length == 0) continue;
            int slot = targets[0];
            int cap = slot == SLOT_NAMETAG ? 1 : SLOT_MAX;
            ItemStack cur = table.getItem(slot);
            if (!cur.isEmpty() && !ItemStack.isSameItemSameComponents(cur, s)) continue;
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
        if (changed) sp.setData(ModAttachments.GLINT_TABLE_CONTENTS.get(), ItemContainerContents.fromItems(table.getItems()));
    }

    public void withdrawPrinted(int index) {
        if (!(player instanceof ServerPlayer sp)) return;
        List<ItemStack> list = sp.getData(ModAttachments.PRINTED_TRIMS.get());
        if (index < 0 || index >= list.size()) return;
        ItemStack trim = list.get(index);
        if (trim.isEmpty()) return;
        if (isImportLocked(trim)) return;
        ItemStack one = trim.copy();
        one.setCount(1);
        if (!sp.addItem(one)) return; // inventory full, leave it in the library
        removePrintedAt(sp, list, index);
    }

    public void deletePrinted(int index) {
        if (!(player instanceof ServerPlayer sp)) return;
        List<ItemStack> list = sp.getData(ModAttachments.PRINTED_TRIMS.get());
        if (index < 0 || index >= list.size()) return;
        ItemStack trim = list.get(index);
        if (trim.isEmpty() || !isImportLocked(trim)) return; // a real printed trim is withdrawn, never deleted
        removePrintedAt(sp, list, index);
    }

    private static void removePrintedAt(ServerPlayer sp, List<ItemStack> list, int index) {
        List<ItemStack> updated = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            if (i == index) continue;
            ItemStack s = list.get(i);
            if (!s.isEmpty()) updated.add(s);
        }
        sp.setData(ModAttachments.PRINTED_TRIMS.get(), updated);
        syncPrintedTo(sp);
    }

    public void deleteServerBlueprint(ServerPlayer sp, String name) {
        if (!sp.level().getServer().isDedicatedServer()) return; // single-player uses the client store
        if (!sp.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)) return;
        ServerBlueprints.delete(name);
        ServerBlueprints.syncTo(sp);
    }

    public void giveDesignCopy(String name) {
        if (!(player instanceof ServerPlayer sp)) return;
        ItemStack stack;
        if (GlowTrimItem.STORAGE_KEY.equals(name)) {
            stack = new ItemStack(ModItems.GLOW_TRIM.get());
        } else {
            stack = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(stack, CustomGlint.designFromName(name));
        }
        sp.addItem(stack); // free, so nothing is dropped when the inventory is full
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
            // A duplicate or a full library leaves the trim where it is.
            if (player instanceof ServerPlayer sp && !depositTrim(sp, stack)) return ItemStack.EMPTY;
            stack.shrink(1);
            if (stack.isEmpty()) slot.set(ItemStack.EMPTY);
            else slot.setChanged();
            return ItemStack.EMPTY; // returning EMPTY stops the quick-move loop after one trim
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
            return stack.get(DataComponents.DYE) != null || isRainbowDye(stack);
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
