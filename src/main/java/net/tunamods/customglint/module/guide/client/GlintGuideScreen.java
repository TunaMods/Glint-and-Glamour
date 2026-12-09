package net.tunamods.customglint.module.guide.client;

import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.advancements.AdvancementType;
import net.minecraft.advancements.DisplayInfo;
import com.mojang.logging.LogUtils;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.client.gui.screens.advancements.AdvancementWidgetType;
import net.minecraft.client.multiplayer.ClientAdvancements;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Util;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.RenderShape;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.blueprint.FoundTreasures;
import net.tunamods.customglint.module.guide.client.GuideBook.AdvancementRow;
import net.tunamods.customglint.module.guide.client.GuideBook.AdvancementsPage;
import net.tunamods.customglint.module.guide.client.GuideBook.CollectionPage;
import net.tunamods.customglint.module.network.GlintStoredSyncPacket;
import net.tunamods.customglint.module.client.ClientInput;
import net.tunamods.customglint.module.guide.client.GuideBook.BlockPage;
import net.tunamods.customglint.module.guide.client.GuideBook.Book;
import net.tunamods.customglint.module.guide.client.GuideBook.Category;
import net.tunamods.customglint.module.guide.client.GuideBook.CraftingPage;
import net.tunamods.customglint.module.guide.client.GuideBook.EntityPage;
import net.tunamods.customglint.module.guide.client.GuideBook.Entry;
import net.tunamods.customglint.module.guide.client.GuideBook.ImagePage;
import net.tunamods.customglint.module.guide.client.GuideBook.Page;
import net.tunamods.customglint.module.guide.client.GuideBook.SmeltingPage;
import net.tunamods.customglint.module.guide.client.GuideBook.SmithingPage;
import net.tunamods.customglint.module.guide.client.GuideBook.SpotlightPage;
import org.joml.Matrix3x2fStack;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import com.mojang.blaze3d.platform.InputConstants;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;

/**
 * The Glint Guide: a two-page book with a contents page, categories, entries and illustrated pages, scaled up to
 * fill the window. Everything is laid out in book units (the spread is 272x180) and drawn under one scale.
 */
public class GlintGuideScreen extends Screen {
    private static final Logger LOGGER = LogUtils.getLogger();
    // Drawn at twice the detail of the book units, so the book stays sharp when it is scaled up.
    private static final Identifier TEX = CustomGlint.res("textures/gui/glint_guide.png");
    private static final int TEX_W = 1024, TEX_H = 512;
    private static final int BOOK_W = 272, BOOK_H = 180;
    private static final int LEFT_X = 14, RIGHT_X = 142, PAGE_Y = 12, PAGE_W = 116;
    // Content stops here; the footer with arrows, page numbers and dots sits below it.
    private static final int PAGE_BOTTOM = 156, FOOTER_Y = 162;
    // Seven rows fill a page under its header exactly: 18 + 7 * 18 = PAGE_BOTTOM - PAGE_Y.
    private static final int LINE_H = 9, HEADER_H = 18, ROW_H = 18, ROW_GAP = 0, ROWS_PER_PAGE = 7;
    // Tabs stick out above the top edge, so the book needs this much room above it.
    private static final int TAB_H = 14, TAB_RISE = 11;
    private static final float MAX_SCALE = 3.0f;
    // Text shrinks in these steps to fit its page, down to half size.
    private static final float TEXT_STEP = 0.05f, MIN_TEXT_SCALE = 0.5f;
    // ARGB: 26.x text drawing takes the alpha byte as given, so every color carries an opaque one.
    private static final int INK = 0xFF3B2A1A, HEADER = 0xFF5A2E8C, FAINT = 0xFF8C7550, TAB_TEXT = 0xFFF6E7C1;
    // A block page's block, in book units along an edge, and the mob tilt, both as the 1.20.1 book had them.
    private static final float BLOCK_SIZE = 36.0f, MOB_TILT = -12.0f;
    // Client-only entity ids, far below anything a server hands out and clear of the profiler's.
    private static final int FAKE_ID_BASE = -7_400_000;

    private sealed interface View permits Landing, CategoryView, EntryView {}
    private record Landing(int spread) implements View {}
    private record CategoryView(Category category, int spread) implements View {}
    private record EntryView(Entry entry, int spread) implements View {}

    // One page as drawn, built by slicesOf. page is null on a page of text that ran over.
    private record Slice(@Nullable Page page, @Nullable String header, Fit text) {}
    private record Fit(float scale, List<FormattedCharSequence> lines) {}

    @Nullable private final Book book;
    private final Deque<View> history = new ArrayDeque<>();
    private final Map<Entry, List<Slice>> slices = new IdentityHashMap<>();
    private record FitKey(String text, int maxHeight) {}
    private final Map<FitKey, Fit> fits = new HashMap<>();
    private final Map<EntityPage, LivingEntity> entities = new IdentityHashMap<>();
    private final Set<EntityPage> notLiving = Collections.newSetFromMap(new IdentityHashMap<>());
    private View view = new Landing(0);
    private float scale = 1.0f, bookX, bookY;
    // Advances only while shift is up, so a reader can hold shift to stop a cycling slot.
    private int cycleTicks;
    @Nullable private ItemStack hovered;
    @Nullable private Component hoveredLabel;

    private static final Component SHAPELESS = Component.translatable("screen.customglint.guide.shapeless");
    private static final Component PREV = Component.translatable("screen.customglint.guide.prev");
    private static final Component NEXT = Component.translatable("screen.customglint.guide.next");
    private static final Component PREV_PAGE = Component.translatable("screen.customglint.guide.prev_page");
    private static final Component NEXT_PAGE = Component.translatable("screen.customglint.guide.next_page");
    private static final Component CONTENTS = Component.translatable("screen.customglint.guide.contents");
    private static final Component ENTRIES = Component.translatable("screen.customglint.guide.entries");
    private static final Component UNREADABLE = Component.translatable("screen.customglint.guide.unreadable");

    public GlintGuideScreen() {
        super(Component.translatable("item.customglint.glint_guide"));
        this.book = GuideBook.load();
    }

