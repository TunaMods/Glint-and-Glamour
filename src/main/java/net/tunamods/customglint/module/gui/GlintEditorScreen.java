package net.tunamods.customglint.module.gui;

import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraftforge.registries.ForgeRegistries;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.ModConfigPaths;
import net.tunamods.customglint.module.blueprint.BuiltinTrims;
import net.tunamods.customglint.module.blueprint.TrimJson;
import net.tunamods.customglint.module.client.GlintGuiConfig;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.network.GiveGlintTrimPacket;
import net.tunamods.customglint.module.network.GlintApplyPacket;
import net.tunamods.customglint.module.network.GlintServerBlueprintsSyncPacket;
import net.tunamods.customglint.module.network.GlintWandDeleteBlueprintPacket;
import net.tunamods.customglint.module.network.GlintWandRequestBlueprintsPacket;
import net.tunamods.customglint.module.network.GlintWandSaveBlueprintPacket;
import net.tunamods.customglint.module.network.ModNetworking;
import org.lwjgl.glfw.GLFW;

import javax.annotation.Nullable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.DoubleFunction;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The Glint Wand editor: a free-standing (non-container) client screen that builds a multi-layer glint in
 * memory and pushes it to the server as packets. Left column holds the item preview and the action buttons,
 * right column the per-layer controls; three modal overlays (design / import / item pickers) draw on top.
 * Client-only: nothing here is reachable from the server side.
 */
@OnlyIn(Dist.CLIENT)
public class GlintEditorScreen extends Screen {

    // Layout constants
    private static final int PANEL_W    = 300;
    private static final int PANEL_H    = 270;
    private static final int PREVIEW_SZ = 80;
    private static final int DEFAULT_COLOR = 0xFF8844EE;
    private static final int IMP_TRASH_W = 11; // trash hotzone at the right edge of a hovered import row

    private GlintWandSkin skin = GlintWandSkin.DEFAULT;

    private void cycleSkin(int dir) {
        skin = SkinBase.step(GlintWandSkin.ALL, skin, dir);
        GlintGuiConfig.setWandSkin(SkinBase.indexOf(GlintWandSkin.ALL, skin));
    }

    @Override
    public void removed() {
        GlintGuiConfig.flush(); // persist any skin/sound toggles once, off the per-click path
        super.removed();
    }

    private static ResourceLocation designRL(String name) {
        // Canonical resolver so the vanilla/chromatic sentinels map correctly (a local copy would miss them).
        return CustomGlint.designFromName(name);
    }

    private static String designShortName(ResourceLocation rl) {
        return CustomGlint.designName(rl);
    }

    private static String tr(String key) {
        return Component.translatable(key).getString();
    }

    private static int[] ints(List<Integer> list) {
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = list.get(i);
        return out;
    }

    // Item display names resolve a Component + format a String; the picker draws them every frame for every
    // visible row and the filter walks them on each search. Names belong to this screen instance, so a
    // language switch (which needs the editor closed) is picked up on the next open. Icon stacks don't depend
    // on the language and stay shared.
    private static final Map<Item, ItemStack> ITEM_ICON_CACHE = new IdentityHashMap<>();
    private final Map<Item, String> itemNames = new IdentityHashMap<>();
    private final Map<Item, String> itemRowLabels = new IdentityHashMap<>();

    private String itemName(Item item) {
        return itemNames.computeIfAbsent(item, it -> new ItemStack(it).getHoverName().getString());
    }

    private static ItemStack itemIcon(Item item) {
        return ITEM_ICON_CACHE.computeIfAbsent(item, ItemStack::new);
    }

    private final InteractionHand wandHand;

    private static final class LayerState {
        String design;
        final List<Integer> colors;
        float speed, scale, scrollOffset;
        boolean interpolate, simultaneous;
        int scrollDir;

        LayerState(String design, List<Integer> colors, float speed, boolean interpolate, float scale,
                   boolean simultaneous, int scrollDir, float scrollOffset) {
            this.design = design; this.colors = colors; this.speed = speed; this.interpolate = interpolate;
            this.scale = scale; this.simultaneous = simultaneous; this.scrollDir = scrollDir;
            this.scrollOffset = scrollOffset;
        }

        static LayerState of(CustomGlint.Layer l) {
            List<Integer> colors = new ArrayList<>(l.colors().length);
            for (int c : l.colors()) colors.add(c);
            return new LayerState(designShortName(l.design()), colors, l.speed(), l.interpolate(),
                    l.patternScale(), l.simultaneous(), l.scrollDir(), l.scrollOffset());
        }

        static LayerState fresh() {
            return new LayerState("sparkle", oneColor(), 1.0f, true, 1.0f, true, CustomGlint.SCROLL_E, 0.0f);
        }

        LayerState copySettings() {
            return new LayerState(design, oneColor(), speed, interpolate, scale, simultaneous, scrollDir, scrollOffset);
        }

        CustomGlint.Layer toLayer() {
            return new CustomGlint.Layer(designRL(design), ints(colors), speed, interpolate, scale, simultaneous,
                    scrollDir, scrollOffset);
        }

        private static List<Integer> oneColor() {
            List<Integer> l = new ArrayList<>();
            l.add(DEFAULT_COLOR);
            return l;
        }
    }

    private final List<LayerState> layerStates = new ArrayList<>();
    private int selectedLayer = 0;

    private int editingColorIdx = 0;

    // glow state
    private boolean glowEnabled = false;
    private final List<Integer> glowOverrideColors = new ArrayList<>();
    private boolean editingGlowColor = false;
    private int editingGlowColorIdx = 0;

    // trim name and color
    private String trimName = "";
    private int trimNameColor = 0xFFFFFFFF;

    private int editR = 0x88, editG = 0x44, editB = 0xEE, editA = 0xFF;

    private Item      previewItem  = Items.NETHERITE_SWORD;
    private ItemStack previewStack = ItemStack.EMPTY;

    private final Picker<String> designPicker;
    private final Picker<String> importPicker;
    private final Picker<Item>   itemPicker;

    // Item list for the item picker, built on its first open.
    private List<Item> allItems = null;

    // The list merges two sources: the player's personal trims (local config/glint-and-glamour/trims/*.json,
    // tracked in localGlints) and the server's shared blueprint pool (GlintServerBlueprintsSyncPacket.
    // CLIENT_SERVER_BLUEPRINTS). localGlints doubles as the "is this entry a local file?" test used when
    // loading or deleting a row (a personal entry goes to disk, a shared one by packet).
    private final List<String> allGlints  = new ArrayList<>();
    private final Set<String>  localGlints = new HashSet<>();
    // Read once per rebuild. Absent means the trim sets no name color.
    private final Map<String, Integer> importNameColors = new HashMap<>();
    // The server-pool size the list was last built from, so the picker rebuilds when the sync lands.
    private int lastListedCount = -1;

    private EditBox hexBox, rBox, gBox, bBox, aBox;
    private EditBox trimNameBox, nameHexBox;
    private EditBox glowHexBox;

    private int px, py;

    // Text drawn every frame, resolved once (the editor can't stay open across a language change).
    private final String txtPreview  = tr("screen.customglint.glint_editor.preview");
    private final String txtColors   = tr("screen.customglint.glint_editor.colors");
    private final String txtHex      = tr("screen.customglint.glint_editor.hex");
    private final String txtSpeed    = tr("screen.customglint.glint_editor.speed");
    private final String txtScale    = tr("screen.customglint.glint_editor.scale");
    private final String txtGlowCol  = tr("screen.customglint.glint_editor.glow_color");
    private final String txtGlowAuto = tr("screen.customglint.glint_editor.glow_auto");
    private final String txtAddLayer = tr("screen.customglint.glint_editor.tip.add_layer");

