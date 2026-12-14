package net.tunamods.customglint.module.gui;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Util;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.client.GlintClientConfig;
import net.tunamods.customglint.module.blueprint.BuiltinTrims;
import net.tunamods.customglint.module.blueprint.TrimJson;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.network.GiveGlintTrimPacket;
import net.tunamods.customglint.module.network.GlintApplyPacket;
import net.tunamods.customglint.module.network.GlintServerBlueprintsSyncPacket;
import net.tunamods.customglint.module.network.GlintWandDeleteBlueprintPacket;
import net.tunamods.customglint.module.network.GlintWandRequestBlueprintsPacket;
import net.tunamods.customglint.module.network.GlintWandSaveBlueprintPacket;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The Glint Wand editor. Builds a glint (layers, colors, speed, scale, scroll, glow, name) against a live
 * item preview, then sends it to the server to apply, to give as an item or trim, or to save into the shared
 * blueprint pool. Client only: nothing here is reachable from a dedicated server.
 * <p>
 * The eight {@code layerXxx} lists are parallel and must stay the same length. Every render frame indexes
 * them by {@link #selectedLayer}, so any edit that changes one has to change all eight.
 */
public class GlintEditorScreen extends Screen {

    private static final int PANEL_W    = 300;
    private static final int PANEL_H    = 270;
    private static final int PREVIEW_SZ = 80;

    // The tab strip is laid out for this many tabs.
    private static final int MAX_LAYERS = CustomGlint.MAX_LAYERS;
    private static final int DEFAULT_COLOR = 0xFF8844EE;
    private static final int KEY_ESCAPE = 256; // GLFW
    // Rows of 16px swatches, 18px apart from the right column's left edge. Drawn and clicked from these.
    private static final int SWATCH_X = 100, SWATCH_Y = 50, GLOW_SWATCH_Y = 234, SWATCH_SIZE = 16, SWATCH_PITCH = 18;

    // The window frame, divider and preview recess are baked into the skin PNG; the palette colors what the
    // screen draws on top. Saved separately from the table's skin.
    private GlintWandSkin skin = GlintWandSkin.DEFAULT;

    private void cycleSkin(int dir) {
        int n = GlintWandSkin.ALL.length;
        int idx = Math.floorMod(GlintWandSkin.indexOf(skin) + dir, n);
        skin = GlintWandSkin.ALL[idx];
        GlintClientConfig.setGlintWandSkin(idx);
    }

    @Override
    public void removed() {
        GlintClientConfig.flush(); // persist any skin/sound toggles once, off the per-click path
        super.removed();
    }

    private static Identifier designRL(String name) {
        return CustomGlint.designFromName(name);
    }

    private static String designShortName(Identifier rl) {
        return CustomGlint.designName(rl);
    }

    // Resolved once: init() runs again before the language can change under an open editor.
    private static Supplier<String> fixed(String key) {
        String text = Component.translatable(key).getString();
        return () -> text;
    }

    private static String hex6(int color) {
        return String.format("%06X", color & 0xFFFFFF);
    }

    // -1 unless s is six hex digits. parseInt alone takes a sign, and "-FFFFF" is six characters.
    private static int parseHex6(String s) {
        if (s.length() != 6) return -1;
        try {
            return Math.max(-1, Integer.parseInt(s, 16));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static int[] ints(List<Integer> list) {
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) out[i] = list.get(i);
        return out;
    }

    // Item display names resolve a Component + format a String; the picker draws them every frame for every
    // visible row and the filter walks them on each search. Items are registry singletons, so the resolved
    // name is stable, cache it. Icon ItemStacks are cached the same way to skip the per-row allocation.
    private static final Map<Item, String> ITEM_NAME_CACHE = new IdentityHashMap<>();
    private static final Map<Item, ItemStack> ITEM_ICON_CACHE = new IdentityHashMap<>();

    private static String itemName(Item item) {
        return ITEM_NAME_CACHE.computeIfAbsent(item, it -> new ItemStack(it).getHoverName().getString());
    }

    private static ItemStack itemIcon(Item item) {
        return ITEM_ICON_CACHE.computeIfAbsent(item, ItemStack::new);
    }

    private final InteractionHand wandHand;

    private final List<String>        layerDesigns      = new ArrayList<>();
    private final List<List<Integer>> layerColors       = new ArrayList<>();
    private final List<Float>         layerSpeeds       = new ArrayList<>();
    private final List<Boolean>       layerInterpolates = new ArrayList<>();
    private final List<Float>         layerScales       = new ArrayList<>();
    private final List<Boolean>       layerSimultaneous = new ArrayList<>();
    private final List<Integer>       layerScrollDirs   = new ArrayList<>();
    private final List<Float>         layerScrollOffsets = new ArrayList<>();
    private int selectedLayer = 0;

    private int editingColorIdx = 0;

    private boolean glowEnabled = false;
    private final List<Integer> glowOverrideColors = new ArrayList<>();
    private boolean editingGlowColor = false;
    private int editingGlowColorIdx = 0;

    private String trimName = "";
    private int trimNameColor = 0xFFFFFFFF;

    private int editR = 0x88, editG = 0x44, editB = 0xEE, editA = 0xFF;

    private Item      previewItem  = Items.NETHERITE_SWORD;
    private ItemStack previewStack = ItemStack.EMPTY;

    private int px, py;

    // Built on the item picker's first open.
    private List<Item> allItems = null;
    // builtin is null for a server blueprint. nameRgb is read once, when the list is built.
    private record ImportRow(String name, @Nullable BuiltinTrims.Entry builtin, int nameRgb) {}
    private List<ImportRow> allGlints = new ArrayList<>();
    // The pool size the list was last built from, so the picker rebuilds when the sync lands.
    private int lastListedCount = -1;
    private static final int IMP_TRASH_W = 11; // trash hotzone at the right edge of a hovered row
    private static final int ITEM_PICKER_W = 200, ITEM_PICKER_H = 8 * 18 + 20;

    private final Picker<String> designPicker = new Picker<>(190, 10, 13, 5, 8, () -> px + 98, () -> py + 38,
            lq -> lq.isEmpty() ? new ArrayList<>(GlintTrimItem.PATTERNS) : GlintTrimItem.PATTERNS.stream()
                    .filter(d -> d.toLowerCase(Locale.ROOT).contains(lq)).collect(Collectors.toList()),
            d -> d.equals(layerDesigns.get(selectedLayer)),
            (g, d, x, y, right, hovered, mx) -> label(g, d, x + 4, y + 3, 0xDDDDDD),
            (d, mx, right) -> {
                layerDesigns.set(selectedLayer, d);
                refreshPreview();
                Minecraft.getInstance().schedule(this::rebuildWidgets);
                return true;
            }, null);
    private final Picker<ImportRow> importPicker = new Picker<>(190, 10, 13, 5, 8, () -> px + 98, () -> py + 54,
            lq -> lq.isEmpty() ? new ArrayList<>(allGlints) : allGlints.stream()
                    .filter(r -> r.name().toLowerCase(Locale.ROOT).contains(lq)).collect(Collectors.toList()),
            null,
            (g, row, x, y, right, hovered, mx) -> {
                label(g, row.name(), x + 4, y + 2, row.nameRgb() == TrimJson.NO_NAME_COLOR ? 0xDDDDDD : row.nameRgb());
                // Trash icon on the far right of a hovered row (mirrors the Glint Table's import list). Built-in
                // rows can't be deleted.
                if (hovered && row.builtin() == null) {
                    boolean onTrash = mx >= right - IMP_TRASH_W && mx < right;
                    GuiHelpers.drawTrashIcon(g, right - IMP_TRASH_W + 2, y + 3, onTrash ? 0xFFFF5555 : 0xFFB05050);
                }
            },
            (row, mx, right) -> {
                // Trash hotzone on the right edge deletes a server blueprint; anywhere else loads it.
                if (mx >= right - IMP_TRASH_W && row.builtin() == null) {
                    deleteImport(row.name());
                    return false;
                }
                boolean loaded = loadBlueprint(row);
                rebuildWidgets();
                return loaded;
            }, Component.translatable("screen.customglint.glint_editor.import_empty"));
    private final Picker<Item> itemPicker = new Picker<>(ITEM_PICKER_W, 8, 18, 6, 10,
            () -> Math.max(2, Math.min(width - ITEM_PICKER_W - 2, px + 8)),
            () -> Math.max(2, Math.min(height - ITEM_PICKER_H - 2, py + 159)),
            lq -> {
                if (allItems == null) return new ArrayList<>();
                return lq.isEmpty() ? new ArrayList<>(allItems) : allItems.stream().filter(item -> {
                    Identifier rl = BuiltInRegistries.ITEM.getKey(item);
                    return (rl != null && rl.toString().contains(lq))
                            || itemName(item).toLowerCase(Locale.ROOT).contains(lq);
                }).collect(Collectors.toList());
            },
            null,
            (g, item, x, y, right, hovered, mx) -> {
                g.item(itemIcon(item), x + 2, y + 1);
                label(g, font.plainSubstrByWidth(itemName(item), ITEM_PICKER_W - 30), x + 20, y + 5, 0xDDDDDD);
            },
            (item, mx, right) -> {
                previewItem = item;
                refreshPreview();
                syncWandState();
                return true;
            }, null);

    private EditBox hexBox, rBox, gBox, bBox, aBox;
    private EditBox trimNameBox, nameHexBox;
    private EditBox glowHexBox;
    private BevelButton skinBtn, soundBtn;

    public GlintEditorScreen(InteractionHand hand) {
        super(Component.translatable("screen.customglint.glint_editor.title"));
        this.wandHand = hand;

        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            ItemStack wandStack = mc.player.getItemInHand(hand);
            CustomGlint.Data d = CustomGlint.read(wandStack);
            if (d != null) setLayers(d.layers());
            glowEnabled = CustomGlint.isGlowing(wandStack);
            for (int c : CustomGlint.getGlowColors(wandStack)) glowOverrideColors.add(c);
        }
        if (layerDesigns.isEmpty()) setLayers(new CustomGlint.Layer[0]);
        loadEditRGB();
    }

    // Replaces all eight layer lists at once, so they stay the same length. No layers gives the starting one.
    private void setLayers(CustomGlint.Layer[] layers) {
        layerDesigns.clear();
        layerColors.clear();
        layerSpeeds.clear();
        layerInterpolates.clear();
        layerScales.clear();
        layerSimultaneous.clear();
        layerScrollDirs.clear();
        layerScrollOffsets.clear();
        for (CustomGlint.Layer layer : layers) addLayer(layer);
        if (layerDesigns.isEmpty()) {
            addLayer(new CustomGlint.Layer(designRL("sparkle"), new int[]{DEFAULT_COLOR}, 1.0f, true, 1.0f, true,
                    CustomGlint.SCROLL_E, 0.0f));
        }
    }

    private void addLayer(CustomGlint.Layer layer) {
        layerDesigns.add(designShortName(layer.design()));
        List<Integer> colors = new ArrayList<>();
        for (int c : layer.colors()) colors.add(c);
        layerColors.add(colors);
        layerSpeeds.add(layer.speed());
        layerInterpolates.add(layer.interpolate());
        layerScales.add(layer.patternScale());
        layerSimultaneous.add(layer.simultaneous());
        layerScrollDirs.add(layer.scrollDir());
        layerScrollOffsets.add(layer.scrollOffset());
    }

    private List<Integer> currentColors() {
        return layerColors.get(selectedLayer);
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
        seedBox(hexBox, hex6((editR << 16) | (editG << 8) | editB), this::onHexChanged);
    }

    private void syncGlowHexBox() {
        if (glowHexBox == null || editingGlowColorIdx >= glowOverrideColors.size()) return;
        seedBox(glowHexBox, hex6(glowOverrideColors.get(editingGlowColorIdx)), s -> {
            int rgb = parseHex6(s);
            if (rgb < 0 || editingGlowColorIdx >= glowOverrideColors.size()) return;
            int alpha = (glowOverrideColors.get(editingGlowColorIdx) >> 24) & 0xFF; // glow alpha is edited elsewhere, keep it
            glowOverrideColors.set(editingGlowColorIdx, (alpha << 24) | rgb);
            refreshPreview();
        });
    }

    private void syncChannelBoxes() {
        seedBox(rBox, String.valueOf(editR), this::onRChanged);
        seedBox(gBox, String.valueOf(editG), this::onGChanged);
        seedBox(bBox, String.valueOf(editB), this::onBChanged);
        seedBox(aBox, String.valueOf(editA), this::onAChanged);
    }

    // The responder is detached for the setValue, so the box can't re-enter the edit that just changed the color.
    // The box is null before init.
    private static void seedBox(EditBox box, String value, Consumer<String> responder) {
        if (box == null) return;
        box.setResponder(null);
        box.setValue(value);
        box.setResponder(responder);
    }

    private void onHexChanged(String s) {
        int rgb = parseHex6(s);
        if (rgb < 0) return;
        editR = (rgb >> 16) & 0xFF;
        editG = (rgb >>  8) & 0xFF;
        editB =  rgb        & 0xFF;
        saveEditRGB();
        syncChannelBoxes();
        refreshPreview();
    }

    private void onRChanged(String s) { onChannelChanged(s, c -> editR = c, true); }
    private void onGChanged(String s) { onChannelChanged(s, c -> editG = c, true); }
    private void onBChanged(String s) { onChannelChanged(s, c -> editB = c, true); }
    private void onAChanged(String s) { onChannelChanged(s, c -> editA = c, false); } // alpha isn't in the hex, so no hex re-sync

    // An out-of-range value snaps the box back.
    private void onChannelChanged(String s, IntConsumer store, boolean syncHex) {
        try {
            int v = Integer.parseInt(s);
            int c = Math.max(0, Math.min(255, v));
            store.accept(c);
            saveEditRGB();
            if (syncHex) syncHexFromRGB();
            refreshPreview();
            if (c != v) syncChannelBoxes();
        } catch (NumberFormatException ignored) {}
    }

    private CustomGlint.Layer[] buildLayers() {
        CustomGlint.Layer[] layers = new CustomGlint.Layer[layerDesigns.size()];
        for (int i = 0; i < layers.length; i++) {
            layers[i] = new CustomGlint.Layer(designRL(layerDesigns.get(i)), ints(layerColors.get(i)),
                    layerSpeeds.get(i), layerInterpolates.get(i), layerScales.get(i), layerSimultaneous.get(i),
                    layerScrollDirs.get(i), layerScrollOffsets.get(i));
        }
        return layers;
    }

    // Empty means auto: the glow follows layer 0's colors.
    private int[] glowColorArray() {
        return ints(glowOverrideColors);
    }

    // The wand saves only to the server's shared pool, never to the client's own trims.
    private void saveDesign() {
        CustomGlint.Layer[] layers = buildLayers();
        if (layers.length == 0) {
            showSaveMsg(Component.translatable("screen.customglint.glint_editor.save_empty"));
            return;
        }
        int[] glowColors = glowEnabled ? glowColorArray() : new int[0];
        String json = TrimJson.toJson(null, layers, glowEnabled, glowColors, trimName,
                trimName.isEmpty() ? TrimJson.NO_NAME_COLOR : GlintApplyPacket.nameRgb(trimNameColor));
        String base = !trimName.isEmpty() ? trimName : layerDesigns.get(0);
        ClientPacketDistributor.sendToServer(new GlintWandSaveBlueprintPacket(base, json));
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

    private void drawSaveMsg(GuiGraphicsExtractor g) {
        if (saveMsg == null || Util.getMillis() >= saveMsgUntil) return;
        int tw = font.width(saveMsg);
        int cx = px + PANEL_W / 2, ty = py + 8;
        g.fill(cx - tw / 2 - 3, ty - 2, cx + tw / 2 + 3, ty + 10, 0xE0000000);
        g.text(font, saveMsg, cx - tw / 2, ty, 0xFFFFFFFF, false);
    }

    private void refreshPreview() {
        previewStack = new ItemStack(previewItem);
        CustomGlint.Layer[] layers = buildLayers();
        CustomGlint.write(previewStack, layers);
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
        skin = GlintWandSkin.byIndex(GlintClientConfig.glintWandSkin());
        // Warm all skin background textures now (idempotent) so cycling skins doesn't cold-load a PNG mid-click.
        GlintWandSkin.preloadTextures();

        skinBtn = addRenderableWidget(new BevelButton(px + 8, py + 232, 62, 14, 3, true,
                () -> Component.translatable("screen.customglint.skin." + skin.name.toLowerCase(Locale.ROOT)).getString(),
                () -> skin.labelHdr, () -> skin.guiFace, b -> cycleSkin(b == 1 ? -1 : 1)));
        soundBtn = addRenderableWidget(new BevelButton(px + 72, py + 232, 14, 14, 3, false,
                () -> "♪", () -> GlintClientConfig.glintTableSound() ? skin.costOk : skin.costBad,
                () -> skin.guiFace, b -> GlintClientConfig.setGlintTableSound(!GlintClientConfig.glintTableSound())));
        tip(skinBtn, "screen.customglint.glint_editor.tip.skin");
        tip(soundBtn, "screen.customglint.glint_editor.tip.sound");

        tip(bevel(px + 8, py + 248, 80, 14,
                fixed("screen.customglint.glint_editor.save_design"), this::saveDesign),
                "screen.customglint.glint_editor.tip.save_design");

        tip(bevel(px + 100, py + 22, PANEL_W - 104, 14,
                () -> Component.translatable("screen.customglint.glint_editor.design_button",
                        layerDesigns.get(selectedLayer)).getString(),
                () -> {
                    designPicker.refilter();
                    designPicker.scroll = Math.max(0, designPicker.shown.indexOf(layerDesigns.get(selectedLayer)));
                    designPicker.clampScroll();
                    designPicker.show();
                }), "screen.customglint.glint_editor.tip.design");

        tip(bevel(px + SWATCH_X + currentColors().size() * SWATCH_PITCH, py + SWATCH_Y, 14, 14, () -> "−", () -> {
            List<Integer> colors = currentColors();
            if (colors.size() > 1) {
                colors.remove(colors.size() - 1);
                if (editingColorIdx >= colors.size()) editingColorIdx = colors.size() - 1;
                loadEditRGB();
                rebuildWidgets();
            }
        }), "screen.customglint.glint_editor.tip.remove_color");

        tip(bevel(px + SWATCH_X + currentColors().size() * SWATCH_PITCH + 16, py + SWATCH_Y, 14, 14, () -> "+", () -> {
            List<Integer> colors = currentColors();
            if (colors.size() < CustomGlint.MAX_COLORS_PER_LAYER) {
                colors.add(DEFAULT_COLOR);
                editingColorIdx = colors.size() - 1;
                loadEditRGB();
                rebuildWidgets();
            }
        }), "screen.customglint.glint_editor.tip.add_color");

        // RRGGBB for the swatch being edited; alpha lives in its own field below.
        hexBox = addRenderableWidget(new EditBox(font, px + 136, py + 68, 58, 12, Component.translatable("screen.customglint.glint_editor.hex_field")));
        hexBox.setMaxLength(6);
        hexBox.setValue(hex6((editR << 16) | (editG << 8) | editB));
        hexBox.setResponder(this::onHexChanged);

        rBox = channelBox(py + 84,  "R", editR, this::onRChanged);
        gBox = channelBox(py + 100, "G", editG, this::onGChanged);
        bBox = channelBox(py + 116, "B", editB, this::onBChanged);
        aBox = channelBox(py + 132, "A", editA, this::onAChanged);

        // Speed and pattern scale, 0.10×..8.0× (0.10 steps below 1×, 0.5 above), matching the Glint Table.
        stepperPair(py + 152, layerSpeeds, "screen.customglint.glint_editor.tip.speed");
        stepperPair(py + 168, layerScales, "screen.customglint.glint_editor.tip.scale");

        tip(bevel(px + 100, py + 186, 90, 14,
                () -> Component.translatable("screen.customglint.glint_editor.smooth",
                        Component.translatable(layerInterpolates.get(selectedLayer)
                                ? "screen.customglint.glint_editor.on" : "screen.customglint.glint_editor.off")).getString(),
                () -> layerInterpolates.get(selectedLayer) ? skin.costOk : skin.labelHdr,
                () -> { layerInterpolates.set(selectedLayer, !layerInterpolates.get(selectedLayer)); refreshPreview(); }),
                "screen.customglint.glint_editor.tip.interpolation");

        tip(bevel(px + 196, py + 186, 96, 14,
                () -> Component.translatable("screen.customglint.glint_editor.mode",
                        Component.translatable(layerSimultaneous.get(selectedLayer)
                                ? "screen.customglint.glint_editor.mode_simultaneous" : "screen.customglint.glint_editor.mode_cycle")).getString(),
                () -> { layerSimultaneous.set(selectedLayer, !layerSimultaneous.get(selectedLayer)); refreshPreview(); }),
                "screen.customglint.glint_editor.tip.type");

        // Rebuilds widgets so the static-offset stepper comes and goes with the mode.
        int sd = layerScrollDirs.get(selectedLayer);
        tip(bevel(px + 100, py + 202, 90, 14,
                () -> Component.translatable("screen.customglint.glint_editor.scroll",
                        GlintTrimItem.scrollLabel(layerScrollDirs.get(selectedLayer))).getString(),
                () -> {
                    layerScrollDirs.set(selectedLayer, (layerScrollDirs.get(selectedLayer) + 1) % (CustomGlint.SCROLL_SE + 1));
                    refreshPreview();
                    rebuildWidgets();
                }),
                sd == CustomGlint.SCROLL_STATIC ? "screen.customglint.glint_editor.tip.scroll_static"
                                                : "screen.customglint.glint_editor.tip.scroll");

        if (sd == CustomGlint.SCROLL_STATIC) {
            tip(bevel(px + 196, py + 202, 14, 14, () -> "−", () -> {
                layerScrollOffsets.set(selectedLayer, Math.max(0.0f, Math.round((layerScrollOffsets.get(selectedLayer) - 0.05f) * 20) / 20.0f));
                refreshPreview();
            }), "screen.customglint.glint_editor.tip.offset");
            tip(bevel(px + 244, py + 202, 14, 14, () -> "+", () -> {
                layerScrollOffsets.set(selectedLayer, Math.min(1.0f, Math.round((layerScrollOffsets.get(selectedLayer) + 0.05f) * 20) / 20.0f));
                refreshPreview();
            }), "screen.customglint.glint_editor.tip.offset");
        }

        tip(bevel(px + 8, py + 100, 80, 14,
                fixed("screen.customglint.glint_editor.import"), () -> {
            importPicker.scroll = 0;
            openImportList();
            importPicker.show();
        }), "screen.customglint.glint_editor.tip.import");

        tip(bevel(px + 8, py + 116, 80, 14,
                fixed("screen.customglint.glint_editor.change_item"), () -> {
            if (allItems == null) allItems = BuiltInRegistries.ITEM.stream()
                    .filter(item -> { Identifier k = BuiltInRegistries.ITEM.getKey(item); return k == null || !k.getNamespace().equals("customglint"); })
                    .collect(Collectors.toList());
            // Keep the previous scroll position on reopen (handy after giving yourself an item); the search
            // responder resets it to the top only when the query text changes.
            itemPicker.refilter();
            itemPicker.show();
        }), "screen.customglint.glint_editor.tip.change_item");

        tip(bevel(px + 8, py + 132, 80, 14,
                fixed("screen.customglint.glint_editor.give_item"), () -> {
            String itemId = String.valueOf(BuiltInRegistries.ITEM.getKey(previewItem));
            ClientPacketDistributor.sendToServer(new GlintApplyPacket(wandHand, false, buildLayers(), itemId,
                    glowEnabled, glowColorArray(), trimName, trimNameColor));
        }), "screen.customglint.glint_editor.tip.give_item");

        tip(bevel(px + 8, py + 148, 80, 14,
                fixed("screen.customglint.glint_editor.give_trim"), () -> {
            ClientPacketDistributor.sendToServer(new GiveGlintTrimPacket(buildLayers(), glowEnabled,
                    glowColorArray(), trimName, trimNameColor));
        }), "screen.customglint.glint_editor.tip.give_trim");

        tip(bevel(px + 8, py + 164, 80, 14,
                fixed("screen.customglint.glint_editor.apply_hand"), () -> {
            ClientPacketDistributor.sendToServer(new GlintApplyPacket(wandHand, false, buildLayers(), "",
                    glowEnabled, glowColorArray(), trimName, trimNameColor));
        }), "screen.customglint.glint_editor.tip.apply_hand");

        tip(bevel(px + 8, py + 180, 80, 14,
                fixed("screen.customglint.glint_editor.remove"),
                () -> ClientPacketDistributor.sendToServer(new GlintApplyPacket(wandHand, true, new CustomGlint.Layer[0], "", false, new int[0]))),
                "screen.customglint.glint_editor.tip.remove");

        tip(bevel(px + 8, py + 196, 80, 14,
                () -> Component.translatable("screen.customglint.glint_editor.glow",
                        Component.translatable(glowEnabled ? "screen.customglint.glint_editor.on" : "screen.customglint.glint_editor.off")).getString(),
                () -> glowEnabled ? skin.costOk : skin.labelHdr,
                () -> { glowEnabled = !glowEnabled; refreshPreview(); }),
                "screen.customglint.glint_editor.tip.glow");

        tip(bevel(px + 8, py + 212, 80, 14,
                () -> Component.translatable("screen.customglint.glint_editor.name",
                        Component.translatable(trimName.isEmpty() ? "screen.customglint.glint_editor.off" : "screen.customglint.glint_editor.on")).getString(),
                () -> trimName.isEmpty() ? skin.labelHdr : skin.costOk, () -> {
            if (!trimName.isEmpty()) {
                trimName = "";
                if (trimNameBox != null) trimNameBox.setVisible(false);
                if (nameHexBox != null) nameHexBox.setVisible(false);
            } else {
                trimName = Component.translatable("screen.customglint.glint_editor.default_name").getString();
                if (trimNameBox != null) {
                    trimNameBox.setValue(trimName);
                    trimNameBox.setVisible(true);
                }
                if (nameHexBox != null) nameHexBox.setVisible(true);
            }
        }), "screen.customglint.glint_editor.tip.name");

        // Name text field (positioned below glow info, aligned with Smooth button area). Re-seed the value
        // from trimName BEFORE wiring the responder, so an init() re-run (resize, or the rebuildWidgets that
        // follows loading an import) keeps the current name instead of blanking the box.
        trimNameBox = addRenderableWidget(new EditBox(font, px + 100, py + 254, 90, 12, Component.translatable("screen.customglint.glint_editor.trim_name")));
        trimNameBox.setMaxLength(GlintApplyPacket.MAX_NAME_LENGTH);
        trimNameBox.setValue(trimName);
        trimNameBox.setResponder(s -> trimName = s);
        trimNameBox.setVisible(!trimName.isEmpty());

        nameHexBox = addRenderableWidget(new EditBox(font, px + 193, py + 254, 50, 12, Component.translatable("screen.customglint.glint_editor.name_color")));
        nameHexBox.setMaxLength(6);
        nameHexBox.setValue(hex6(GlintApplyPacket.nameRgb(trimNameColor)));
        nameHexBox.setResponder(s -> {
            int rgb = parseHex6(s);
            if (rgb >= 0) trimNameColor = GlintApplyPacket.packNameColor(rgb);
        });
        nameHexBox.setVisible(!trimName.isEmpty());

        if (glowOverrideColors.isEmpty()) {
            tip(bevel(px + 162, py + 218, 82, 14,
                    fixed("screen.customglint.glint_editor.auto_to_custom"), () -> {
                List<Integer> l0 = layerColors.get(0);
                glowOverrideColors.add(l0.isEmpty() ? DEFAULT_COLOR : l0.get(0));
                editingGlowColor = true;
                editingGlowColorIdx = 0;
                loadEditRGB();
                syncChannelBoxes();
                syncHexFromRGB();
                rebuildWidgets();
            }), "screen.customglint.glint_editor.tip.glow_mode");
        } else {
            tip(bevel(px + 162, py + 218, 82, 14,
                    fixed("screen.customglint.glint_editor.custom_to_auto"), () -> {
                glowOverrideColors.clear();
                editingGlowColor = false;
                rebuildWidgets();
            }), "screen.customglint.glint_editor.tip.glow_mode");

            glowHexBox = addRenderableWidget(new EditBox(font, px + 248, py + 220, 46, 12, Component.translatable("screen.customglint.glint_editor.glow_hex")));
            glowHexBox.setMaxLength(6);
            syncGlowHexBox();

            bevel(px + SWATCH_X + glowOverrideColors.size() * SWATCH_PITCH, py + GLOW_SWATCH_Y, 14, 14, () -> "−", () -> {
                if (glowOverrideColors.size() > 1) {
                    glowOverrideColors.remove(glowOverrideColors.size() - 1);
                    if (editingGlowColorIdx >= glowOverrideColors.size()) {
                        editingGlowColorIdx = glowOverrideColors.size() - 1;
                    }
                    if (editingGlowColor) { loadEditRGB(); syncChannelBoxes(); syncHexFromRGB(); }
                    rebuildWidgets();
                }
            });

            bevel(px + SWATCH_X + glowOverrideColors.size() * SWATCH_PITCH + 16, py + GLOW_SWATCH_Y, 14, 14, () -> "+", () -> {
                if (glowOverrideColors.size() < CustomGlint.MAX_COLORS_PER_LAYER) {
                    glowOverrideColors.add(0xFFFFFFFF); // new glow colors start white, not the layer purple
                    editingGlowColorIdx = glowOverrideColors.size() - 1;
                    editingGlowColor = true;
                    loadEditRGB();
                    syncChannelBoxes();
                    syncHexFromRGB();
                    rebuildWidgets();
                }
            });
        }

        // The pickers' search boxes are managed manually (not added to renderables). Preserve the query across
        // an init() re-run (a screen-customization mod like FancyMenu triggers one) so a partially-typed
        // search isn't wiped, and re-focus if the picker is currently open.
        designPicker.initSearch(30, "screen.customglint.glint_editor.search_designs");
        importPicker.initSearch(40, "screen.customglint.glint_editor.search_glints");
        itemPicker.initSearch(40, "screen.customglint.glint_editor.search_items");

        refreshPreview();
    }

    private void syncWandState() {
        ClientPacketDistributor.sendToServer(new GlintApplyPacket(wandHand, false, buildLayers(), "",
                glowEnabled, glowColorArray(), trimName, trimNameColor, true));
    }

    // The server's reply arrives a tick later; extractRenderState rebuilds the list when it lands.
    private void openImportList() {
        ClientPacketDistributor.sendToServer(new GlintWandRequestBlueprintsPacket());
        rebuildImportList();
    }

    private void rebuildImportList() {
        List<String> names = new ArrayList<>(GlintServerBlueprintsSyncPacket.CLIENT_SERVER_BLUEPRINTS.keySet());
        names.sort(String.CASE_INSENSITIVE_ORDER);
        allGlints = new ArrayList<>();
        Set<String> listed = new HashSet<>();
        for (String n : names) {
            allGlints.add(new ImportRow(n, null,
                    TrimJson.nameRgbOf(GlintServerBlueprintsSyncPacket.CLIENT_SERVER_BLUEPRINTS.get(n))));
            listed.add(n.toLowerCase(Locale.ROOT));
        }
        // A saved copy of a built-in under the same name stands in for it, so it isn't listed twice.
        for (BuiltinTrims.Entry b : BuiltinTrims.all()) {
            if (!listed.contains(b.name().toLowerCase(Locale.ROOT)))
                allGlints.add(new ImportRow(b.name(), b, b.trim().nameRgb()));
        }
        lastListedCount = GlintServerBlueprintsSyncPacket.CLIENT_SERVER_BLUEPRINTS.size();
        importPicker.refilter();
    }

    private boolean loadBlueprint(ImportRow row) {
        String json = row.builtin() != null ? row.builtin().json()
                : GlintServerBlueprintsSyncPacket.CLIENT_SERVER_BLUEPRINTS.get(row.name());
        if (json == null) return false;
        TrimJson t = TrimJson.parse(json, MAX_LAYERS);
        if (t == null) return false; // malformed: there is nothing useful to tell the player mid-edit
        try {
            setLayers(t.layers());

            selectedLayer = 0;
            // The imported layer may carry fewer colors than the one we were editing; reset so the render
            // path's colors.get(editingColorIdx) can't index past the new (shorter) list.
            editingColorIdx = 0;

            glowEnabled = t.glowing();

            // Manual glow colors, saved by the Save Design / Glint Table export; absent → auto mode (glow
            // follows layer 0), so clear any leftover overrides from the trim we were editing.
            glowOverrideColors.clear();
            editingGlowColor = false;
            for (int c : t.glowColors()) glowOverrideColors.add(c);

            trimName = t.displayName();
            trimNameColor = t.nameRgb() == TrimJson.NO_NAME_COLOR ? 0xFFFFFFFF : GlintApplyPacket.packNameColor(t.nameRgb());

            if (trimNameBox != null) {
                trimNameBox.setValue(trimName);
                trimNameBox.setVisible(!trimName.isEmpty());
            }
            if (nameHexBox != null) {
                nameHexBox.setValue(hex6(GlintApplyPacket.nameRgb(trimNameColor)));
                nameHexBox.setVisible(!trimName.isEmpty());
            }
            loadEditRGB();
            syncChannelBoxes();
            syncHexFromRGB();
            refreshPreview();
            syncWandState();
            return true;
        } catch (Exception e) {
            // A layer the editor can't show. There is nothing useful to tell the player mid-edit, so drop it.
            return false;
        }
    }

    // 26.1 GuiGraphicsExtractor.text skips a color whose alpha is 0, so every label ORs in an opaque one.
    // Flat text (no drop shadow), matching the Glint Table. A shadow muddies dark text on the light Default
    // skin; flat reads crisp on every theme.
    private void label(GuiGraphicsExtractor g, Component c, int x, int y, int color) {
        g.text(this.font, c, x, y, 0xFF000000 | color, false);
    }

    private void label(GuiGraphicsExtractor g, String s, int x, int y, int color) {
        g.text(this.font, s, x, y, 0xFF000000 | color, false);
    }

    private void centered(GuiGraphicsExtractor g, String s, int x, int y, int color) {
        g.text(this.font, s, x - this.font.width(s) / 2, y, 0xFF000000 | color, false);
    }

    /**
     * A skinned button backed by the widget system, mirroring the Glint Table's. The label, text colour and
     * base face are pulled live each frame from suppliers, so a toggle button shows changing state without
     * being recreated. Left-click only by default; the skin button opts into right-click.
     */
    private final class BevelButton extends AbstractWidget {
        private final Supplier<String> label;
        private final IntSupplier textColor;
        private final IntSupplier faceColor;
        private final int textDy;
        private final IntConsumer onPress;
        private final boolean rightToo;
        Supplier<List<Component>> tooltip; // hover tooltip lines, or null for none

        BevelButton(int x, int y, int w, int h, int textDy, boolean rightToo,
                    Supplier<String> label, IntSupplier textColor, IntSupplier faceColor, IntConsumer onPress) {
            super(x, y, w, h, Component.empty());
            this.label = label; this.textColor = textColor; this.faceColor = faceColor;
            this.textDy = textDy; this.onPress = onPress; this.rightToo = rightToo;
        }

        @Override
        protected void extractWidgetRenderState(GuiGraphicsExtractor g, int mx, int my, float a) {
            int face = !active ? skin.btnDisabled : (isHovered() ? skin.btnHover : faceColor.getAsInt());
            skin.raised(g, getX(), getY(), getWidth(), getHeight(), face);
            centered(g, label.get(), getX() + getWidth() / 2, getY() + textDy, active ? textColor.getAsInt() : skin.labelDim);
        }

        @Override
        protected boolean isValidClickButton(MouseButtonInfo info) {
            return info.button() == 0 || (rightToo && info.button() == 1);
        }

        @Override
        public void onClick(MouseButtonEvent event, boolean doubleClick) {
            onPress.accept(event.button());
        }

        @Override
        public void playDownSound(SoundManager soundManager) {
            if (GlintClientConfig.glintTableSound()) super.playDownSound(soundManager);
        }

        @Override
        protected void updateWidgetNarration(NarrationElementOutput out) {
            out.add(NarratedElementType.TITLE, Component.literal(label.get()));
        }
    }

    private BevelButton bevel(int x, int y, int w, int h, Supplier<String> label, Runnable onPress) {
        return addRenderableWidget(new BevelButton(x, y, w, h, (h - 8) / 2, false,
                label, () -> skin.labelHdr, () -> skin.guiFace, b -> onPress.run()));
    }

    private BevelButton bevel(int x, int y, int w, int h, Supplier<String> label, IntSupplier textColor, Runnable onPress) {
        return addRenderableWidget(new BevelButton(x, y, w, h, (h - 8) / 2, false,
                label, textColor, () -> skin.guiFace, b -> onPress.run()));
    }

    // One line per key. Returns the button, so creation wraps inline: tip(bevel(...), key).
    private BevelButton tip(BevelButton b, String... keys) {
        b.tooltip = () -> {
            List<Component> lines = new ArrayList<>(keys.length);
            for (String k : keys) lines.add(Component.translatable(k));
            return lines;
        };
        return b;
    }

    private EditBox channelBox(int y, String caption, int value, Consumer<String> responder) {
        EditBox box = addRenderableWidget(new EditBox(font, px + 116, y, 36, 12, Component.literal(caption)));
        box.setMaxLength(3);
        box.setValue(String.valueOf(value));
        box.setResponder(responder);
        return box;
    }

    private void stepperPair(int y, List<Float> values, String tipKey) {
        tip(bevel(px + 148, y, 14, 14, () -> "−", () -> {
            values.set(selectedLayer, GuiHelpers.stepDown(values.get(selectedLayer)));
            refreshPreview();
        }), tipKey);
        tip(bevel(px + 196, y, 14, 14, () -> "+", () -> {
            values.set(selectedLayer, GuiHelpers.stepUp(values.get(selectedLayer)));
            refreshPreview();
        }), tipKey);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float dt) {
        // Skinned panel background, frame, divider and preview recess are baked into the skin PNG.
        skin.windowPanel(g, px, py, PANEL_W, PANEL_H);

        label(g, Component.translatable("screen.customglint.glint_editor.preview"), px + 8, py + 8, skin.accent);

        // Preview box interior (the recess outline is part of the PNG; the item draws over it below).
        int bx = px + 8, by = py + 18;

        int tabRowY = py + 6;
        for (int i = 0; i < layerDesigns.size(); i++) {
            int tx = px + 100 + i * 22;
            boolean sel = (i == selectedLayer);
            skin.raised(g, tx - 1, tabRowY - 1, 22, 16, sel ? skin.tabActive : skin.tabIdle);
            centered(g, String.valueOf(i + 1), tx + 10, tabRowY + 3, skin.labelHdr);
            if (sel && layerDesigns.size() > 1) {
                g.fill(tx + 13, tabRowY, tx + 20, tabRowY + 8, skin.costBad);
                label(g, "x", tx + 14, tabRowY + 1, 0xFFFFFF);
            }
        }
        if (layerDesigns.size() < MAX_LAYERS) {
            int plusX = px + 100 + layerDesigns.size() * 22;
            skin.raised(g, plusX - 1, tabRowY - 1, 22, 16, skin.guiFace);
            centered(g, "+", plusX + 10, tabRowY + 3, skin.costOk);
        }

        label(g, Component.translatable("screen.customglint.glint_editor.colors"), px + 100, py + 40, skin.accent);
        label(g, Component.translatable("screen.customglint.glint_editor.hex"), px + 100, py + 70, skin.labelDim);
        label(g, "R:", px + 100, py + 86, skin.chR);
        label(g, "G:", px + 100, py + 102, skin.chG);
        label(g, "B:", px + 100, py + 118, skin.chB);
        label(g, "A:", px + 100, py + 134, skin.labelDim);
        label(g, Component.translatable("screen.customglint.glint_editor.speed"), px + 100, py + 154, skin.labelDim);
        label(g, Component.translatable("screen.customglint.glint_editor.scale"), px + 100, py + 170, skin.labelDim);
        label(g, Component.translatable("screen.customglint.glint_editor.glow_color"), px + 100, py + 220, glowEnabled ? skin.accent : skin.labelDim);
        if (glowOverrideColors.isEmpty()) {
            label(g, Component.translatable("screen.customglint.glint_editor.glow_auto"), px + 100, py + 238, glowEnabled ? skin.labelDim : skin.btnDisabled);
        }

        // Widgets (buttons + added edit boxes). Background is drawn by the framework
        // before extractRenderState, so no renderBackground call here.
        super.extractRenderState(g, mx, my, dt);

        if (!previewStack.isEmpty()) {
            var pose = g.pose();
            pose.pushMatrix();
            pose.translate(bx + PREVIEW_SZ / 2f, by + PREVIEW_SZ / 2f);
            pose.scale(5.0f, 5.0f);
            g.item(previewStack, -8, -8);
            pose.popMatrix();
        }

        List<Integer> colors = currentColors();
        for (int i = 0; i < colors.size(); i++) {
            int sx = px + SWATCH_X + i * SWATCH_PITCH;
            int sy = py + SWATCH_Y;
            g.fill(sx - 1, sy - 1, sx + 17, sy + 17,
                   i == editingColorIdx ? skin.ring : skin.guiShadow);
            g.fill(sx, sy, sx + 16, sy + 16, 0xFF000000 | (colors.get(i) & 0xFFFFFF));
        }

        int previewColor = (editingGlowColor && editingGlowColorIdx < glowOverrideColors.size())
                ? glowOverrideColors.get(editingGlowColorIdx)
                : (colors.isEmpty() ? 0 : colors.get(Math.min(editingColorIdx, colors.size() - 1)));
        g.fill(px + 120, py + 68, px + 132, py + 80, 0xFF000000 | (previewColor & 0xFFFFFF));

        if (!glowOverrideColors.isEmpty()) {
            for (int i = 0; i < glowOverrideColors.size(); i++) {
                int sx = px + SWATCH_X + i * SWATCH_PITCH;
                int sy = py + GLOW_SWATCH_Y;
                g.fill(sx - 1, sy - 1, sx + 17, sy + 17,
                        (editingGlowColor && i == editingGlowColorIdx) ? skin.ring : skin.guiShadow);
                g.fill(sx, sy, sx + 16, sy + 16, 0xFF000000 | (glowOverrideColors.get(i) & 0xFFFFFF));
            }
        }

        centered(g, GuiHelpers.fmtVal(layerSpeeds.get(selectedLayer)) + "×", px + 175, py + 154, skin.labelHdr);
        centered(g, GuiHelpers.fmtVal(layerScales.get(selectedLayer)) + "×", px + 175, py + 170, skin.labelHdr);
        if (layerScrollDirs.get(selectedLayer) == CustomGlint.SCROLL_STATIC) {
            centered(g, String.format(Locale.ROOT, "%.2f", layerScrollOffsets.get(selectedLayer)), px + 227, py + 204, skin.labelHdr);
        }

        // The server's reply to the open-time request (or a save/delete re-sync) arrives asynchronously;
        // rebuild the list when the synced pool changes size so new/removed blueprints show up.
        if (importPicker.open && GlintServerBlueprintsSyncPacket.CLIENT_SERVER_BLUEPRINTS.size() != lastListedCount) {
            rebuildImportList();
        }
        Picker<?> picker = openPicker();
        if (picker != null) picker.render(g, mx, my, dt);

        drawSaveMsg(g);

        // Hover tooltips for the control buttons (suppressed while an overlay owns the mouse).
        if (picker == null) {
            boolean shown = false;
            for (var child : children()) {
                if (!(child instanceof BevelButton bb) || bb.tooltip == null || !bb.visible) continue;
                if (mx < bb.getX() || mx >= bb.getX() + bb.getWidth() || my < bb.getY() || my >= bb.getY() + bb.getHeight()) continue;
                List<Component> lines = bb.tooltip.get();
                if (!lines.isEmpty()) { g.setTooltipForNextFrame(font, lines, Optional.empty(), mx, my); shown = true; break; }
            }
            // The add-layer "+" tab is hand-drawn, not a widget, so tooltip it here.
            if (!shown && layerDesigns.size() < MAX_LAYERS) {
                int plusX = px + 100 + layerDesigns.size() * 22, plusY = py + 6;
                if (mx >= plusX - 1 && mx < plusX + 21 && my >= plusY - 1 && my < plusY + 15)
                    g.setTooltipForNextFrame(font, Component.translatable("screen.customglint.glint_editor.tip.add_layer"), mx, my);
            }
        }
    }

    // The local mirror drops it at once; the server's re-sync follows.
    private void deleteImport(String name) {
        ClientPacketDistributor.sendToServer(new GlintWandDeleteBlueprintPacket(name));
        GlintServerBlueprintsSyncPacket.CLIENT_SERVER_BLUEPRINTS.remove(name);
        rebuildImportList();
    }

    @FunctionalInterface
    private interface RowDrawer<T> {
        void draw(GuiGraphicsExtractor g, T entry, int x, int y, int right, boolean hovered, int mx);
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
        // minThumb is the shortest the scrollbar thumb may get, in px. The drawn thumb and the drag math have to
        // agree on it or the thumb jumps away from the cursor.
        private final int w, rows, rowH, sbInset, minThumb;
        private final IntSupplier x, y;
        private final Function<String, List<T>> filter;
        @Nullable private final Predicate<T> marked;
        private final RowDrawer<T> drawRow;
        private final RowAction<T> onPick;
        @Nullable private final Component emptyText;

        boolean open;
        int scroll;
        List<T> shown = new ArrayList<>();
        private EditBox search;
        private boolean dragging;

        Picker(int w, int rows, int rowH, int sbInset, int minThumb, IntSupplier x, IntSupplier y,
               Function<String, List<T>> filter, @Nullable Predicate<T> marked, RowDrawer<T> drawRow,
               RowAction<T> onPick, @Nullable Component emptyText) {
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

        void render(GuiGraphicsExtractor g, int mx, int my, float dt) {
            int ox = ox(), oy = oy(), listY = oy + 20, sbX = sbX();
            g.nextStratum();
            g.fill(ox - 1, oy - 1, ox + w + 1, oy + h() + 1, 0xFF666666);
            g.fill(ox, oy, ox + w, oy + h(), 0xEE111111);

            search.setX(ox + 2);
            search.setY(oy + 3);
            search.setWidth(w - 4);
            search.extractRenderState(g, mx, my, dt);

            if (shown.isEmpty() && emptyText != null) label(g, emptyText, ox + 4, listY + 2, 0x888888);
            for (int i = 0; i < rows && scroll + i < shown.size(); i++) {
                T entry = shown.get(scroll + i);
                int ry = listY + i * rowH;
                boolean hovered = mx >= ox && mx < sbX && my >= ry && my < ry + rowH;
                if (marked != null && marked.test(entry)) g.fill(ox, ry, sbX, ry + rowH, 0x6044AA44);
                if (hovered) g.fill(ox, ry, sbX, ry + rowH, 0x40FFFFFF);
                drawRow.draw(g, entry, ox, ry, sbX, hovered, mx);
            }

            if (shown.size() > rows) {
                int trackH = rows * rowH;
                g.fill(sbX, listY, sbX + 4, listY + trackH, 0xFF2A2A2A);
                int thumbH = thumbHeight();
                int thumbY = listY + (int) ((trackH - thumbH) * (float) scroll / (shown.size() - rows));
                g.fill(sbX, thumbY, sbX + 4, thumbY + thumbH, 0xFF888888);
            }
        }

        private int thumbHeight() {
            int trackH = rows * rowH;
            return Math.max(minThumb, trackH * rows / shown.size());
        }

        // with the thumb centered on the cursor
        private int scrollFromMouse(double my) {
            int maxScroll = Math.max(0, shown.size() - rows);
            if (maxScroll == 0) return 0;
            int thumbH = thumbHeight();
            double frac = (my - (oy() + 20) - thumbH / 2.0) / Math.max(1, rows * rowH - thumbH);
            return (int) Math.round(Math.max(0.0, Math.min(1.0, frac)) * maxScroll);
        }

        // Always true: a click never reaches the controls behind an open picker. One outside it closes it.
        boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            double mx = event.x(), my = event.y();
            int ox = ox(), oy = oy();
            if (mx >= ox + 2 && mx < ox + w - 2 && my >= oy + 3 && my < oy + 17) search.mouseClicked(event, doubleClick);
            if (!inside(mx, my)) {
                open = false;
                return true;
            }
            int listY = oy + 20, sbX = sbX();
            if (shown.size() > rows && mx >= sbX && mx < sbX + 4 && my >= listY && my < listY + rows * rowH) {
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
            scroll -= (int) Math.signum(delta);
            clampScroll();
            return true;
        }

        // Always true: a key never reaches the screen behind an open picker.
        boolean keyPressed(KeyEvent event) {
            // Force focus before forwarding: the box isn't a screen child, and screen-customization
            // mods (e.g. FancyMenu) re-run init() to apply layouts, recreating this box unfocused.
            // An unfocused EditBox silently drops every key/char, which reads as "typing does nothing".
            search.setFocused(true);
            if (search.keyPressed(event)) return true;
            if (event.key() == KEY_ESCAPE) open = false;
            return true;
        }

        boolean charTyped(CharacterEvent event) {
            search.setFocused(true);
            return search.charTyped(event);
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
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        double mx = event.x(), my = event.y();

        Picker<?> picker = openPicker();
        if (picker != null) return picker.mouseClicked(event, doubleClick);

        int tabRowY = py + 6;
        if (my >= tabRowY && my < tabRowY + 14) {
            for (int i = 0; i < layerDesigns.size(); i++) {
                int tx = px + 100 + i * 22;
                if (mx >= tx && mx < tx + 20) {
                    if (i == selectedLayer && layerDesigns.size() > 1 && mx >= tx + 13) {
                        layerDesigns.remove(i);
                        layerColors.remove(i);
                        layerSpeeds.remove(i);
                        layerInterpolates.remove(i);
                        layerScales.remove(i);
                        layerSimultaneous.remove(i);
                        layerScrollDirs.remove(i);
                        layerScrollOffsets.remove(i);
                        if (selectedLayer >= layerDesigns.size()) selectedLayer = layerDesigns.size() - 1;
                        editingColorIdx = 0;
                        loadEditRGB();
                        Minecraft.getInstance().schedule(this::rebuildWidgets);
                    } else if (i != selectedLayer) {
                        selectedLayer = i;
                        editingColorIdx = 0;
                        loadEditRGB();
                        Minecraft.getInstance().schedule(this::rebuildWidgets);
                    }
                    return true;
                }
            }
            if (layerDesigns.size() < MAX_LAYERS) {
                int plusX = px + 100 + layerDesigns.size() * 22;
                if (mx >= plusX && mx < plusX + 20) {
                    layerDesigns.add(layerDesigns.get(selectedLayer));
                    List<Integer> lc = new ArrayList<>();
                    lc.add(DEFAULT_COLOR);
                    layerColors.add(lc);
                    layerSpeeds.add(layerSpeeds.get(selectedLayer));
                    layerInterpolates.add(layerInterpolates.get(selectedLayer));
                    layerScales.add(layerScales.get(selectedLayer));
                    layerSimultaneous.add(layerSimultaneous.get(selectedLayer));
                    layerScrollDirs.add(layerScrollDirs.get(selectedLayer));
                    layerScrollOffsets.add(layerScrollOffsets.get(selectedLayer));
                    selectedLayer = layerDesigns.size() - 1;
                    editingColorIdx = 0;
                    loadEditRGB();
                    Minecraft.getInstance().schedule(this::rebuildWidgets);
                    return true;
                }
            }
        }

        if (my >= py + SWATCH_Y && my < py + SWATCH_Y + SWATCH_SIZE) {
            List<Integer> colors = currentColors();
            for (int i = 0; i < colors.size(); i++) {
                int sx = px + SWATCH_X + i * SWATCH_PITCH;
                if (mx >= sx && mx < sx + SWATCH_SIZE) {
                    editingGlowColor = false;
                    editingColorIdx = i;
                    loadEditRGB();
                    syncChannelBoxes();
                    syncHexFromRGB();
                    return true;
                }
            }
        }

        if (!glowOverrideColors.isEmpty() && my >= py + GLOW_SWATCH_Y && my < py + GLOW_SWATCH_Y + SWATCH_SIZE) {
            for (int i = 0; i < glowOverrideColors.size(); i++) {
                int sx = px + SWATCH_X + i * SWATCH_PITCH;
                if (mx >= sx && mx < sx + SWATCH_SIZE) {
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

        return super.mouseClicked(event, doubleClick);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        Picker<?> picker = openPicker();
        return picker != null ? picker.keyPressed(event) : super.keyPressed(event);
    }

    @Override
    public boolean charTyped(CharacterEvent event) {
        Picker<?> picker = openPicker();
        return picker != null ? picker.charTyped(event) : super.charTyped(event);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dragX, double dragY) {
        Picker<?> picker = openPicker();
        if (picker != null && picker.mouseDragged(event.y())) return true;
        return super.mouseDragged(event, dragX, dragY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        designPicker.dragging = importPicker.dragging = itemPicker.dragging = false;
        return super.mouseReleased(event);
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double scrollX, double delta) {
        Picker<?> picker = openPicker();
        if (picker != null && picker.mouseScrolled(mx, my, delta)) return true;
        return super.mouseScrolled(mx, my, scrollX, delta);
    }

    @Override
    public boolean isPauseScreen() { return false; }
}