    @Override
    protected void init() {
        // As large as the window allows, never below 1, in whole screen pixels to the book unit and with its corner
        // on a whole screen pixel. 26.x blits an icon from the GUI item atlas, a texel to a screen pixel at scale 1,
        // so an icon whose edge falls mid-pixel samples the atlas on the line between its slot and the next one. At
        // 2560x1494 and GUI scale 4 the old centring put the book half a pixel down (bookY 39.125): a row of the
        // neighbouring slot's icon showed under each icon, glint and all, and a glowing trim's outline shimmered,
        // its tint moving it to a new slot every frame. 1.20.1 and 1.21.1 draw icons as geometry and centre freely.
        float pixel = minecraft.getWindow().getGuiScale();
        float fit = Math.min((width - 16) / (float) BOOK_W, (height - 16 - TAB_RISE) / (float) BOOK_H);
        scale = Math.max(1.0f, Math.min(MAX_SCALE, (float) Math.floor(fit * pixel) / pixel));
        bookX = Math.round((width - BOOK_W * scale) / 2 * pixel) / pixel;
        bookY = Math.round((height - BOOK_H * scale + TAB_RISE * scale) / 2 * pixel) / pixel;
        slices.clear();
        fits.clear();
        rowTexts.clear();
    }

    // Sequential glints read the level's game time, which stops while a pausing screen is open.
    @Override
    public boolean isPauseScreen() { return false; }

    @Override
    public void tick() {
        if (!ClientInput.hasShiftDown()) cycleTicks++;
    }

    @Override
    public void removed() {
        entities.clear();
    }