    private final ValueLabel speedLabel  = new ValueLabel(v -> GlintGuiWidgets.fmtVal((float) v) + "×");
    private final ValueLabel scaleLabel  = new ValueLabel(v -> GlintGuiWidgets.fmtVal((float) v) + "×");
    private final ValueLabel offsetLabel = new ValueLabel(v -> String.format("%.2f", v));

    public GlintEditorScreen(InteractionHand hand) {
        super(Component.translatable("screen.customglint.glint_editor.title"));
        this.wandHand = hand;

        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            ItemStack wandStack = mc.player.getItemInHand(hand);
            CustomGlint.Data d = CustomGlint.read(wandStack);
            if (d != null) {
                for (CustomGlint.Layer layer : d.layers()) layerStates.add(LayerState.of(layer));
            }
            glowEnabled = CustomGlint.isGlowing(wandStack);
            for (int c : CustomGlint.getGlowColors(wandStack)) glowOverrideColors.add(c);
        }
        if (layerStates.isEmpty()) layerStates.add(LayerState.fresh());
        loadEditRGB();

        designPicker = new Picker<>(190, 10, 13, 5, 8, () -> px + 98, () -> py + 38,
                lq -> lq.isEmpty() ? new ArrayList<>(GlintTrimItem.PATTERNS) : GlintTrimItem.PATTERNS.stream()
                        .filter(d -> d.toLowerCase(Locale.ROOT).contains(lq)).collect(Collectors.toList()),
                d -> d.equals(sel().design),
                (g, d, x, y, right, hovered, mx) -> label(g, d, x + 4, y + 3, 0xDDDDDD),
                (d, mx, right) -> {
                    sel().design = d;
                    refreshPreview();
                    Minecraft.getInstance().tell(this::rebuildWidgets);
                    return true;
                }, null);

        importPicker = new Picker<>(190, 10, 13, 5, 8, () -> px + 98, () -> py + 54,
                lq -> lq.isEmpty() ? new ArrayList<>(allGlints) : allGlints.stream()
                        .filter(d -> d.toLowerCase(Locale.ROOT).contains(lq)).collect(Collectors.toList()),
                null,
                (g, name, x, y, right, hovered, mx) -> {
                    label(g, name, x + 4, y + 2, importNameColors.getOrDefault(name, 0xDDDDDD));
                    if (hovered && builtinRow(name) == null) {
                        boolean onTrash = mx >= right - IMP_TRASH_W && mx < right;
                        GlintGuiWidgets.drawTrashIcon(g, right - IMP_TRASH_W + 2, y + 3, onTrash ? 0xFFFF5555 : 0xFFB05050);
                    }
                },
                (name, mx, right) -> {
                    if (mx >= right - IMP_TRASH_W && builtinRow(name) == null) {
                        deleteImport(name);
                        return false;
                    }
                    boolean loaded = loadGlintFromConfig(name);
                    rebuildWidgets();
                    return loaded;
                }, tr("screen.customglint.glint_editor.import_empty"));