    //region Drawing
    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        int mx = localX(mouseX), my = localY(mouseY);
        hovered = null;
        hoveredLabel = null;
        Matrix3x2fStack pose = g.pose();
        pose.pushMatrix();
        pose.translate(bookX, bookY);
        pose.scale(scale, scale);
        drawTabs(g, mx, my);
        sprite(g, 0, 0, BOOK_W, BOOK_H, 0, 0);
        if (book == null) {
            fitText(g, UNREADABLE.getString(), LEFT_X, PAGE_Y, PAGE_BOTTOM - PAGE_Y);
        } else if (view instanceof Landing l) {
            drawLanding(g, l, mx, my);
        } else if (view instanceof CategoryView c) {
            drawCategory(g, c, mx, my);
        } else if (view instanceof EntryView e) {
            drawEntry(g, e, mx, my);
        }
        drawFooter(g, mx, my);
        pose.popMatrix();
        super.extractRenderState(g, mouseX, mouseY, partialTick);
        if (hovered != null && !hovered.isEmpty()) g.setTooltipForNextFrame(font, hovered, mouseX, mouseY);
        else if (hoveredLabel != null) g.setTooltipForNextFrame(font, hoveredLabel, mouseX, mouseY);
    }

    private int localX(double mouseX) { return (int) Math.floor((mouseX - bookX) / scale); }
    private int localY(double mouseY) { return (int) Math.floor((mouseY - bookY) / scale); }

    // Book units to screen units, for the picture-in-picture draws, which ignore the pose.
    private int screenX(float x) { return Math.round(bookX + x * scale); }
    private int screenY(float y) { return Math.round(bookY + y * scale); }

    private void drawLanding(GuiGraphicsExtractor g, Landing l, int mx, int my) {
        if (l.spread() == 0) {
            Component title = Component.literal(book.title()).withStyle(s -> s.withBold(true));
            float s = Math.min(1.6f, PAGE_W / (float) font.width(title));
            Matrix3x2fStack pose = g.pose();
            pose.pushMatrix();
            pose.translate(LEFT_X + PAGE_W / 2f, PAGE_Y + 4);
            pose.scale(s, s);
            g.text(font, title, -font.width(title) / 2, 0, HEADER, false);
            pose.popMatrix();
            centered(g, Component.literal(book.subtitle()), LEFT_X, PAGE_Y + 22, FAINT);
            divider(g, LEFT_X, PAGE_Y + 34);
            fitText(g, book.intro(), LEFT_X, PAGE_Y + 42, PAGE_BOTTOM - PAGE_Y - 42);
        }
        listRows(g, CONTENTS.getString(), book.categories().size(), l.spread(),
                i -> book.categories().get(i).icon(), i -> book.categories().get(i).name(), mx, my);
    }

    private void drawCategory(GuiGraphicsExtractor g, CategoryView c, int mx, int my) {
        if (c.spread() == 0) {
            header(g, c.category().name(), LEFT_X, PAGE_Y);
            fitText(g, c.category().description(), LEFT_X, PAGE_Y + HEADER_H, PAGE_BOTTOM - PAGE_Y - HEADER_H);
        }
        List<Entry> entries = c.category().entries();
        listRows(g, ENTRIES.getString(), entries.size(), c.spread(), i -> entries.get(i).icon(), i -> entries.get(i).name(),
                mx, my);
    }

    private void drawEntry(GuiGraphicsExtractor g, EntryView e, int mx, int my) {
        List<Slice> pages = slicesOf(e.entry());
        for (int side = 0; side < 2; side++) {
            int i = e.spread() * 2 + side;
            if (i >= pages.size()) break;
            int x = side == 0 ? LEFT_X : RIGHT_X;
            Slice slice = pages.get(i);
            int y = PAGE_Y;
            if (slice.header() != null) {
                header(g, slice.header(), x, y);
                y += HEADER_H;
            }
            if (slice.page() != null) y = drawPicture(g, slice.page(), x, y, mx, my);
            drawLines(g, slice.text(), x, y, slice.text().lines().size());
            String number = String.valueOf(i + 1);
            g.text(font, number, x + (PAGE_W - font.width(number)) / 2, FOOTER_Y + 1, FAINT, false);
        }
    }

    // Draws the page's picture and returns where its text starts.
    private int drawPicture(GuiGraphicsExtractor g, Page page, int x, int y, int mx, int my) {
        if (page instanceof SpotlightPage p) {
            frame(g, x + PAGE_W / 2 - 22, y, 44, 44);
            bigStack(g, cycle(p.items()), x + PAGE_W / 2 - 16, y + 6, mx, my);
        } else if (page instanceof CraftingPage p) {
            int gx = x + 4, gy = y + 2;
            for (int i = 0; i < 9; i++) slot(g, p.grid().get(i), gx + (i % 3) * 18, gy + (i / 3) * 18, mx, my);
            sprite(g, gx + 58, gy + 19, 23, 15, 96, 368);
            bigSlot(g, p.result(), gx + 84, gy + 14, mx, my);
            if (p.shapeless()) {
                sprite(g, gx + 92, gy + 44, 9, 9, 176, 368);
                if (in(mx, my, gx + 92, gy + 44, 9, 9)) hoveredLabel = SHAPELESS;
            }
        } else if (page instanceof SmithingPage p) {
            int gx = x + 2, gy = y + 10;
            slot(g, p.template(), gx, gy, mx, my);
            slot(g, p.base(), gx + 20, gy, mx, my);
            slot(g, p.addition(), gx + 40, gy, mx, my);
            sprite(g, gx + 62, gy + 1, 23, 15, 96, 368);
            bigSlot(g, p.result(), gx + 86, gy - 4, mx, my);
        } else if (page instanceof SmeltingPage p) {
            int gx = x + 18, gy = y + 4;
            slot(g, p.input(), gx, gy, mx, my);
            sprite(g, gx + 2, gy + 21, 14, 14, 144, 368);
            sprite(g, gx + 26, gy + 10, 23, 15, 96, 368);
            bigSlot(g, p.result(), gx + 54, gy + 5, mx, my);
        } else if (page instanceof BlockPage p) {
            frame(g, x, y, PAGE_W, 64);
            block(g, p, x + 2, y + 2, PAGE_W - 4, 60);
        } else if (page instanceof EntityPage p) {
            frame(g, x, y, PAGE_W, 64);
            LivingEntity entity = entity(p);
            if (entity != null) entity(g, entity, x + 2, y + 2, PAGE_W - 4, 60);
        } else if (page instanceof ImagePage p) {
            int w = imageWidth(p);
            g.blit(RenderPipelines.GUI_TEXTURED, p.image(), x + (PAGE_W - w) / 2, y, 0, 0, w, imageHeight(p),
                    p.width(), p.height(), p.width(), p.height());
        } else if (page instanceof AdvancementsPage p) {
            int ry = y;
            for (AdvancementRow row : p.rows()) {
                advancement(g, row, x, ry);
                ry += rowText(row).height();
            }
        } else if (page instanceof CollectionPage p) {
            collection(g, p, x, y, mx, my);
        }
        return y + pictureHeight(page);
    }

    //region Collection and advancement pages
    private static final int COLLECTION_COLS = 6, COLLECTION_CELL = 19, COLLECTION_COUNT_H = 16;
    // The translucent veil laid over a trim not found yet, so it reads as a faint shape on the page.
    private static final int GHOST_VEIL_U = 432, GHOST_VEIL_V = 368;
    // the frame's size in book units, where the text starts beside it, and the space under each row
    private static final int ADVANCEMENT_FRAME = 22, ADVANCEMENT_TEXT_X = 26, ADVANCEMENT_GAP = 3;
    private static final float TITLE_SCALE = 0.85f, DESCRIPTION_SCALE = 0.7f;
    // ClientAdvancements keeps each advancement's progress private, with no getter, and the one way vanilla hands it
    // out is setListener, which would unhook the advancement screen. Null if a later version renames it.
    @Nullable private static final Field ADVANCEMENT_PROGRESS = progressField();

    // A row's title and description wrapped to the space beside the frame, and the row's height: the taller of the
    // frame and the text, plus a gap. Worked out once per row, as the text fits are.
    private record RowText(List<FormattedCharSequence> title, List<FormattedCharSequence> description, int height) {}
    private final Map<AdvancementRow, RowText> rowTexts = new IdentityHashMap<>();
    // DisplayInfo.getIcon builds a new stack on every call.
    private final Map<AdvancementHolder, ItemStack> advancementIcons = new IdentityHashMap<>();

    // What the player has of a collection: the treasure trims they've found, or the designs in their Glint Table
    // collection (synced when they join and whenever it grows).
    private static Set<String> owned(GuideBook.Collection collection) {
        return collection == GuideBook.Collection.TREASURES ? FoundTreasures.clientFound() : GlintStoredSyncPacket.CLIENT_STORED;
    }

    private void collection(GuiGraphicsExtractor g, CollectionPage p, int x, int y, int mx, int my) {
        Set<String> found = owned(p.collection());
        int gx = x + (PAGE_W - COLLECTION_COLS * COLLECTION_CELL) / 2;
        for (int i = 0; i < p.cells().size(); i++) {
            GuideBook.CollectionCell t = p.cells().get(i);
            int cx = gx + (i % COLLECTION_COLS) * COLLECTION_CELL, cy = y + 2 + (i / COLLECTION_COLS) * COLLECTION_CELL;
            sprite(g, cx, cy, 18, 18, 0, 368);
            if (found.contains(t.key())) {
                stack(g, t.found(), cx + 1, cy + 1, mx, my);
                continue;
            }
            g.item(t.ghost(), cx + 1, cy + 1);
            g.nextStratum(); // the veil goes over the item
            sprite(g, cx + 1, cy + 1, 16, 16, GHOST_VEIL_U, GHOST_VEIL_V);
            if (in(mx, my, cx + 1, cy + 1, 16, 16)) {
                hoveredLabel = Component.translatable("screen.customglint.guide.treasure_unfound", t.found().getHoverName());
            }
        }
        int have = 0;
        for (GuideBook.CollectionCell c : p.all()) if (found.contains(c.key())) have++;
        String count = p.collection() == GuideBook.Collection.TREASURES
                ? "screen.customglint.guide.treasures_found" : "screen.customglint.guide.designs_collected";
        centered(g, Component.translatable(count, have, p.all().size()), x, y + 4 + gridRows(p) * COLLECTION_CELL, FAINT);
    }

    private static int gridRows(CollectionPage p) {
        return (p.cells().size() + COLLECTION_COLS - 1) / COLLECTION_COLS;
    }

    // The advancement screen's own frame, gold once it is done, then its title and description beside it, each
    // wrapped to as many lines as it takes, the pair centred on the row. The server's copy wins over the page's
    // stand-ins as soon as it has sent one.
    private void advancement(GuiGraphicsExtractor g, AdvancementRow row, int x, int y) {
        ClientPacketListener connection = Minecraft.getInstance().getConnection();
        AdvancementHolder adv = advancementOf(row);
        DisplayInfo display = adv == null ? null : adv.value().display().orElse(null);
        AdvancementType frame = display != null ? display.type() : row.frame();
        boolean done = adv != null && connection != null && isDone(connection.getAdvancements(), adv);
        RowText text = rowText(row);
        int frameY = y + (text.height() - ADVANCEMENT_FRAME) / 2;
        g.blitSprite(RenderPipelines.GUI_TEXTURED,
                (done ? AdvancementWidgetType.OBTAINED : AdvancementWidgetType.UNOBTAINED).frameSprite(frame),
                x, frameY, ADVANCEMENT_FRAME, ADVANCEMENT_FRAME);
        // the advancement's own icon, as its tab shows it; the page's is only for one the server hasn't sent yet
        ItemStack icon = display != null ? advancementIcons.computeIfAbsent(adv, a -> display.icon().create())
                : cycle(row.icon());
        if (!icon.isEmpty()) g.item(icon, x + 3, frameY + 3);
        float textH = text.title().size() * LINE_H * TITLE_SCALE + text.description().size() * LINE_H * DESCRIPTION_SCALE;
        float ty = y + (text.height() - textH) / 2;
        ty = lines(g, text.title(), x + ADVANCEMENT_TEXT_X, ty, TITLE_SCALE, done ? HEADER : INK);
        lines(g, text.description(), x + ADVANCEMENT_TEXT_X, ty, DESCRIPTION_SCALE, FAINT);
    }

    // The result is where the next line would start.
    private float lines(GuiGraphicsExtractor g, List<FormattedCharSequence> lines, int x, float y, float textScale, int color) {
        Matrix3x2fStack pose = g.pose();
        pose.pushMatrix();
        pose.translate(x, y);
        pose.scale(textScale, textScale);
        for (int i = 0; i < lines.size(); i++) g.text(font, lines.get(i), 0, i * LINE_H, color, false);
        pose.popMatrix();
        return y + lines.size() * LINE_H * textScale;
    }

    @Nullable
    private static AdvancementHolder advancementOf(AdvancementRow row) {
        ClientPacketListener connection = Minecraft.getInstance().getConnection();
        return connection == null ? null : connection.getAdvancements().get(row.id());
    }

    private RowText rowText(AdvancementRow row) {
        return rowTexts.computeIfAbsent(row, r -> {
            AdvancementHolder adv = advancementOf(r);
            DisplayInfo display = adv == null ? null : adv.value().display().orElse(null);
            String key = "advancement." + r.id().getNamespace() + "." + r.id().getPath();
            Component title = display != null ? display.title() : Component.translatable(key + ".title");
            Component description = display != null ? display.description() : Component.translatable(key + ".description");
            int width = PAGE_W - ADVANCEMENT_TEXT_X;
            List<FormattedCharSequence> t = font.split(title, (int) (width / TITLE_SCALE));
            List<FormattedCharSequence> d = font.split(description, (int) (width / DESCRIPTION_SCALE));
            float textH = t.size() * LINE_H * TITLE_SCALE + d.size() * LINE_H * DESCRIPTION_SCALE;
            return new RowText(t, d, Math.max(ADVANCEMENT_FRAME, (int) Math.ceil(textH)) + ADVANCEMENT_GAP);
        });
    }

    private int rowsHeight(List<AdvancementRow> rows) {
        int h = 0;
        for (AdvancementRow row : rows) h += rowText(row).height();
        return h;
    }

    @Nullable
    private static Field progressField() {
        try {
            Field f = ClientAdvancements.class.getDeclaredField("progress");
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static boolean isDone(ClientAdvancements advancements, AdvancementHolder adv) {
        if (ADVANCEMENT_PROGRESS == null) return false;
        try {
            return ((Map<?, ?>) ADVANCEMENT_PROGRESS.get(advancements)).get(adv) instanceof AdvancementProgress p
                    && p.isDone();
        } catch (IllegalAccessException e) {
            return false;
        }
    }
    //endregion

    // A list on the right page, continuing over both pages of later spreads, one icon and name per row.
    private void listRows(GuiGraphicsExtractor g, String heading, int count, int spread, IntFunction<List<ItemStack>> icon,
                          IntFunction<String> name, int mx, int my) {
        for (int side = 0; side < 2; side++) {
            int pageIndex = spread * 2 + side - 1;
            if (pageIndex < 0) continue;
            int x = side == 0 ? LEFT_X : RIGHT_X, y = PAGE_Y + HEADER_H;
            if (pageIndex == 0) header(g, heading, x, PAGE_Y);
            int first = pageIndex * ROWS_PER_PAGE;
            for (int r = 0; r < ROWS_PER_PAGE && first + r < count; r++) {
                int i = first + r, ry = y + r * (ROW_H + ROW_GAP);
                boolean over = in(mx, my, x, ry, PAGE_W, ROW_H);
                if (over) sprite(g, x - 2, ry - 1, PAGE_W + 2, 20, 0, 448);
                List<ItemStack> stacks = icon.apply(i);
                if (!stacks.isEmpty()) g.item(cycle(stacks), x, ry + 1);
                fitLine(g, Component.literal(name.apply(i)), x + 20, ry + 5, PAGE_W - 22, over ? HEADER : INK);
            }
        }
    }

    // Back and Contents tabs, sticking out above the top edge.
    private void drawTabs(GuiGraphicsExtractor g, int mx, int my) {
        if (history.isEmpty()) return;
        int x = 12;
        x = tab(g, backLabel(), x, mx, my) + 4;
        if (history.size() > 1) tab(g, CONTENTS.getString(), x, mx, my);
    }

    private String backLabel() {
        return "« " + viewName(history.peek());
    }

    private int tabWidth(String label) {
        return font.width(label) + 12;
    }

    private int tab(GuiGraphicsExtractor g, String label, int x, int mx, int my) {
        int w = tabWidth(label), y = -TAB_RISE;
        int v = in(mx, my, x, y, w, TAB_H) ? 400 : 368;
        // Three-sliced: 4-unit caps, the middle stretched to the label.
        sprite(g, x, y, 4, TAB_H, 336, v);
        g.blit(RenderPipelines.GUI_TEXTURED, TEX, x + 4, y, 344, v, w - 8, TAB_H, 32, 28, TEX_W, TEX_H);
        sprite(g, x + w - 4, y, 4, TAB_H, 376, v);
        g.text(font, label, x + 6, y + 3, TAB_TEXT, false);
        return x + w;
    }

    private void drawFooter(GuiGraphicsExtractor g, int mx, int my) {
        int spreads = spreads();
        if (spreads <= 1) return;
        boolean prev = hasPrev(), next = hasNext();
        arrow(g, 16, FOOTER_Y, 288, prev, mx, my);
        g.text(font, PREV, 36, FOOTER_Y + 1, prev ? INK : FAINT, false);
        int nextX = BOOK_W - 16 - 18;
        arrow(g, nextX, FOOTER_Y, 248, next, mx, my);
        g.text(font, NEXT, nextX - 2 - font.width(NEXT), FOOTER_Y + 1, next ? INK : FAINT, false);
        if (prev && in(mx, my, 16, FOOTER_Y, 18, 10)) hoveredLabel = PREV_PAGE;
        if (next && in(mx, my, nextX, FOOTER_Y, 18, 10)) hoveredLabel = NEXT_PAGE;
        // One dot per spread while they fit beside the spine; past that, a count.
        int spread = spread();
        if (spreads <= 10) {
            int w = spreads * 6 - 2, x0 = BOOK_W / 2 - w / 2;
            for (int i = 0; i < spreads; i++) sprite(g, x0 + i * 6, FOOTER_Y + 3, 4, 4, i == spread ? 408 : 400, 368);
        } else {
            String count = (spread + 1) + " / " + spreads;
            g.text(font, count, BOOK_W / 2 - font.width(count) / 2, FOOTER_Y + 1, FAINT, false);
        }
    }

    private void arrow(GuiGraphicsExtractor g, int x, int y, int u, boolean enabled, int mx, int my) {
        int v = !enabled ? 416 : in(mx, my, x, y, 18, 10) ? 392 : 368;
        sprite(g, x, y, 18, 10, u, v);
    }
    //endregion

    //region Page parts
    private void header(GuiGraphicsExtractor g, String title, int x, int y) {
        Component c = Component.literal(title).withStyle(s -> s.withBold(true));
        float s = Math.min(1.0f, PAGE_W / (float) font.width(c));
        Matrix3x2fStack pose = g.pose();
        pose.pushMatrix();
        pose.translate(x + PAGE_W / 2f, y + (1 - s) * 4);
        pose.scale(s, s);
        g.text(font, c, -font.width(c) / 2, 0, HEADER, false);
        pose.popMatrix();
        divider(g, x, y + 11);
    }

    private void divider(GuiGraphicsExtractor g, int x, int y) {
        sprite(g, x, y - 2, PAGE_W, 5, 0, 432);
    }

    private void centered(GuiGraphicsExtractor g, Component c, int x, int y, int color) {
        g.text(font, c, x + (PAGE_W - font.width(c)) / 2, y, color, false);
    }

    // One line squeezed to fit maxWidth, down to three quarters size, then cut short.
    private void fitLine(GuiGraphicsExtractor g, Component c, int x, int y, int maxWidth, int color) {
        int w = font.width(c);
        float s = Math.max(0.75f, Math.min(1.0f, maxWidth / (float) w));
        String text = c.getString();
        if (w * s > maxWidth) text = font.plainSubstrByWidth(text, (int) (maxWidth / s) - font.width("...")) + "...";
        Matrix3x2fStack pose = g.pose();
        pose.pushMatrix();
        pose.translate(x, y + (1 - s) * 4);
        pose.scale(s, s);
        g.text(font, text, 0, 0, color, false);
        pose.popMatrix();
    }

    // Text on a page with no room to run over (the contents page, a chapter's description): sized to fit maxHeight,
    // and past the smallest size, cut.
    private void fitText(GuiGraphicsExtractor g, String text, int x, int y, int maxHeight) {
        if (text.isEmpty()) return;
        // Wrapped once per size, not per frame: finding the size can mean a dozen font.split passes.
        Fit fit = fits.computeIfAbsent(new FitKey(text, maxHeight), k -> fit(k.text(), k.maxHeight()));
        drawLines(g, fit, x, y, (int) (maxHeight / (LINE_H * fit.scale())));
    }

    private void drawLines(GuiGraphicsExtractor g, Fit fit, int x, int y, int maxLines) {
        Matrix3x2fStack pose = g.pose();
        pose.pushMatrix();
        pose.translate(x, y);
        pose.scale(fit.scale(), fit.scale());
        List<FormattedCharSequence> lines = fit.lines();
        for (int i = 0; i < lines.size() && i < maxLines; i++) g.text(font, lines.get(i), 0, i * LINE_H, INK, false);
        pose.popMatrix();
    }

    // The largest size, in TEXT_STEP steps, at which the text wrapped to the page width fits maxHeight; the
    // smallest size when none does.
    private Fit fit(String text, int maxHeight) {
        int steps = Math.round((1.0f - MIN_TEXT_SCALE) / TEXT_STEP);
        List<FormattedCharSequence> lines = List.of();
        float s = 1.0f;
        for (int i = 0; i <= steps; i++) {
            s = 1.0f - i * TEXT_STEP;
            lines = font.split(Component.literal(text), (int) (PAGE_W / s));
            if (lines.size() * LINE_H * s <= maxHeight) break;
        }
        return new Fit(s, lines);
    }

    // Nine-sliced at 4 units from the 20x20 frame sprite.
    private void frame(GuiGraphicsExtractor g, int x, int y, int w, int h) {
        int c = 4, mid = 12, u0 = 200, v0 = 368;
        int[] dx = { 0, c, w - c }, dw = { c, w - 2 * c, c }, su = { 0, c, c + mid }, sw = { c, mid, c };
        int[] dy = { 0, c, h - c }, dh = { c, h - 2 * c, c };
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 3; col++) {
                g.blit(RenderPipelines.GUI_TEXTURED, TEX, x + dx[col], y + dy[row], u0 + su[col] * 2, v0 + su[row] * 2,
                        dw[col], dh[row], sw[col] * 2, sw[row] * 2, TEX_W, TEX_H);
            }
        }
    }

    // A sprite given in book units, read from the 2x texture.
    private void sprite(GuiGraphicsExtractor g, int x, int y, int w, int h, int u, int v) {
        g.blit(RenderPipelines.GUI_TEXTURED, TEX, x, y, u, v, w, h, w * 2, h * 2, TEX_W, TEX_H);
    }

    private void slot(GuiGraphicsExtractor g, List<ItemStack> stacks, int x, int y, int mx, int my) {
        sprite(g, x, y, 18, 18, 0, 368);
        stack(g, cycle(stacks), x + 1, y + 1, mx, my);
    }

    private void bigSlot(GuiGraphicsExtractor g, List<ItemStack> stacks, int x, int y, int mx, int my) {
        sprite(g, x, y, 26, 26, 40, 368);
        stack(g, cycle(stacks), x + 5, y + 5, mx, my);
    }

    private void stack(GuiGraphicsExtractor g, ItemStack s, int x, int y, int mx, int my) {
        if (s.isEmpty()) return;
        g.item(s, x, y);
        g.itemDecorations(font, s, x, y);
        if (in(mx, my, x, y, 16, 16)) hovered = s;
    }

    // Drawn at twice size, so its glint and glow outline read clearly.
    private void bigStack(GuiGraphicsExtractor g, ItemStack s, int x, int y, int mx, int my) {
        if (s.isEmpty()) return;
        Matrix3x2fStack pose = g.pose();
        pose.pushMatrix();
        pose.translate(x, y);
        pose.scale(2.0f, 2.0f);
        g.item(s, 0, 0);
        pose.popMatrix();
        if (in(mx, my, x, y, 32, 32)) hovered = s;
    }

    private ItemStack cycle(List<ItemStack> stacks) {
        if (stacks.isEmpty()) return ItemStack.EMPTY;
        return stacks.get((cycleTicks / 20) % stacks.size());
    }

    // Turning, tilted toward the reader so its top shows (GuideBlockRenderer). The rect is in book units.
    private void block(GuiGraphicsExtractor g, BlockPage p, int x, int y, int w, int h) {
        if (p.block().getRenderShape() != RenderShape.MODEL) return;
        float spin = (Util.getMillis() % 10_000L) / 10_000f * 360f;
        g.submitPictureInPictureRenderState(new GuideBlockRenderState(p.block(), spin,
                screenX(x), screenY(y), screenX(x + w), screenY(y + h), BLOCK_SIZE * scale, g.peekScissorStack()));
    }

    @Nullable
    private LivingEntity entity(EntityPage p) {
        LivingEntity cached = entities.get(p);
        if (cached != null || notLiving.contains(p) || Minecraft.getInstance().level == null) return cached;
        Entity e = p.entity().create(Minecraft.getInstance().level, EntitySpawnReason.LOAD);
        if (!(e instanceof LivingEntity living)) {
            notLiving.add(p); // or the page would make a new entity every frame
            return null;
        }
        // 26.3 gives an entity no id until a level takes it, and extracting its render state reads the id.
        living.setId(FAKE_ID_BASE - entities.size());
        if (p.glint() != null) {
            try {
                CustomGlint.writeEntity(living, p.glint());
            } catch (RuntimeException ex) {
                LOGGER.warn("Could not put the glint on the Glint Guide's {}: {}", p.entity(), ex.toString());
            }
        }
        p.equipment().forEach((slot, stack) -> living.setItemSlot(slot, stack.copy()));
        entities.put(p, living);
        return living;
    }

    // Turning slowly inside the frame, as large as fits and centred in it. The rect is in book units.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void entity(GuiGraphicsExtractor g, LivingEntity e, int x, int y, int w, int h) {
        float spin = (Util.getMillis() % 12_000L) / 12_000f * 360f;
        EntityRenderer renderer = Minecraft.getInstance().getEntityRenderDispatcher().getRenderer(e);
        EntityRenderState state = renderer.createRenderState(e, 1.0f);
        state.shadowPieces.clear();
        state.outlineColor = 0;
        if (state instanceof LivingEntityRenderState living) {
            living.bodyRot = spin;
            living.yRot = 0.0f;
            living.xRot = 0.0f;
        }
        Bounds b = bounds.computeIfAbsent(e, GlintGuideScreen::measure);
        // The camera tilt shows the top, so a point at height v and depth d lands at v*cos + d*sin, and turning
        // sweeps d through the whole reach. Width is the reach either side whatever the turn.
        float tilt = (float) Math.toRadians(-MOB_TILT), cos = (float) Math.cos(tilt), sin = (float) Math.sin(tilt);
        float top = b.maxY() * cos + b.reach() * sin, bottom = b.minY() * cos - b.reach() * sin;
        float size = Math.min((w - 2 * MOB_PAD) / Math.max(2 * b.reach(), 0.01f),
                (h - 2 * MOB_PAD) / Math.max(top - bottom, 0.01f)) * scale;
        Quaternionf camera = new Quaternionf().rotateX((float) Math.toRadians(MOB_TILT));
        Quaternionf rotation = new Quaternionf().rotateZ((float) Math.PI).mul(camera);
        g.entity(state, size, new Vector3f(0.0f, (top + bottom) / 2.0f, 0.0f), rotation, camera,
                screenX(x), screenY(y), screenX(x + w), screenY(y + h));
    }

    private static final int MOB_PAD = 4; // book units between the mob and the frame's edge
    private static final int MEASURE_ID = FAKE_ID_BASE + 1;

    // A mob's drawn extent, in blocks from its feet: how far any part reaches from the turning axis, and the lowest
    // and highest points. Taken from the model, not the hitbox, which wings, tails, heads and wool all overhang.
    private record Bounds(float reach, float minY, float maxY) {}
    private final Map<LivingEntity, Bounds> bounds = new IdentityHashMap<>();

    // Submits a copy of the mob once into a collector that draws nothing and reads off where each model's cubes
    // went. A guide mob holds still (no walk, its tick count never moves), so this pose is every frame's. The
    // copy wears the same things with their glints taken off, so the submit queues no glint or glow of ours;
    // a piece that still has one (a glint the item's type carries) is left off it. Hidden model parts count
    // too, which can only make the mob a little smaller than it could be. Falls back to the hitbox.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Bounds measure(LivingEntity shown) {
        Bounds hitbox = new Bounds(shown.getBbWidth() / 2 * (float) Math.sqrt(2), 0.0f, shown.getBbHeight());
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return hitbox;
        try {
            if (!(shown.getType().create(mc.level, EntitySpawnReason.LOAD) instanceof LivingEntity copy)) return hitbox;
            copy.setId(MEASURE_ID);
            for (EquipmentSlot slot : EquipmentSlot.values()) {
                ItemStack worn = shown.getItemBySlot(slot).copy();
                if (worn.isEmpty()) continue;
                CustomGlint.remove(worn);
                CustomGlint.removeTrim(worn);
                if (CustomGlint.readStateForRender(worn).isEmpty()) copy.setItemSlot(slot, worn);
            }
            float[] extent = { 0.0f, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY }; // reach squared, minY, maxY
            Vector3f corner = new Vector3f();
            ModelPart.Visitor cubes = (pose, path, index, cube) -> {
                for (int i = 0; i < 8; i++) {
                    pose.pose().transformPosition(((i & 1) == 0 ? cube.minX : cube.maxX) / 16.0f,
                            ((i & 2) == 0 ? cube.minY : cube.maxY) / 16.0f,
                            ((i & 4) == 0 ? cube.minZ : cube.maxZ) / 16.0f, corner);
                    extent[0] = Math.max(extent[0], corner.x * corner.x + corner.z * corner.z);
                    extent[1] = Math.min(extent[1], corner.y);
                    extent[2] = Math.max(extent[2], corner.y);
                }
            };
            SubmitNodeCollector recorder = (SubmitNodeCollector) Proxy.newProxyInstance(
                    SubmitNodeCollector.class.getClassLoader(), new Class<?>[]{ SubmitNodeCollector.class },
                    (proxy, method, args) -> {
                        if (method.getDeclaringClass() == Object.class) {
                            return switch (method.getName()) {
                                case "hashCode" -> System.identityHashCode(proxy);
                                case "equals" -> proxy == args[0];
                                default -> "guide mob measure";
                            };
                        }
                        if (args != null && args.length >= 3 && method.getName().equals("submitModel")
                                && args[0] instanceof Model model && args[2] instanceof PoseStack pose) {
                            if (args[1] != null) model.setupAnim(args[1]);
                            model.root().visit(pose, cubes);
                        } else if (args != null && args.length >= 2 && method.getName().equals("submitModelPart")
                                && args[0] instanceof ModelPart part && args[1] instanceof PoseStack pose) {
                            part.visit(pose, cubes);
                        }
                        return method.getReturnType().isInstance(proxy) ? proxy : null;
                    });
            EntityRenderDispatcher dispatcher = mc.getEntityRenderDispatcher();
            EntityRenderState state = dispatcher.getRenderer(copy).createRenderState(copy, 1.0f);
            state.shadowPieces.clear();
            dispatcher.submit(state, new CameraRenderState(), 0.0, 0.0, 0.0, new PoseStack(), recorder);
            if (extent[2] < extent[1]) return hitbox;
            return new Bounds((float) Math.sqrt(extent[0]), extent[1], extent[2]);
        } catch (Throwable t) {
            return hitbox; // a renderer that can't draw here
        }
    }
    //endregion

    //region Layout
    private int pictureHeight(Page page) {
        if (page instanceof SpotlightPage) return 50;
        if (page instanceof CraftingPage) return 60;
        if (page instanceof SmithingPage) return 36;
        if (page instanceof SmeltingPage) return 44;
        if (page instanceof BlockPage || page instanceof EntityPage) return 70;
        if (page instanceof ImagePage p) return imageHeight(p) + 6;
        if (page instanceof AdvancementsPage p) return rowsHeight(p.rows()) + 2;
        if (page instanceof CollectionPage p) return gridRows(p) * COLLECTION_CELL + COLLECTION_COUNT_H;
        return 0;
    }

    // Page width, or narrower and centred for an image that would otherwise run off a page with a header on it.
    private static final int MAX_IMAGE_H = PAGE_BOTTOM - PAGE_Y - HEADER_H - 6;
    private static final int MIN_IMAGE_H = MAX_IMAGE_H / 2;
    private final Map<ImagePage, Integer> imageHeights = new IdentityHashMap<>();

    // Leaves the page's text room at full size; otherwise addSlices shrinks the text or runs it onto a new page.
    private int imageHeight(ImagePage p) {
        return imageHeights.computeIfAbsent(p, k -> {
            int fitWidth = Math.min(MAX_IMAGE_H, Math.round(k.height() * (PAGE_W / (float) k.width())));
            if (k.text().isEmpty()) return fitWidth;
            int textH = font.split(Component.literal(k.text()), PAGE_W).size() * LINE_H;
            return Math.min(fitWidth, Math.max(MIN_IMAGE_H, MAX_IMAGE_H - textH));
        });
    }

    private int imageWidth(ImagePage p) {
        return Math.min(PAGE_W, Math.round(p.width() * (imageHeight(p) / (float) p.height())));
    }

    // An entry's pages as drawn. Each page's text shrinks to fit under its picture; text too long even at the
    // smallest size keeps that size and runs over onto extra pages, so nothing is cut.
    private List<Slice> slicesOf(Entry entry) {
        return slices.computeIfAbsent(entry, en -> {
            List<Slice> out = new ArrayList<>();
            for (int i = 0; i < en.pages().size(); i++) {
                Page page = en.pages().get(i);
                String header = page.title() != null ? page.title() : i == 0 ? en.name() : null;
                if (page instanceof AdvancementsPage p) {
                    List<AdvancementRow> rows = p.rows();
                    int from = 0;
                    do {
                        // as many rows as their wrapped heights leave room for, and always at least one
                        int room = PAGE_BOTTOM - PAGE_Y - (header != null ? HEADER_H : 0) - 2;
                        int to = from, used = 0;
                        while (to < rows.size() && (to == from || used + rowText(rows.get(to)).height() <= room)) {
                            used += rowText(rows.get(to)).height();
                            to++;
                        }
                        addSlices(out, new AdvancementsPage(p.title(), to == rows.size() ? p.text() : "",
                                rows.subList(from, to)), header);
                        header = null;
                        from = to;
                    } while (from < rows.size());
                } else if (page instanceof CollectionPage p) {
                    // whole rows of the grid, as many as fit under the header with the count below them
                    List<GuideBook.CollectionCell> cells = p.cells();
                    int from = 0;
                    do {
                        int room = PAGE_BOTTOM - PAGE_Y - (header != null ? HEADER_H : 0) - COLLECTION_COUNT_H;
                        int fit = Math.max(1, room / COLLECTION_CELL) * COLLECTION_COLS;
                        int to = Math.min(cells.size(), from + fit);
                        addSlices(out, new CollectionPage(p.title(), to == cells.size() ? p.text() : "", p.collection(),
                                cells.subList(from, to), p.all()), header);
                        header = null;
                        from = to;
                    } while (from < cells.size());
                } else {
                    addSlices(out, page, header);
                }
            }
            return out;
        });
    }

    private void addSlices(List<Slice> out, Page page, @Nullable String header) {
        int room = PAGE_BOTTOM - PAGE_Y - (header != null ? HEADER_H : 0) - pictureHeight(page);
        Fit fit = page.text().isEmpty() ? new Fit(1.0f, List.of()) : fit(page.text(), Math.max(0, room));
        List<FormattedCharSequence> lines = fit.lines();
        float lineH = LINE_H * fit.scale();
        int first = Math.min(lines.size(), Math.max(0, (int) (room / lineH)));
        out.add(new Slice(page, header, new Fit(fit.scale(), lines.subList(0, first))));
        int fullPage = (int) ((PAGE_BOTTOM - PAGE_Y) / lineH);
        for (int from = first; from < lines.size(); from += fullPage) {
            out.add(new Slice(null, null,
                    new Fit(fit.scale(), lines.subList(from, Math.min(lines.size(), from + fullPage)))));
        }
    }

    private static int listSpreads(int rows) {
        // The first spread has only its right page for rows; each later spread has two.
        int rest = rows - ROWS_PER_PAGE;
        return rest <= 0 ? 1 : 1 + (rest + 2 * ROWS_PER_PAGE - 1) / (2 * ROWS_PER_PAGE);
    }
    //endregion

    //region Navigation
    private int spreads() {
        if (book == null) return 1;
        if (view instanceof Landing) return listSpreads(book.categories().size());
        if (view instanceof CategoryView c) return listSpreads(c.category().entries().size());
        return Math.max(1, (slicesOf(((EntryView) view).entry()).size() + 1) / 2);
    }

    private int spread() {
        if (view instanceof Landing l) return l.spread();
        if (view instanceof CategoryView c) return c.spread();
        return ((EntryView) view).spread();
    }

    private View withSpread(int s) {
        if (view instanceof Landing) return new Landing(s);
        if (view instanceof CategoryView c) return new CategoryView(c.category(), s);
        return new EntryView(((EntryView) view).entry(), s);
    }

    private static String viewName(View v) {
        if (v instanceof CategoryView c) return c.category().name();
        if (v instanceof EntryView e) return e.entry().name();
        return CONTENTS.getString();
    }

    private boolean hasPrev() { return spread() > 0; }
    private boolean hasNext() { return spread() + 1 < spreads(); }

    private void turn(int by) {
        int s = spread() + by;
        if (s < 0 || s >= spreads()) return;
        view = withSpread(s);
        pageSound();
    }

    private void open(View next) {
        history.push(view);
        view = next;
        pageSound();
    }

    private void back() {
        if (history.isEmpty()) return;
        view = history.pop();
        pageSound();
    }

    private void home() {
        if (history.isEmpty()) return;
        view = history.peekLast();
        history.clear();
        pageSound();
    }

    private void pageSound() {
        Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.BOOK_PAGE_TURN, 1.0f));
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        int button = event.button();
        if (button == InputConstants.MOUSE_BUTTON_RIGHT) {
            back();
            return true;
        }
        if (button != InputConstants.MOUSE_BUTTON_LEFT || book == null) return super.mouseClicked(event, doubleClick);
        int mx = localX(event.x()), my = localY(event.y());
        if (!history.isEmpty()) {
            int backW = tabWidth(backLabel());
            if (in(mx, my, 12, -TAB_RISE, backW, TAB_H)) { back(); return true; }
            if (history.size() > 1 && in(mx, my, 12 + backW + 4, -TAB_RISE, tabWidth(CONTENTS.getString()), TAB_H)) {
                home();
                return true;
            }
        }
        if (spreads() > 1) {
            if (in(mx, my, 16, FOOTER_Y - 1, 18 + 2 + font.width(PREV) + 2, 12)) { turn(-1); return true; }
            int nextX = BOOK_W - 16 - 18;
            if (in(mx, my, nextX - 2 - font.width(NEXT), FOOTER_Y - 1, font.width(NEXT) + 2 + 18, 12)) {
                turn(1);
                return true;
            }
        }
        int row = clickedRow(mx, my);
        if (view instanceof Landing && row >= 0 && row < book.categories().size()) {
            open(new CategoryView(book.categories().get(row), 0));
            return true;
        }
        if (view instanceof CategoryView c && row >= 0 && row < c.category().entries().size()) {
            open(new EntryView(c.category().entries().get(row), 0));
            return true;
        }
        return super.mouseClicked(event, doubleClick);
    }

    // The list row under the mouse, as an index into the list, or -1. Mirrors listRows' layout.
    private int clickedRow(int mx, int my) {
        if (view instanceof EntryView) return -1;
        for (int side = 0; side < 2; side++) {
            int pageIndex = spread() * 2 + side - 1;
            if (pageIndex < 0) continue;
            int x = side == 0 ? LEFT_X : RIGHT_X;
            for (int r = 0; r < ROWS_PER_PAGE; r++) {
                if (in(mx, my, x, PAGE_Y + HEADER_H + r * (ROW_H + ROW_GAP), PAGE_W, ROW_H)) {
                    return pageIndex * ROWS_PER_PAGE + r;
                }
            }
        }
        return -1;
    }

    private static boolean in(int mx, int my, int x, int y, int w, int h) {
        return mx >= x && mx < x + w && my >= y && my < y + h;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        turn(scrollY > 0 ? -1 : 1);
        return true;
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        switch (event.key()) {
            case InputConstants.KEY_LEFT, InputConstants.KEY_PAGEUP -> { turn(-1); return true; }
            case InputConstants.KEY_RIGHT, InputConstants.KEY_PAGEDOWN -> { turn(1); return true; }
            case InputConstants.KEY_BACKSPACE -> { back(); return true; }
            case InputConstants.KEY_HOME -> { home(); return true; }
            default -> {
                if (minecraft != null && minecraft.options.keyInventory.isActiveAndMatches(InputConstants.getKey(event))) {
                    onClose();
                    return true;
                }
                return super.keyPressed(event);
            }
        }
    }
    //endregion
}