        itemPicker = new Picker<>(200, 8, 18, 6, 10,
                () -> Math.max(2, Math.min(width - 200 - 2, px + 8)),
                () -> Math.max(2, Math.min(height - (8 * 18 + 20) - 2, py + 159)),
                lq -> {
                    if (allItems == null) return new ArrayList<>();
                    return lq.isEmpty() ? new ArrayList<>(allItems) : allItems.stream().filter(item -> {
                        ResourceLocation rl = ForgeRegistries.ITEMS.getKey(item);
                        return (rl != null && rl.toString().contains(lq))
                                || itemName(item).toLowerCase(Locale.ROOT).contains(lq);
                    }).collect(Collectors.toList());
                },
                null,
                (g, item, x, y, right, hovered, mx) -> {
                    g.renderItem(itemIcon(item), x + 2, y + 1);
                    String text = itemRowLabels.computeIfAbsent(item, it -> font.plainSubstrByWidth(itemName(it), 200 - 30));
                    label(g, text, x + 20, y + 5, 0xDDDDDD);
                },
                (item, mx, right) -> {
                    previewItem = item;
                    refreshPreview();
                    syncWandState();
                    return true;
                }, null);
    }

    private LayerState sel() {
        return layerStates.get(selectedLayer);
    }

    private List<Integer> currentColors() {
        return sel().colors;
    }

    private void loadEditRGB() {
        int c;
        if (editingGlowColor && editingGlowColorIdx < glowOverrideColors.size()) {
            c = glowOverrideColors.get(editingGlowColorIdx);
        } else {
            List<Integer> colors = currentColors();
            c = editingColorIdx < colors.size() ? colors.get(editingColorIdx) : DEFAULT_COLOR;
        }
        editA = (c >> 24) & 0xFF;
        editR = (c >> 16) & 0xFF;
        editG = (c >>  8) & 0xFF;
        editB =  c        & 0xFF;
    }

    private void saveEditRGB() {
        if (editingGlowColor && editingGlowColorIdx < glowOverrideColors.size()) {
            glowOverrideColors.set(editingGlowColorIdx, (editA << 24) | (editR << 16) | (editG << 8) | editB);
        } else {
            List<Integer> colors = currentColors();
            if (editingColorIdx < colors.size())
                colors.set(editingColorIdx, (editA << 24) | (editR << 16) | (editG << 8) | editB);
        }
    }

    private void syncHexFromRGB() {
        if (hexBox == null) return;
        hexBox.setResponder(null);
        hexBox.setValue(String.format("%06X", (editR << 16) | (editG << 8) | editB));
        hexBox.setResponder(this::onHexChanged);
    }

    private void syncGlowHexBox() {
        if (glowHexBox == null || editingGlowColorIdx >= glowOverrideColors.size()) return;
        glowHexBox.setResponder(null);
        glowHexBox.setValue(String.format("%06X", glowOverrideColors.get(editingGlowColorIdx) & 0xFFFFFF));
        glowHexBox.setResponder(s -> {
            if (s.length() == 6 && editingGlowColorIdx < glowOverrideColors.size()) {
                try {
                    int rgb = Integer.parseInt(s, 16);
                    int alpha = (glowOverrideColors.get(editingGlowColorIdx) >> 24) & 0xFF;
                    glowOverrideColors.set(editingGlowColorIdx, (alpha << 24) | rgb);
                    refreshPreview();
                } catch (NumberFormatException ignored) {}
            }
        });
    }

    private void syncChannelBoxes() {
        if (rBox != null) { rBox.setResponder(null); rBox.setValue(String.valueOf(editR)); rBox.setResponder(this::onRChanged); }
        if (gBox != null) { gBox.setResponder(null); gBox.setValue(String.valueOf(editG)); gBox.setResponder(this::onGChanged); }
        if (bBox != null) { bBox.setResponder(null); bBox.setValue(String.valueOf(editB)); bBox.setResponder(this::onBChanged); }
        if (aBox != null) { aBox.setResponder(null); aBox.setValue(String.valueOf(editA)); aBox.setResponder(this::onAChanged); }
    }

    // EditBox responders

    private void onHexChanged(String s) {
        if (s.length() != 6) return;
        try {
            int rgb = Integer.parseInt(s, 16);
            editR = (rgb >> 16) & 0xFF;
            editG = (rgb >>  8) & 0xFF;
            editB =  rgb        & 0xFF;
            saveEditRGB();
            syncChannelBoxes();
            refreshPreview();
        } catch (NumberFormatException ignored) {}
    }

    /** Parse and clamp one 0-255 channel box, apply it, and refresh. syncHex re-derives the hex field from
     *  R/G/B; alpha skips it since it isn't part of the hex. */
    private void onChannelChanged(String s, IntConsumer setChannel, boolean syncHex) {
        try {
            int v = Integer.parseInt(s);
            int c = Math.max(0, Math.min(255, v));
            setChannel.accept(c);
            saveEditRGB();
            if (syncHex) syncHexFromRGB();
            refreshPreview();
            if (c != v) syncChannelBoxes();
        } catch (NumberFormatException ignored) {}
    }

    private void onRChanged(String s) { onChannelChanged(s, c -> editR = c, true); }
    private void onGChanged(String s) { onChannelChanged(s, c -> editG = c, true); }
    private void onBChanged(String s) { onChannelChanged(s, c -> editB = c, true); }
    private void onAChanged(String s) { onChannelChanged(s, c -> editA = c, false); }

    private CustomGlint.Layer[] buildLayers() {
        CustomGlint.Layer[] layers = new CustomGlint.Layer[layerStates.size()];
        for (int i = 0; i < layers.length; i++) layers[i] = layerStates.get(i).toLayer();
        return layers;
    }

    private int[] glowColorArray() {
        return ints(glowOverrideColors);
    }

    // Onto a new itemId item, onto the other hand's item (itemId empty), or onto the wand alone (wandOnly).
    private void sendApply(String itemId, boolean wandOnly) {
        ModNetworking.CHANNEL.sendToServer(new GlintApplyPacket(wandHand, false, buildLayers(), itemId, glowEnabled,
                glowColorArray(), trimName, trimNameColor, wandOnly));
    }

    // The trim JSON loadGlintFromConfig reads, sent to the server's shared pool. The server writes it and
    // re-syncs, so it shows in everyone's Import list.
    private void saveDesign() {
        CustomGlint.Layer[] layers = buildLayers();
        if (layers.length == 0) {
            showSaveMsg(Component.translatable("screen.customglint.glint_editor.save_empty"));
            return;
        }
        int[] glowColors = glowEnabled ? glowColorArray() : new int[0];
        String base = !trimName.isEmpty() ? trimName : layerStates.get(0).design;
        String json = TrimJson.toJson(null, layers, glowEnabled, glowColors, trimName, GlintApplyPacket.nameRgb(trimNameColor));
        ModNetworking.CHANNEL.sendToServer(new GlintWandSaveBlueprintPacket(base, json));
        showSaveMsg(Component.translatable("screen.customglint.glint_editor.save_ok"));
    }

    // Transient "saved / couldn't save" confirmation, drawn in-screen for a couple seconds (an actionbar
    // overlay would sit behind the open GUI).
    private Component saveMsg = null;
    private long saveMsgUntil = 0;

    private void showSaveMsg(Component c) {
        saveMsg = c;
        saveMsgUntil = Util.getMillis() + 2500;
    }

    private void drawSaveMsg(GuiGraphics g) {
        if (saveMsg == null || Util.getMillis() >= saveMsgUntil) return;
        GlintGuiWidgets.drawMessage(g, font, saveMsg, px + PANEL_W / 2, py + 8, 350);
    }

    private void refreshPreview() {
        previewStack = new ItemStack(previewItem);
        CustomGlint.write(previewStack, buildLayers());
        CustomGlint.clearGlowColors(previewStack);
        CustomGlint.setGlowing(previewStack, glowEnabled);
        if (glowEnabled && !glowOverrideColors.isEmpty()) {
            CustomGlint.setGlowColors(previewStack, glowColorArray());
        }
    }

    @Override
    protected void init() {
        px = (width  - PANEL_W) / 2;
        py = (height - PANEL_H) / 2;
        skin = SkinBase.byIndex(GlintWandSkin.ALL, GlintGuiConfig.wandSkin());
        SkinBase.preloadTextures(GlintWandSkin.ALL);

        tip(addRenderableWidget(new BevelButton(px + 8, py + 232, 62, 14, 3, true,
                follow(() -> skin, s -> tr("screen.customglint.skin." + s.name.toLowerCase(Locale.ROOT))),
                () -> skin.labelHdr, () -> skin.guiFace, b -> cycleSkin(b == 1 ? -1 : 1))),
                "screen.customglint.glint_editor.tip.skin");
        tip(addRenderableWidget(new BevelButton(px + 72, py + 232, 14, 14, 3, false,
                () -> "♪", () -> GlintGuiConfig.sound() ? skin.costOk : skin.costBad,
                () -> skin.guiFace, b -> GlintGuiConfig.setSound(!GlintGuiConfig.sound()))),
                "screen.customglint.glint_editor.tip.sound");

        tip(bevel(px + 8, py + 248, 80, 14, fixed("screen.customglint.glint_editor.save_design"), this::saveDesign),
                "screen.customglint.glint_editor.tip.save_design");

        tip(bevel(px + 100, py + 22, PANEL_W - 104, 14,
                follow(() -> sel().design, d -> Component.translatable("screen.customglint.glint_editor.design_button", d).getString()),
                () -> {
                    designPicker.refilter();
                    designPicker.scroll = Math.max(0, designPicker.shown.indexOf(sel().design));
                    designPicker.clampScroll();
                    designPicker.show();
                }), "screen.customglint.glint_editor.tip.design");

        // Picker search boxes are managed by the pickers (not added to renderables). Each keeps its query
        // across an init() re-run (a resize, or a screen-customization mod) so a partially-typed search isn't
        // wiped, and only real typing resets the scroll, so reopening a picker keeps your position.
        designPicker.initSearch(30, "screen.customglint.glint_editor.search_designs");
        importPicker.initSearch(40, "screen.customglint.glint_editor.search_glints");
        itemPicker.initSearch(40, "screen.customglint.glint_editor.search_items");

        tip(bevel(px + 100 + currentColors().size() * 18, py + 50, 14, 14, () -> "−", () -> {
            List<Integer> colors = currentColors();
            if (colors.size() > 1) {
                colors.remove(colors.size() - 1);
                if (editingColorIdx >= colors.size()) editingColorIdx = colors.size() - 1;
                loadEditRGB();
                rebuildWidgets();
            }
        }), "screen.customglint.glint_editor.tip.remove_color");

        // Add color [+]
        tip(bevel(px + 100 + currentColors().size() * 18 + 16, py + 50, 14, 14, () -> "+", () -> {
            List<Integer> colors = currentColors();
            if (colors.size() < CustomGlint.MAX_COLORS_PER_LAYER) {
                colors.add(DEFAULT_COLOR);
                editingColorIdx = colors.size() - 1;
                loadEditRGB();
                rebuildWidgets();
            }
        }), "screen.customglint.glint_editor.tip.add_color");

        // Hex EditBox
        hexBox = addRenderableWidget(new EditBox(font, px + 136, py + 68, 58, 12, Component.translatable("screen.customglint.glint_editor.hex_field")));
        hexBox.setMaxLength(6);
        hexBox.setValue(String.format("%06X", (editR << 16) | (editG << 8) | editB));
        hexBox.setResponder(this::onHexChanged);

        rBox = channelBox(84, "R", editR, this::onRChanged);
        gBox = channelBox(100, "G", editG, this::onGChanged);
        bBox = channelBox(116, "B", editB, this::onBChanged);
        aBox = channelBox(132, "A", editA, this::onAChanged);

        tip(bevel(px + 148, py + 152, 14, 14, () -> "−", () -> {
            sel().speed = GlintGuiWidgets.stepDown(sel().speed);
            refreshPreview();
        }), "screen.customglint.glint_editor.tip.speed");
        tip(bevel(px + 196, py + 152, 14, 14, () -> "+", () -> {
            sel().speed = GlintGuiWidgets.stepUp(sel().speed);
            refreshPreview();
        }), "screen.customglint.glint_editor.tip.speed");

        tip(bevel(px + 148, py + 168, 14, 14, () -> "−", () -> {
            sel().scale = GlintGuiWidgets.stepDown(sel().scale);
            refreshPreview();
        }), "screen.customglint.glint_editor.tip.scale");
        tip(bevel(px + 196, py + 168, 14, 14, () -> "+", () -> {
            sel().scale = GlintGuiWidgets.stepUp(sel().scale);
            refreshPreview();
        }), "screen.customglint.glint_editor.tip.scale");

        tip(bevel(px + 100, py + 186, 90, 14,
                follow(() -> sel().interpolate, on -> Component.translatable("screen.customglint.glint_editor.smooth",
                        Component.translatable(on ? "screen.customglint.glint_editor.on" : "screen.customglint.glint_editor.off")).getString()),
                () -> sel().interpolate ? skin.costOk : skin.labelHdr,
                () -> { sel().interpolate = !sel().interpolate; refreshPreview(); }),
                "screen.customglint.glint_editor.tip.interpolation");

        tip(bevel(px + 196, py + 186, 96, 14,
                follow(() -> sel().simultaneous, sim -> Component.translatable("screen.customglint.glint_editor.mode",
                        Component.translatable(sim ? "screen.customglint.glint_editor.mode_simultaneous" : "screen.customglint.glint_editor.mode_cycle")).getString()),
                () -> { sel().simultaneous = !sel().simultaneous; refreshPreview(); }),
                "screen.customglint.glint_editor.tip.type");

        // Rebuilds widgets so the static-offset stepper comes and goes with the mode.
        int sd = sel().scrollDir;
        tip(bevel(px + 100, py + 202, 90, 14,
                follow(() -> sel().scrollDir, dir -> Component.translatable("screen.customglint.glint_editor.scroll",
                        GlintTrimItem.scrollLabel(dir)).getString()),
                () -> { sel().scrollDir = (sel().scrollDir + 1) % 9; refreshPreview(); rebuildWidgets(); }),
                sd == CustomGlint.SCROLL_STATIC ? "screen.customglint.glint_editor.tip.scroll_static"
                                                : "screen.customglint.glint_editor.tip.scroll");

        if (sd == CustomGlint.SCROLL_STATIC) {
            tip(bevel(px + 196, py + 202, 14, 14, () -> "−", () -> {
                sel().scrollOffset = Math.max(0.0f, Math.round((sel().scrollOffset - 0.05f) * 20) / 20.0f);
                refreshPreview();
            }), "screen.customglint.glint_editor.tip.offset");
            tip(bevel(px + 244, py + 202, 14, 14, () -> "+", () -> {
                sel().scrollOffset = Math.min(1.0f, Math.round((sel().scrollOffset + 0.05f) * 20) / 20.0f);
                refreshPreview();
            }), "screen.customglint.glint_editor.tip.offset");
        }

        tip(bevel(px + 8, py + 100, 80, 14, fixed("screen.customglint.glint_editor.import"), () -> {
            if (importPicker.open) { importPicker.open = false; return; }
            importPicker.scroll = 0;
            scanGlintConfigs();
            importPicker.show();
        }), "screen.customglint.glint_editor.tip.import");

        tip(bevel(px + 8, py + 116, 80, 14, fixed("screen.customglint.glint_editor.change_item"), () -> {
            // Iterate the vanilla registry in id order rather than ForgeRegistries.ITEMS.getValues(),
            // whose iteration isn't id-ordered and shuffles the picker into a seemingly-random order.
            if (allItems == null) allItems = BuiltInRegistries.ITEM.stream()
                    .filter(item -> { ResourceLocation k = BuiltInRegistries.ITEM.getKey(item); return k == null || !k.getNamespace().equals("customglint"); })
                    .collect(Collectors.toList());
            // Keep the last scroll position when reopening the picker: refilter clamps the scroll to the
            // current list.
            itemPicker.refilter();
            itemPicker.show();
        }), "screen.customglint.glint_editor.tip.change_item");

        tip(bevel(px + 8, py + 132, 80, 14, fixed("screen.customglint.glint_editor.give_item"),
                () -> sendApply(String.valueOf(ForgeRegistries.ITEMS.getKey(previewItem)), false)),
                "screen.customglint.glint_editor.tip.give_item");

        tip(bevel(px + 8, py + 148, 80, 14, fixed("screen.customglint.glint_editor.give_trim"),
                () -> ModNetworking.CHANNEL.sendToServer(new GiveGlintTrimPacket(buildLayers(), glowEnabled,
                        glowColorArray(), trimName, trimNameColor))),
                "screen.customglint.glint_editor.tip.give_trim");

        tip(bevel(px + 8, py + 164, 80, 14, fixed("screen.customglint.glint_editor.apply_hand"),
                () -> sendApply("", false)),
                "screen.customglint.glint_editor.tip.apply_hand");

        tip(bevel(px + 8, py + 180, 80, 14, fixed("screen.customglint.glint_editor.remove"),
                () -> ModNetworking.CHANNEL.sendToServer(new GlintApplyPacket(wandHand, true, new CustomGlint.Layer[0], "", false, new int[0]))),
                "screen.customglint.glint_editor.tip.remove");

        tip(bevel(px + 8, py + 196, 80, 14,
                follow(() -> glowEnabled, on -> Component.translatable("screen.customglint.glint_editor.glow",
                        Component.translatable(on ? "screen.customglint.glint_editor.on" : "screen.customglint.glint_editor.off")).getString()),
                () -> glowEnabled ? skin.costOk : skin.labelHdr,
                () -> { glowEnabled = !glowEnabled; refreshPreview(); }),
                "screen.customglint.glint_editor.tip.glow");

        tip(bevel(px + 8, py + 212, 80, 14,
                follow(() -> trimName.isEmpty(), off -> Component.translatable("screen.customglint.glint_editor.name",
                        Component.translatable(off ? "screen.customglint.glint_editor.off" : "screen.customglint.glint_editor.on")).getString()),
                () -> trimName.isEmpty() ? skin.labelHdr : skin.costOk, () -> {
            if (!trimName.isEmpty()) {
                trimName = "";
                if (trimNameBox != null) trimNameBox.setVisible(false);
                if (nameHexBox != null) nameHexBox.setVisible(false);
            } else {
                trimName = "Custom";
                if (trimNameBox != null) {
                    trimNameBox.setValue(trimName);
                    trimNameBox.setVisible(true);
                }
                if (nameHexBox != null) nameHexBox.setVisible(true);
            }
        }), "screen.customglint.glint_editor.tip.name");

        // Name text field. Re-seed the value from trimName BEFORE wiring the responder, so an init() re-run
        // (resize, or the rebuildWidgets that follows loading an import) keeps the name instead of blanking it.
        trimNameBox = addRenderableWidget(new EditBox(font, px + 100, py + 254, 90, 12, Component.translatable("screen.customglint.glint_editor.trim_name")));
        trimNameBox.setMaxLength(32);
        trimNameBox.setValue(trimName);
        trimNameBox.setResponder(s -> trimName = s);
        trimNameBox.setVisible(!trimName.isEmpty());

        nameHexBox = addRenderableWidget(new EditBox(font, px + 193, py + 254, 50, 12, Component.translatable("screen.customglint.glint_editor.name_color")));
        nameHexBox.setMaxLength(6);
        nameHexBox.setValue(String.format("%06X", GlintApplyPacket.nameRgb(trimNameColor)));
        nameHexBox.setResponder(s -> {
            if (s.length() == 6) {
                try {
                    int rgb = Integer.parseInt(s, 16);
                    trimNameColor = GlintApplyPacket.packNameColor(rgb);
                } catch (NumberFormatException ignored) {}
            }
        });
        nameHexBox.setVisible(!trimName.isEmpty());

        if (glowOverrideColors.isEmpty()) {
            tip(bevel(px + 162, py + 218, 82, 14, fixed("screen.customglint.glint_editor.auto_to_custom"), () -> {
                List<Integer> l0 = layerStates.get(0).colors;
                glowOverrideColors.add(l0.isEmpty() ? DEFAULT_COLOR : l0.get(0));
                editingGlowColor = true;
                editingGlowColorIdx = 0;
                loadEditRGB();
                syncChannelBoxes();
                syncHexFromRGB();
                rebuildWidgets();
            }), "screen.customglint.glint_editor.tip.glow_mode");
        } else {
            tip(bevel(px + 162, py + 218, 82, 14, fixed("screen.customglint.glint_editor.custom_to_auto"), () -> {
                glowOverrideColors.clear();
                editingGlowColor = false;
                rebuildWidgets();
            }), "screen.customglint.glint_editor.tip.glow_mode");

            // Glow color hex input
            glowHexBox = addRenderableWidget(new EditBox(font, px + 248, py + 220, 46, 12, Component.translatable("screen.customglint.glint_editor.glow_hex")));
            glowHexBox.setMaxLength(6);
            syncGlowHexBox();

            // Remove last glow color [−]
            bevel(px + 100 + glowOverrideColors.size() * 18, py + 234, 14, 14, () -> "−", () -> {
                if (glowOverrideColors.size() > 1) {
                    glowOverrideColors.remove(glowOverrideColors.size() - 1);
                    if (editingGlowColorIdx >= glowOverrideColors.size()) {
                        editingGlowColorIdx = glowOverrideColors.size() - 1;
                    }
                    if (editingGlowColor) { loadEditRGB(); syncChannelBoxes(); syncHexFromRGB(); }
                    rebuildWidgets();
                }
            });

            // Add glow color [+]
            bevel(px + 100 + glowOverrideColors.size() * 18 + 16, py + 234, 14, 14, () -> "+", () -> {
                if (glowOverrideColors.size() < CustomGlint.MAX_COLORS_PER_LAYER) {
                    glowOverrideColors.add(0xFFFFFFFF);
                    editingGlowColorIdx = glowOverrideColors.size() - 1;
                    editingGlowColor = true;
                    loadEditRGB();
                    syncChannelBoxes();
                    syncHexFromRGB();
                    rebuildWidgets();
                }
            });
        }

        refreshPreview();
    }

    private EditBox channelBox(int dy, String name, int value, Consumer<String> responder) {
        EditBox box = addRenderableWidget(new EditBox(font, px + 116, py + dy, 36, 12, Component.literal(name)));
        box.setMaxLength(3);
        box.setValue(String.valueOf(value));
        box.setResponder(responder);
        return box;
    }

    private void syncWandState() {
        sendApply("", true);
    }

    // The server's pool reply arrives a tick later; render rebuilds the list when it lands.
    private void scanGlintConfigs() {
        ModNetworking.CHANNEL.sendToServer(new GlintWandRequestBlueprintsPacket());
        localGlints.clear();
        try {
            Path configDir = ModConfigPaths.TRIMS_DIR;
            if (Files.exists(configDir)) {
                // try-with-resources: Files.list holds an open directory handle that must be closed, else
                // each open of the Import picker leaks one OS file descriptor.
                try (var stream = Files.list(configDir)) {
                    stream.filter(p -> p.toString().endsWith(".json"))
                        .map(p -> p.getFileName().toString().replace(".json", ""))
                        .forEach(localGlints::add);
                }
            }
        } catch (Exception e) {
            // No readable config dir (missing, or an IO error listing it): show no local designs.
        }
        rebuildImportList();
    }

    /** Rebuild the Import list from the personal local trims and the synced server pool, then the built-in
     *  trims, and re-apply the search filter. Case-insensitive sort; personal entries win a name collision (see
     *  {@link #localGlints}), and a saved trim under a built-in's name stands in for it. */
    private void rebuildImportList() {
        Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        names.addAll(localGlints);
        names.addAll(GlintServerBlueprintsSyncPacket.CLIENT_SERVER_BLUEPRINTS.keySet());
        allGlints.clear();
        allGlints.addAll(names);
        for (BuiltinTrims.Entry b : BuiltinTrims.all()) {
            if (!names.contains(b.name())) allGlints.add(b.name());
        }
        // Same precedence loadGlintFromConfig reads with: a personal file, then the shared pool, then the jar.
        importNameColors.clear();
        for (String name : allGlints) {
            int rgb;
            BuiltinTrims.Entry builtin = builtinRow(name);
            if (builtin != null) rgb = builtin.trim().nameRgb();
            else if (localGlints.contains(name)) rgb = TrimJson.nameRgbOf(ModConfigPaths.trimFile(name));
            else rgb = TrimJson.nameRgbOf(GlintServerBlueprintsSyncPacket.CLIENT_SERVER_BLUEPRINTS.get(name));
            if (rgb != TrimJson.NO_NAME_COLOR) importNameColors.put(name, rgb);
        }
        lastListedCount = GlintServerBlueprintsSyncPacket.CLIENT_SERVER_BLUEPRINTS.size();
        importPicker.refilter();
    }

    // The built-in trim a row shows, or null when the row is a personal or shared trim (those win a name clash).
    @Nullable
    private BuiltinTrims.Entry builtinRow(String name) {
        if (localGlints.contains(name) || GlintServerBlueprintsSyncPacket.CLIENT_SERVER_BLUEPRINTS.containsKey(name)) return null;
        return BuiltinTrims.get(name);
    }

    /** Delete an Import entry: a personal one removes its local file, a shared one asks the server to drop it
     *  (the wand is the gate) and mirrors the removal locally for instant feedback. Then rebuild the list. */
    private void deleteImport(String name) {
        if (localGlints.contains(name)) {
            try {
                Files.deleteIfExists(ModConfigPaths.trimFile(name));
            } catch (Exception ignored) {}
            localGlints.remove(name);
        } else {
            ModNetworking.CHANNEL.sendToServer(new GlintWandDeleteBlueprintPacket(name));
            GlintServerBlueprintsSyncPacket.CLIENT_SERVER_BLUEPRINTS.remove(name);
        }
        rebuildImportList();
    }

    // false, leaving the editor as it was, when the trim can't be read
    private boolean loadGlintFromConfig(String name) {
        String json;
        BuiltinTrims.Entry builtin = builtinRow(name);
        if (builtin != null) {
            json = builtin.json();
        } else if (localGlints.contains(name)) {
            try {
                Path file = ModConfigPaths.trimFile(name);
                json = Files.readString(file);
            } catch (Exception e) {
                return false;
            }
        } else {
            json = GlintServerBlueprintsSyncPacket.CLIENT_SERVER_BLUEPRINTS.get(name);
            if (json == null) return false;
        }
        TrimJson t = TrimJson.parse(json, CustomGlint.MAX_LAYERS);
        if (t == null) return false; // malformed: the live fields stay as they were

        layerStates.clear();
        for (CustomGlint.Layer layer : t.layers()) layerStates.add(LayerState.of(layer));
        if (layerStates.isEmpty()) layerStates.add(LayerState.fresh());

        selectedLayer = 0;
        editingColorIdx = 0;
        // Importing replaces the glow color set; drop any stale glow-channel edit target so a later channel
        // edit doesn't silently retarget the glint color when the imported trim has fewer/zero glow colors.
        editingGlowColor = false;
        editingGlowColorIdx = 0;

        glowEnabled = t.glowing();
        // Restore glow override colors so an exported Glow-Trimmed item round-trips through Import.
        glowOverrideColors.clear();
        for (int c : t.glowColors()) glowOverrideColors.add(c);

        trimName = t.displayName();
        trimNameColor = t.nameRgb() == TrimJson.NO_NAME_COLOR ? 0xFFFFFFFF : GlintApplyPacket.packNameColor(t.nameRgb());

        if (trimNameBox != null) {
            trimNameBox.setValue(trimName);
            trimNameBox.setVisible(!trimName.isEmpty());
        }
        if (nameHexBox != null) {
            nameHexBox.setValue(String.format("%06X", GlintApplyPacket.nameRgb(trimNameColor)));
            nameHexBox.setVisible(!trimName.isEmpty());
        }
        loadEditRGB();
        syncChannelBoxes();
        syncHexFromRGB();
        refreshPreview();
        syncWandState();
        return true;
    }

    // Flat, no drop shadow: crisp on light skins.
    private void label(GuiGraphics g, String s, int x, int y, int color) {
        g.drawString(this.font, s, x, y, 0xFF000000 | color, false);
    }

    private void centered(GuiGraphics g, String s, int x, int y, int color) {
        g.drawString(this.font, s, x - this.font.width(s) / 2, y, 0xFF000000 | color, false);
    }

    private static Supplier<String> fixed(String key) {
        String s = tr(key);
        return () -> s;
    }

    // Rebuilt only when its state changes, so a button doesn't re-translate every frame.
    private static <K> Supplier<String> follow(Supplier<K> state, Function<K, String> text) {
        return new Supplier<>() {
            private boolean built;
            private K last;
            private String value;

            @Override
            public String get() {
                K k = state.get();
                if (!built || !Objects.equals(k, last)) {
                    last = k;
                    value = text.apply(k);
                    built = true;
                }
                return value;
            }
        };
    }

    private static final class ValueLabel {
        private final DoubleFunction<String> format;
        private float last = Float.NaN;
        private String text = "";

        ValueLabel(DoubleFunction<String> format) { this.format = format; }

        String of(float v) {
            if (Float.compare(v, last) != 0) {
                last = v;
                text = format.apply(v);
            }
            return text;
        }
    }

    // Left-click only by default; the skin button opts into right-click.
    private final class BevelButton extends GlintGuiWidgets.BevelButton {
        BevelButton(int x, int y, int w, int h, int textDy, boolean rightToo,
                    Supplier<String> label, IntSupplier textColor, IntSupplier faceColor, IntConsumer onPress) {
            super(x, y, w, h, textDy, rightToo, label, textColor, faceColor, onPress);
        }

        @Override
        protected void renderWidget(GuiGraphics g, int mx, int my, float a) {
            int face = !active ? skin.btnDisabled : (isHovered() ? skin.btnHover : faceColor.getAsInt());
            skin.raised(g, getX(), getY(), getWidth(), getHeight(), face);
            centered(g, label.get(), getX() + getWidth() / 2, getY() + textDy, active ? textColor.getAsInt() : skin.labelDim);
        }
    }

    private BevelButton bevel(int x, int y, int w, int h, Supplier<String> label, Runnable onPress) {
        return addRenderableWidget(new BevelButton(x, y, w, h, (h - 8) / 2, false,
                label, () -> skin.labelHdr, () -> skin.guiFace, b -> onPress.run()));
    }

    /** A skinned button with a live text colour (so toggles can show on/off state). */
    private BevelButton bevel(int x, int y, int w, int h, Supplier<String> label, IntSupplier textColor, Runnable onPress) {
        return addRenderableWidget(new BevelButton(x, y, w, h, (h - 8) / 2, false,
                label, textColor, () -> skin.guiFace, b -> onPress.run()));
    }

    // One line per key. Returns the button, so creation wraps inline: tip(bevel(...), key).
    private BevelButton tip(BevelButton b, String... keys) {
        List<Component> lines = new ArrayList<>(keys.length);
        for (String k : keys) lines.add(Component.translatable(k));
        b.tooltip = () -> lines;
        return b;
    }

    @FunctionalInterface
    private interface RowDrawer<T> {
        void draw(GuiGraphics g, T entry, int x, int y, int right, boolean hovered, int mx);
    }

    @FunctionalInterface
    private interface RowAction<T> {
        // true closes the picker
        boolean pick(T entry, double mx, int right);
    }

    /**
     * A modal list overlay: a search box, one row per entry and a draggable scrollbar. The design, import and
     * item pickers differ only in where they sit, how a row draws and what a click does.
     */
    private final class Picker<T> {
        private final int w, rows, rowH, sbInset, minThumb;
        private final IntSupplier x, y;
        private final Function<String, List<T>> filter;
        @Nullable private final Predicate<T> marked;
        private final RowDrawer<T> drawRow;
        private final RowAction<T> onPick;
        @Nullable private final String emptyText;

        boolean open;
        int scroll;
        List<T> shown = new ArrayList<>();
        private EditBox search;
        private boolean dragging;

        Picker(int w, int rows, int rowH, int sbInset, int minThumb, IntSupplier x, IntSupplier y,
               Function<String, List<T>> filter, @Nullable Predicate<T> marked, RowDrawer<T> drawRow,
               RowAction<T> onPick, @Nullable String emptyText) {
            this.w = w; this.rows = rows; this.rowH = rowH; this.sbInset = sbInset; this.minThumb = minThumb;
            this.x = x; this.y = y; this.filter = filter; this.marked = marked; this.drawRow = drawRow;
            this.onPick = onPick; this.emptyText = emptyText;
        }

        private int ox() { return x.getAsInt(); }
        private int oy() { return y.getAsInt(); }
        private int h() { return rows * rowH + 20; }
        private int sbX() { return ox() + w - sbInset; }

        void initSearch(int maxLength, String hintKey) {
            String prev = search != null ? search.getValue() : "";
            search = new EditBox(font, 0, 0, w - 4, 12, Component.translatable(hintKey));
            search.setMaxLength(maxLength);
            search.setValue(prev);
            search.setResponder(s -> { scroll = 0; refilter(); });
            if (open) search.setFocused(true);
            refilter();
        }

        void refilter() {
            String q = search != null ? search.getValue() : "";
            shown = filter.apply(q.toLowerCase(Locale.ROOT));
            clampScroll();
        }

        void clampScroll() {
            scroll = Math.max(0, Math.min(scroll, Math.max(0, shown.size() - rows)));
        }

        void show() {
            open = true;
            if (search != null) search.setFocused(true);
        }

        private boolean inside(double mx, double my) {
            int ox = ox(), oy = oy();
            return mx >= ox && mx < ox + w && my >= oy && my < oy + h();
        }

        void render(GuiGraphics g, int mx, int my, float dt) {
            int ox = ox(), oy = oy(), listY = oy + 20, sbX = sbX();
            g.pose().pushPose();
            g.pose().translate(0, 0, 400);
            g.fill(ox - 1, oy - 1, ox + w + 1, oy + h() + 1, 0xFF666666);
            g.fill(ox, oy, ox + w, oy + h(), 0xEE111111);

            search.setX(ox + 2);
            search.setY(oy + 3);
            search.setWidth(w - 4);
            search.render(g, mx, my, dt);

            if (shown.isEmpty() && emptyText != null) label(g, emptyText, ox + 4, listY + 2, 0x888888);
            for (int i = 0; i < rows && scroll + i < shown.size(); i++) {
                T entry = shown.get(scroll + i);
                int ry = listY + i * rowH;
                boolean hovered = mx >= ox && mx < sbX && my >= ry && my < ry + rowH;
                if (marked != null && marked.test(entry)) g.fill(ox, ry, sbX, ry + rowH, 0x6044AA44);
                if (hovered) g.fill(ox, ry, sbX, ry + rowH, 0x40FFFFFF);
                drawRow.draw(g, entry, ox, ry, sbX, hovered, mx);
            }

            if (shown.size() > rows) drawScrollbar(g, sbX, listY);
            g.pose().popPose();
        }

        private void drawScrollbar(GuiGraphics g, int sbX, int listY) {
            int trackH = rows * rowH, count = shown.size();
            g.fill(sbX, listY, sbX + 4, listY + trackH, 0xFF2A2A2A);
            int thumbH = Math.max(minThumb, trackH * rows / count);
            int thumbY = listY + (int) ((trackH - thumbH) * (float) scroll / (count - rows));
            g.fill(sbX, thumbY, sbX + 4, thumbY + thumbH, 0xFF888888);
        }

        // with the thumb centred on the cursor
        private int scrollFromMouse(double my) {
            int count = shown.size(), trackH = rows * rowH;
            int maxScroll = Math.max(0, count - rows);
            if (maxScroll == 0) return 0;
            int thumbH = Math.max(minThumb, trackH * rows / count);
            double denom = Math.max(1, trackH - thumbH);
            double frac = (my - (oy() + 20) - thumbH / 2.0) / denom;
            frac = Math.max(0.0, Math.min(1.0, frac));
            return (int) Math.round(frac * maxScroll);
        }

        boolean mouseClicked(double mx, double my, int btn) {
            int ox = ox(), oy = oy();
            if (mx >= ox + 2 && mx < ox + w - 2 && my >= oy + 3 && my < oy + 17) search.mouseClicked(mx, my, btn);
            if (!inside(mx, my)) {
                open = false;
                return true;
            }
            int listY = oy + 20, sbX = sbX();
            if (shown.size() > rows && mx >= sbX - 1 && mx < sbX + 6 && my >= listY && my < listY + rows * rowH) {
                dragging = true;
                scroll = scrollFromMouse(my);
                return true;
            }
            if (my >= listY && mx < sbX) {
                int row = (int) (my - listY) / rowH;
                int idx = scroll + row;
                if (row < rows && idx < shown.size() && onPick.pick(shown.get(idx), mx, sbX)) open = false;
            }
            return true;
        }

        boolean mouseDragged(double my) {
            if (!dragging) return false;
            scroll = scrollFromMouse(my);
            return true;
        }

        boolean mouseScrolled(double mx, double my, double delta) {
            if (!inside(mx, my)) return false;
            scroll = Math.max(0, Math.min(Math.max(0, shown.size() - rows), scroll - (int) Math.signum(delta)));
            return true;
        }

        boolean keyPressed(int key, int scancode, int mods) {
            if (search.keyPressed(key, scancode, mods)) return true;
            if (key == GLFW.GLFW_KEY_ESCAPE) open = false;
            return true; // the picker is modal: keys never reach the controls behind it
        }

        boolean charTyped(char c, int mods) {
            return search.charTyped(c, mods);
        }
    }

    // Only one can be open: each takes every click while it is.
    @Nullable
    private Picker<?> openPicker() {
        if (designPicker.open) return designPicker;
        if (importPicker.open) return importPicker;
        if (itemPicker.open) return itemPicker;
        return null;
    }

    @Override
    public void render(GuiGraphics g, int mx, int my, float dt) {
        renderBackground(g);

        skin.windowPanel(g, px, py, PANEL_W, PANEL_H);
        label(g, txtPreview, px + 8, py + 8, skin.accent);
        int bx = px + 8, by = py + 18;

        int tabRowY = py + 6;
        for (int i = 0; i < layerStates.size(); i++) {
            int tx = px + 100 + i * 22;
            boolean sel = (i == selectedLayer);
            skin.raised(g, tx - 1, tabRowY - 1, 22, 16, sel ? skin.tabActive : skin.tabIdle);
            centered(g, TAB_NUMBERS[i], tx + 10, tabRowY + 3, skin.labelHdr);
            if (sel && layerStates.size() > 1) {
                g.fill(tx + 13, tabRowY, tx + 20, tabRowY + 8, skin.costBad);
                label(g, "x", tx + 14, tabRowY + 1, 0xFFFFFF);
            }
        }
        if (layerStates.size() < CustomGlint.MAX_LAYERS) {
            int plusX = px + 100 + layerStates.size() * 22;
            skin.raised(g, plusX - 1, tabRowY - 1, 22, 16, skin.guiFace);
            centered(g, "+", plusX + 10, tabRowY + 3, skin.costOk);
        }

        label(g, txtColors, px + 100, py + 40, skin.accent);
        label(g, txtHex, px + 100, py + 70, skin.labelDim);
        label(g, "R:", px + 100, py + 86, skin.chR);
        label(g, "G:", px + 100, py + 102, skin.chG);
        label(g, "B:", px + 100, py + 118, skin.chB);
        label(g, "A:", px + 100, py + 134, skin.labelDim);
        label(g, txtSpeed, px + 100, py + 154, skin.labelDim);
        label(g, txtScale, px + 100, py + 170, skin.labelDim);
        label(g, txtGlowCol, px + 100, py + 220, glowEnabled ? skin.accent : skin.labelDim);
        if (glowOverrideColors.isEmpty()) {
            label(g, txtGlowAuto, px + 100, py + 238, glowEnabled ? skin.labelDim : skin.btnDisabled);
        }

        // Widgets (buttons + edit boxes), drawn by hand instead of super.render(). On 1.20.1 the two are the
        // same loop; on 1.21 Screen.render() re-runs renderBackground(), whose blur would smear the panel
        // drawn above, so the branches keep this shared form.
        for (var r : this.renderables) {
            r.render(g, mx, my, dt);
        }

        // Item preview. Scissor to the preview panel so the glow outline (which the item-render hook draws
        // around the icon) clips to these bounds instead of spilling into the surrounding controls.
        if (!previewStack.isEmpty()) {
            g.enableScissor(bx, by, bx + PREVIEW_SZ, by + PREVIEW_SZ);
            var pose = g.pose();
            pose.pushPose();
            pose.translate(bx + PREVIEW_SZ / 2f, by + PREVIEW_SZ / 2f, 200);
            // Flat items stay at 5x (unchanged). 3D BEWLR items (the troll weapons etc.) shrink to 4.4x so the
            // few px of margin inside the 80px recess lets their glow ring show instead of being clipped at the
            // box edge; flat items don't need it (their ring already clips to the rect the same as before).
            boolean preview3d = this.minecraft != null && this.minecraft.getItemRenderer()
                    .getModel(previewStack, this.minecraft.level, this.minecraft.player, 0).isCustomRenderer();
            float previewScale = preview3d ? 4.4f : 5.0f;
            pose.scale(previewScale, previewScale, 1.0f);
            // GuiGraphics.renderItem queues the glowing icon's silhouette; the glow-outline drain runs later
            // (ScreenEvent.Render.Post) but captures THIS scissor at queue time, so the recess box still clips
            // the ring to the preview. The drain sizes the ring off the item's on-screen scale (the 5x/4.4x
            // pose), so the preview ring wraps the whole item.
            g.renderItem(previewStack, -8, -8);
            pose.popPose();
            g.disableScissor();
        }

        // Color swatches
        List<Integer> colors = currentColors();
        for (int i = 0; i < colors.size(); i++) {
            int sx = px + 100 + i * 18;
            int sy = py + 50;
            g.fill(sx - 1, sy - 1, sx + 17, sy + 17, i == editingColorIdx ? skin.ring : skin.guiShadow);
            g.fill(sx, sy, sx + 16, sy + 16, 0xFF000000 | (colors.get(i) & 0xFFFFFF));
        }

        int previewColor = (editingGlowColor && editingGlowColorIdx < glowOverrideColors.size())
                ? glowOverrideColors.get(editingGlowColorIdx)
                : (colors.isEmpty() ? 0 : colors.get(Math.min(editingColorIdx, colors.size() - 1)));
        g.fill(px + 120, py + 68, px + 132, py + 80, 0xFF000000 | (previewColor & 0xFFFFFF));

        for (int i = 0; i < glowOverrideColors.size(); i++) {
            int sx = px + 100 + i * 18;
            int sy = py + 234;
            g.fill(sx - 1, sy - 1, sx + 17, sy + 17,
                    (editingGlowColor && i == editingGlowColorIdx) ? skin.ring : skin.guiShadow);
            g.fill(sx, sy, sx + 16, sy + 16, 0xFF000000 | (glowOverrideColors.get(i) & 0xFFFFFF));
        }

        LayerState layer = sel();
        centered(g, speedLabel.of(layer.speed), px + 175, py + 154, skin.labelHdr);
        centered(g, scaleLabel.of(layer.scale), px + 175, py + 170, skin.labelHdr);
        if (layer.scrollDir == CustomGlint.SCROLL_STATIC) {
            centered(g, offsetLabel.of(layer.scrollOffset), px + 227, py + 204, skin.labelHdr);
        }

        // The server's reply to the Import open-time request (or a save/delete re-sync) arrives
        // asynchronously; rebuild the merged list when the synced pool changes size so new/removed
        // blueprints show up.
        if (importPicker.open && GlintServerBlueprintsSyncPacket.CLIENT_SERVER_BLUEPRINTS.size() != lastListedCount) {
            rebuildImportList();
        }

        Picker<?> picker = openPicker();
        if (picker != null) picker.render(g, mx, my, dt);

        drawSaveMsg(g); // on top of everything

        if (picker == null) {
            boolean shown = false;
            for (var child : children()) {
                if (!(child instanceof BevelButton bb) || bb.tooltip == null || !bb.visible) continue;
                if (mx < bb.getX() || mx >= bb.getX() + bb.getWidth() || my < bb.getY() || my >= bb.getY() + bb.getHeight()) continue;
                List<Component> lines = bb.tooltip.get();
                if (!lines.isEmpty()) { g.renderComponentTooltip(font, lines, mx, my); shown = true; break; }
            }
            // The add-layer "+" tab is hand-drawn, not a widget, so tooltip it here.
            if (!shown && layerStates.size() < CustomGlint.MAX_LAYERS) {
                int plusX = px + 100 + layerStates.size() * 22, plusY = py + 6;
                if (mx >= plusX - 1 && mx < plusX + 21 && my >= plusY - 1 && my < plusY + 15)
                    g.renderTooltip(font, Component.literal(txtAddLayer), mx, my);
            }
        }
    }

    private static final String[] TAB_NUMBERS = new String[CustomGlint.MAX_LAYERS];
    static {
        for (int i = 0; i < TAB_NUMBERS.length; i++) TAB_NUMBERS[i] = String.valueOf(i + 1);
    }

    @Override
    public boolean mouseClicked(double mx, double my, int btn) {
        Picker<?> picker = openPicker();
        if (picker != null) return picker.mouseClicked(mx, my, btn);

        int tabRowY = py + 6;
        if (my >= tabRowY && my < tabRowY + 16) {
            for (int i = 0; i < layerStates.size(); i++) {
                int tx = px + 100 + i * 22;
                if (mx >= tx && mx < tx + 20) {
                    if (i == selectedLayer && layerStates.size() > 1 && mx >= tx + 13) {
                        removeLayer(i);
                        Minecraft.getInstance().tell(this::rebuildWidgets);
                    } else if (i != selectedLayer) {
                        selectedLayer = i;
                        editingColorIdx = 0;
                        loadEditRGB();
                        Minecraft.getInstance().tell(this::rebuildWidgets);
                    }
                    return true;
                }
            }
            if (layerStates.size() < CustomGlint.MAX_LAYERS) {
                int plusX = px + 100 + layerStates.size() * 22;
                if (mx >= plusX && mx < plusX + 20) {
                    addLayerCopy();
                    Minecraft.getInstance().tell(this::rebuildWidgets);
                    return true;
                }
            }
        }

        // Layer swatch clicks
        if (my >= py + 50 && my < py + 66) {
            List<Integer> colors = currentColors();
            for (int i = 0; i < colors.size(); i++) {
                int sx = px + 100 + i * 18;
                if (mx >= sx && mx < sx + 16) {
                    editingGlowColor = false;
                    editingColorIdx = i;
                    loadEditRGB();
                    syncChannelBoxes();
                    syncHexFromRGB();
                    return true;
                }
            }
        }

        // Glow override swatch clicks
        if (!glowOverrideColors.isEmpty() && my >= py + 234 && my < py + 250) {
            for (int i = 0; i < glowOverrideColors.size(); i++) {
                int sx = px + 100 + i * 18;
                if (mx >= sx && mx < sx + 16) {
                    editingGlowColor = true;
                    editingGlowColorIdx = i;
                    loadEditRGB();
                    syncChannelBoxes();
                    syncHexFromRGB();
                    syncGlowHexBox();
                    return true;
                }
            }
        }

        return super.mouseClicked(mx, my, btn);
    }

    private void removeLayer(int i) {
        layerStates.remove(i);
        if (selectedLayer >= layerStates.size()) selectedLayer = layerStates.size() - 1;
        editingColorIdx = 0;
        loadEditRGB();
    }

    private void addLayerCopy() {
        layerStates.add(sel().copySettings());
        selectedLayer = layerStates.size() - 1;
        editingColorIdx = 0;
        loadEditRGB();
    }

    @Override
    public boolean mouseDragged(double mx, double my, int btn, double dx, double dy) {
        Picker<?> picker = openPicker();
        if (picker != null && picker.mouseDragged(my)) return true;
        return super.mouseDragged(mx, my, btn, dx, dy);
    }

    @Override
    public boolean mouseReleased(double mx, double my, int btn) {
        boolean wasDragging = designPicker.dragging || importPicker.dragging || itemPicker.dragging;
        designPicker.dragging = importPicker.dragging = itemPicker.dragging = false;
        if (wasDragging) return true;
        return super.mouseReleased(mx, my, btn);
    }

    @Override
    public boolean keyPressed(int key, int scancode, int mods) {
        Picker<?> picker = openPicker();
        if (picker != null) return picker.keyPressed(key, scancode, mods);
        return super.keyPressed(key, scancode, mods);
    }

    @Override
    public boolean charTyped(char c, int mods) {
        Picker<?> picker = openPicker();
        if (picker != null) return picker.charTyped(c, mods);
        return super.charTyped(c, mods);
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double delta) {
        Picker<?> picker = openPicker();
        if (picker != null && picker.mouseScrolled(mx, my, delta)) return true;
        return super.mouseScrolled(mx, my, delta);
    }

    @Override
    public boolean isPauseScreen() { return false; }
}
