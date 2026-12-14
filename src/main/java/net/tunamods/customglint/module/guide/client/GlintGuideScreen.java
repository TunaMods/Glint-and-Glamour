package net.tunamods.customglint.module.guide.client;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.math.Axis;
import net.minecraft.Util;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.advancements.DisplayInfo;
import net.minecraft.advancements.FrameType;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.multiplayer.ClientAdvancements;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.RenderShape;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.client.EntityGlintCache;
import net.tunamods.customglint.common.client.EntityGlintRender;
import net.tunamods.customglint.common.client.GlintClock;
import net.tunamods.customglint.common.client.GlowOutlineRenderer;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.fml.util.ObfuscationReflectionHelper;
import net.tunamods.customglint.module.guide.client.GuideBook.AdvancementRow;
import net.tunamods.customglint.module.guide.client.GuideBook.AdvancementsPage;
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
import net.tunamods.customglint.module.guide.client.GuideBook.CollectionPage;
import net.tunamods.customglint.module.network.GlintStoredSyncPacket;
import net.tunamods.customglint.module.blueprint.FoundTreasures;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.lwjgl.glfw.GLFW;

import javax.annotation.Nullable;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.ImageWriter;
import javax.imageio.metadata.IIOInvalidTreeException;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageOutputStream;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;

/**
 * The Glint Guide: a two-page book with a contents page, categories, entries and illustrated pages, scaled up to
 * fill the window. Everything is laid out in book units (the spread is 272x180) and drawn under one scale.
 */
public class GlintGuideScreen extends Screen {
    // Drawn at twice the detail of the book units, so the book stays sharp when it is scaled up.
    private static final ResourceLocation TEX = CustomGlint.res("textures/gui/glint_guide.png");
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
    private static final int INK = 0x3B2A1A, HEADER = 0x5A2E8C, FAINT = 0x8C7550, TAB_TEXT = 0xF6E7C1;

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
    private final Map<EntityPage, Integer> dressedSteps = new IdentityHashMap<>();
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

    public GlintGuideScreen() {
        super(Component.translatable("item.customglint.glint_guide"));
        this.book = GuideBook.load();
    }

    @Override
    protected void init() {
        // As large as the window allows, in quarter steps so the pixel art scales evenly, never below 1.
        float fit = Math.min((width - 16) / (float) BOOK_W, (height - 16 - TAB_RISE) / (float) BOOK_H);
        scale = Math.max(1.0f, Math.min(MAX_SCALE, (float) Math.floor(fit * 4) / 4));
        bookX = (width - BOOK_W * scale) / 2;
        bookY = (height - BOOK_H * scale + TAB_RISE * scale) / 2;
        slices.clear();
        fits.clear();
        rowTexts.clear();
    }

    // Sequential glints read the level's game time, which stops while a pausing screen is open.
    @Override
    public boolean isPauseScreen() { return false; }

    @Override
    public void tick() {
        if (!hasShiftDown()) cycleTicks++;
    }

    @Override
    public void removed() {
        for (LivingEntity e : entities.values()) EntityGlintCache.remove(e.getUUID());
        entities.clear();
        dressedSteps.clear();
        bounds.clear();
    }

    //region Drawing
    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        renderBackground(g);
        int mx = localX(mouseX), my = localY(mouseY);
        hovered = null;
        hoveredLabel = null;
        PoseStack pose = g.pose();
        pose.pushPose();
        pose.translate(bookX, bookY, 0);
        pose.scale(scale, scale, 1.0f);
        drawTabs(g, mx, my);
        sprite(g, 0, 0, BOOK_W, BOOK_H, 0, 0);
        if (book == null) {
            fitText(g, "The guide could not be read. The game log says why.", LEFT_X, PAGE_Y, PAGE_BOTTOM - PAGE_Y);
        } else if (view instanceof Landing l) {
            drawLanding(g, l, mx, my);
        } else if (view instanceof CategoryView c) {
            drawCategory(g, c, mx, my);
        } else if (view instanceof EntryView e) {
            drawEntry(g, e, mx, my);
        }
        drawFooter(g, mx, my);
        pose.popPose();
        super.render(g, mouseX, mouseY, partialTick);
        if (hovered != null && !hovered.isEmpty()) g.renderTooltip(font, hovered, mouseX, mouseY);
        else if (hoveredLabel != null) g.renderTooltip(font, hoveredLabel, mouseX, mouseY);
    }

    private int localX(double mouseX) { return (int) Math.floor((mouseX - bookX) / scale); }
    private int localY(double mouseY) { return (int) Math.floor((mouseY - bookY) / scale); }

    private void drawLanding(GuiGraphics g, Landing l, int mx, int my) {
        if (l.spread() == 0) {
            Component title = Component.literal(book.title()).withStyle(s -> s.withBold(true));
            float s = Math.min(1.6f, PAGE_W / (float) font.width(title));
            PoseStack pose = g.pose();
            pose.pushPose();
            pose.translate(LEFT_X + PAGE_W / 2f, PAGE_Y + 4, 0);
            pose.scale(s, s, 1.0f);
            g.drawString(font, title, -font.width(title) / 2, 0, HEADER, false);
            pose.popPose();
            centered(g, Component.literal(book.subtitle()), LEFT_X, PAGE_Y + 22, FAINT);
            divider(g, LEFT_X, PAGE_Y + 34);
            fitText(g, book.intro(), LEFT_X, PAGE_Y + 42, PAGE_BOTTOM - PAGE_Y - 42);
        }
        listRows(g, "Contents", book.categories().size(), l.spread(),
                i -> book.categories().get(i).icon(), i -> book.categories().get(i).name(), mx, my);
    }

    private void drawCategory(GuiGraphics g, CategoryView c, int mx, int my) {
        if (c.spread() == 0) {
            header(g, c.category().name(), LEFT_X, PAGE_Y);
            fitText(g, c.category().description(), LEFT_X, PAGE_Y + HEADER_H, PAGE_BOTTOM - PAGE_Y - HEADER_H);
        }
        List<Entry> entries = c.category().entries();
        listRows(g, "Entries", entries.size(), c.spread(), i -> entries.get(i).icon(), i -> entries.get(i).name(), mx, my);
    }

    private void drawEntry(GuiGraphics g, EntryView e, int mx, int my) {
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
            g.drawString(font, number, x + (PAGE_W - font.width(number)) / 2, FOOTER_Y + 1, FAINT, false);
        }
    }

    // The result is where the page's text starts.
    private int drawPicture(GuiGraphics g, Page page, int x, int y, int mx, int my) {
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
            block(g, p, x + PAGE_W / 2, y + 34);
        } else if (page instanceof EntityPage p) {
            frame(g, x, y, PAGE_W, 64);
            LivingEntity entity = entity(p);
            if (entity != null) entity(g, entity, x, y, PAGE_W, 64);
        } else if (page instanceof ImagePage p) {
            int w = imageWidth(p);
            g.blit(p.image(), x + (PAGE_W - w) / 2, y, w, imageHeight(p), 0, 0, p.width(), p.height(), p.width(), p.height());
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

    private static final int COLLECTION_COLS = 6, COLLECTION_CELL = 19, COLLECTION_COUNT_H = 16;
    // The translucent veil laid over a trim not found yet, so it reads as a faint shape on the page.
    private static final int GHOST_VEIL_U = 432, GHOST_VEIL_V = 368;

    // What the player has of a collection: the treasure trims they've found, or the designs in their Glint Table
    // collection (synced when they join and whenever it grows).
    private static Set<String> owned(GuideBook.Collection collection) {
        return collection == GuideBook.Collection.TREASURES ? FoundTreasures.clientFound() : GlintStoredSyncPacket.CLIENT_STORED;
    }

    private void collection(GuiGraphics g, CollectionPage p, int x, int y, int mx, int my) {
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
            g.renderItem(t.ghost(), cx + 1, cy + 1);
            // above the item, which GuiGraphics draws 150 out with its model reaching a few units either side
            PoseStack pose = g.pose();
            pose.pushPose();
            pose.translate(0, 0, 200);
            // GuiGraphics.blit doesn't turn blending on, and without it the veil draws as a solid square.
            RenderSystem.enableBlend();
            RenderSystem.defaultBlendFunc();
            sprite(g, cx + 1, cy + 1, 16, 16, GHOST_VEIL_U, GHOST_VEIL_V);
            RenderSystem.disableBlend();
            pose.popPose();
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
    private void advancement(GuiGraphics g, AdvancementRow row, int x, int y) {
        ClientPacketListener connection = Minecraft.getInstance().getConnection();
        Advancement adv = advancementOf(row);
        DisplayInfo display = adv == null ? null : adv.getDisplay();
        FrameType frame = display != null ? display.getFrame() : row.frame();
        // an export shows every advancement as not done yet, whatever the player running it has
        boolean done = !exporting && adv != null && connection != null && isDone(connection.getAdvancements(), adv);
        RowText text = rowText(row);
        int frameY = y + (text.height() - ADVANCEMENT_FRAME) / 2;
        g.blit(ADVANCEMENT_WIDGETS, x, frameY, ADVANCEMENT_FRAME, ADVANCEMENT_FRAME, frame.getTexture(),
                128 + (done ? 0 : 26), 26, 26, 256, 256);
        ItemStack icon = cycle(icons(row, display));
        if (!icon.isEmpty()) g.renderItem(icon, x + 3, frameY + 3);
        float textH = text.title().size() * LINE_H * TITLE_SCALE + text.description().size() * LINE_H * DESCRIPTION_SCALE;
        float ty = y + (text.height() - textH) / 2;
        ty = lines(g, text.title(), x + ADVANCEMENT_TEXT_X, ty, TITLE_SCALE, done ? HEADER : INK);
        lines(g, text.description(), x + ADVANCEMENT_TEXT_X, ty, DESCRIPTION_SCALE, FAINT);
    }

    // The result is where the next line would start.
    private float lines(GuiGraphics g, List<FormattedCharSequence> lines, int x, float y, float scale, int color) {
        PoseStack pose = g.pose();
        pose.pushPose();
        pose.translate(x, y, 0);
        pose.scale(scale, scale, 1.0f);
        for (int i = 0; i < lines.size(); i++) g.drawString(font, lines.get(i), 0, i * LINE_H, color, false);
        pose.popPose();
        return y + lines.size() * LINE_H * scale;
    }

    // The advancement's own icon, as its tab shows it; the page's is only for one the server hasn't sent yet.
    private static List<ItemStack> icons(AdvancementRow row, @Nullable DisplayInfo display) {
        return display != null ? List.of(display.getIcon()) : row.icon();
    }

    @Nullable
    private static Advancement advancementOf(AdvancementRow row) {
        ClientPacketListener connection = Minecraft.getInstance().getConnection();
        return connection == null ? null : connection.getAdvancements().getAdvancements().get(row.id());
    }

    // A row's title and description wrapped to the space beside the frame, and the row's height: the taller of the
    // frame and the text, plus a gap. Worked out once per row, as the text fits are.
    private record RowText(List<FormattedCharSequence> title, List<FormattedCharSequence> description, int height) {}
    private final Map<AdvancementRow, RowText> rowTexts = new IdentityHashMap<>();

    private RowText rowText(AdvancementRow row) {
        return rowTexts.computeIfAbsent(row, r -> {
            Advancement adv = advancementOf(r);
            DisplayInfo display = adv == null ? null : adv.getDisplay();
            String key = "advancement." + r.id().getNamespace() + "." + r.id().getPath();
            Component title = display != null ? display.getTitle() : Component.translatable(key + ".title");
            Component description = display != null ? display.getDescription() : Component.translatable(key + ".description");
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

    private static final ResourceLocation ADVANCEMENT_WIDGETS = new ResourceLocation("textures/gui/advancements/widgets.png");
    // the frame's size in book units, where the text starts beside it, and the space under each row
    private static final int ADVANCEMENT_FRAME = 22, ADVANCEMENT_TEXT_X = 26, ADVANCEMENT_GAP = 3;
    private static final float TITLE_SCALE = 0.85f, DESCRIPTION_SCALE = 0.7f;
    // ClientAdvancements keeps each advancement's progress private, with no getter, and the one way vanilla hands it
    // out is setListener, which would unhook the advancement screen. Null if a later version renames it.
    @Nullable private static final Field ADVANCEMENT_PROGRESS = progressField();

    @Nullable
    private static Field progressField() {
        try {
            return ObfuscationReflectionHelper.findField(ClientAdvancements.class, "f_104390_");
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean isDone(ClientAdvancements advancements, Advancement adv) {
        if (ADVANCEMENT_PROGRESS == null) return false;
        try {
            return ((Map<?, ?>) ADVANCEMENT_PROGRESS.get(advancements)).get(adv) instanceof AdvancementProgress p
                    && p.isDone();
        } catch (IllegalAccessException e) {
            return false;
        }
    }

    // A list on the right page, continuing over both pages of later spreads, one icon and name per row.
    private void listRows(GuiGraphics g, String heading, int count, int spread, IntFunction<List<ItemStack>> icon,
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
                if (!stacks.isEmpty()) g.renderItem(cycle(stacks), x, ry + 1);
                fitLine(g, Component.literal(name.apply(i)), x + 20, ry + 5, PAGE_W - 22, over ? HEADER : INK);
            }
        }
    }

    private void drawTabs(GuiGraphics g, int mx, int my) {
        if (history.isEmpty()) return;
        int x = 12;
        x = tab(g, "« " + viewName(history.peek()), x, mx, my) + 4;
        if (history.size() > 1) tab(g, "Contents", x, mx, my);
    }

    private int tab(GuiGraphics g, String label, int x, int mx, int my) {
        int w = font.width(label) + 12, y = -TAB_RISE;
        int v = in(mx, my, x, y, w, TAB_H) ? 400 : 368;
        // Three-sliced: 4-unit caps, the middle stretched to the label.
        sprite(g, x, y, 4, TAB_H, 336, v);
        g.blit(TEX, x + 4, y, w - 8, TAB_H, 344, v, 32, 28, TEX_W, TEX_H);
        sprite(g, x + w - 4, y, 4, TAB_H, 376, v);
        g.drawString(font, label, x + 6, y + 3, TAB_TEXT, false);
        return x + w;
    }

    private void drawFooter(GuiGraphics g, int mx, int my) {
        int spreads = spreads();
        if (spreads <= 1) return;
        boolean prev = hasPrev(), next = hasNext();
        arrow(g, 16, FOOTER_Y, 288, prev, mx, my);
        g.drawString(font, PREV, 36, FOOTER_Y + 1, prev ? INK : FAINT, false);
        int nextX = BOOK_W - 16 - 18;
        arrow(g, nextX, FOOTER_Y, 248, next, mx, my);
        g.drawString(font, NEXT, nextX - 2 - font.width(NEXT), FOOTER_Y + 1, next ? INK : FAINT, false);
        if (prev && in(mx, my, 16, FOOTER_Y, 18, 10)) hoveredLabel = PREV_PAGE;
        if (next && in(mx, my, nextX, FOOTER_Y, 18, 10)) hoveredLabel = NEXT_PAGE;
        // One dot per spread while they fit beside the spine; past that, a count.
        int spread = spread();
        if (spreads <= 10) {
            int w = spreads * 6 - 2, x0 = BOOK_W / 2 - w / 2;
            for (int i = 0; i < spreads; i++) sprite(g, x0 + i * 6, FOOTER_Y + 3, 4, 4, i == spread ? 408 : 400, 368);
        } else {
            String count = (spread + 1) + " / " + spreads;
            g.drawString(font, count, BOOK_W / 2 - font.width(count) / 2, FOOTER_Y + 1, FAINT, false);
        }
    }

    private void arrow(GuiGraphics g, int x, int y, int u, boolean enabled, int mx, int my) {
        int v = !enabled ? 416 : in(mx, my, x, y, 18, 10) ? 392 : 368;
        sprite(g, x, y, 18, 10, u, v);
    }
    //endregion

    //region Page parts
    private void header(GuiGraphics g, String title, int x, int y) {
        Component c = Component.literal(title).withStyle(s -> s.withBold(true));
        float s = Math.min(1.0f, PAGE_W / (float) font.width(c));
        PoseStack pose = g.pose();
        pose.pushPose();
        pose.translate(x + PAGE_W / 2f, y + (1 - s) * 4, 0);
        pose.scale(s, s, 1.0f);
        g.drawString(font, c, -font.width(c) / 2, 0, HEADER, false);
        pose.popPose();
        divider(g, x, y + 11);
    }

    private void divider(GuiGraphics g, int x, int y) {
        sprite(g, x, y - 2, PAGE_W, 5, 0, 432);
    }

    private void centered(GuiGraphics g, Component c, int x, int y, int color) {
        g.drawString(font, c, x + (PAGE_W - font.width(c)) / 2, y, color, false);
    }

    // One line squeezed to fit maxWidth, down to three quarters size, then cut short.
    private void fitLine(GuiGraphics g, Component c, int x, int y, int maxWidth, int color) {
        int w = font.width(c);
        float s = Math.max(0.75f, Math.min(1.0f, maxWidth / (float) w));
        String text = c.getString();
        if (w * s > maxWidth) text = font.plainSubstrByWidth(text, (int) (maxWidth / s) - font.width("...")) + "...";
        PoseStack pose = g.pose();
        pose.pushPose();
        pose.translate(x, y + (1 - s) * 4, 0);
        pose.scale(s, s, 1.0f);
        g.drawString(font, text, 0, 0, color, false);
        pose.popPose();
    }

    // Text on a page with no room to run over (the contents page, a chapter's description): sized to fit maxHeight,
    // and past the smallest size, cut.
    private void fitText(GuiGraphics g, String text, int x, int y, int maxHeight) {
        if (text.isEmpty()) return;
        // Wrapped once per size, not per frame: finding the size can mean a dozen font.split passes.
        Fit fit = fits.computeIfAbsent(new FitKey(text, maxHeight), k -> fit(k.text(), k.maxHeight()));
        drawLines(g, fit, x, y, (int) (maxHeight / (LINE_H * fit.scale())));
    }

    private void drawLines(GuiGraphics g, Fit fit, int x, int y, int maxLines) {
        PoseStack pose = g.pose();
        pose.pushPose();
        pose.translate(x, y, 0);
        pose.scale(fit.scale(), fit.scale(), 1.0f);
        List<FormattedCharSequence> lines = fit.lines();
        for (int i = 0; i < lines.size() && i < maxLines; i++) g.drawString(font, lines.get(i), 0, i * LINE_H, INK, false);
        pose.popPose();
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
    private void frame(GuiGraphics g, int x, int y, int w, int h) {
        int c = 4, mid = 12, u0 = 200, v0 = 368;
        int[] dx = { 0, c, w - c }, dw = { c, w - 2 * c, c }, su = { 0, c, c + mid }, sw = { c, mid, c };
        int[] dy = { 0, c, h - c }, dh = { c, h - 2 * c, c };
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 3; col++) {
                g.blit(TEX, x + dx[col], y + dy[row], dw[col], dh[row], (u0 + su[col] * 2), (v0 + su[row] * 2),
                        sw[col] * 2, sw[row] * 2, TEX_W, TEX_H);
            }
        }
    }

    // A sprite given in book units, read from the 2x texture.
    private void sprite(GuiGraphics g, int x, int y, int w, int h, int u, int v) {
        g.blit(TEX, x, y, w, h, u, v, w * 2, h * 2, TEX_W, TEX_H);
    }

    private void slot(GuiGraphics g, List<ItemStack> stacks, int x, int y, int mx, int my) {
        sprite(g, x, y, 18, 18, 0, 368);
        stack(g, cycle(stacks), x + 1, y + 1, mx, my);
    }

    private void bigSlot(GuiGraphics g, List<ItemStack> stacks, int x, int y, int mx, int my) {
        sprite(g, x, y, 26, 26, 40, 368);
        stack(g, cycle(stacks), x + 5, y + 5, mx, my);
    }

    private void stack(GuiGraphics g, ItemStack s, int x, int y, int mx, int my) {
        if (s.isEmpty()) return;
        g.renderItem(s, x, y);
        g.renderItemDecorations(font, s, x, y);
        if (in(mx, my, x, y, 16, 16)) hovered = s;
    }

    // Drawn at twice size, so its glint and glow outline read clearly.
    private void bigStack(GuiGraphics g, ItemStack s, int x, int y, int mx, int my) {
        if (s.isEmpty()) return;
        PoseStack pose = g.pose();
        pose.pushPose();
        pose.translate(x, y, 0);
        pose.scale(2.0f, 2.0f, 1.0f);
        g.renderItem(s, 0, 0);
        pose.popPose();
        if (in(mx, my, x, y, 32, 32)) hovered = s;
    }

    private ItemStack cycle(List<ItemStack> stacks) {
        if (stacks.isEmpty()) return ItemStack.EMPTY;
        return stacks.get((cycleTicks / TICKS_PER_STACK) % stacks.size());
    }

    // Turning, tilted toward the reader so its top shows.
    private void block(GuiGraphics g, BlockPage p, int cx, int cy) {
        if (p.block().getRenderShape() != RenderShape.MODEL) return;
        g.flush();
        PoseStack pose = g.pose();
        pose.pushPose();
        pose.translate(cx, cy, 150);
        pose.scale(36, -36, 36);
        pose.mulPose(Axis.XP.rotationDegrees(30));
        pose.mulPose(Axis.YP.rotationDegrees(turn(BLOCK_SPIN_MILLIS) * 360f));
        pose.translate(-0.5, -0.5, -0.5);
        Lighting.setupFor3DItems();
        MultiBufferSource.BufferSource buffers = g.bufferSource();
        Minecraft.getInstance().getBlockRenderer().renderSingleBlock(p.block(), pose, buffers,
                LightTexture.FULL_BRIGHT, OverlayTexture.NO_OVERLAY);
        buffers.endBatch();
        pose.popPose();
    }

    @Nullable
    private LivingEntity entity(EntityPage p) {
        LivingEntity living = entities.get(p);
        if (living == null) {
            if (notLiving.contains(p) || Minecraft.getInstance().level == null) return null;
            Entity e = p.entity().create(Minecraft.getInstance().level);
            if (!(e instanceof LivingEntity created)) {
                notLiving.add(p); // a pack's page naming an arrow, say: asked once, not built again every frame
                return null;
            }
            living = created;
            entities.put(p, living);
        }
        dress(living, p);
        return living;
    }

    private void dress(LivingEntity living, EntityPage p) {
        int step = cycleTicks / TICKS_PER_STACK;
        Integer last = dressedSteps.put(p, step);
        if (last != null && last == step) return;
        List<CustomGlint.Layer[]> glints = p.glints();
        if (!glints.isEmpty() && (last == null || glints.size() > 1)) {
            CustomGlint.writeEntity(living, glints.get(step % glints.size()));
            EntityGlintRender.refreshClientCache(living);
        }
        for (Map.Entry<EquipmentSlot, List<ItemStack>> e : p.equipment().entrySet()) {
            List<ItemStack> stacks = e.getValue();
            if (last == null || stacks.size() > 1) living.setItemSlot(e.getKey(), stacks.get(step % stacks.size()).copy());
        }
    }

    // Turning slowly inside the frame at (x, y, w, h), as large as fits and centred in it.
    private void entity(GuiGraphics g, LivingEntity e, int x, int y, int w, int h) {
        float spin = turn(ENTITY_SPIN_MILLIS) * 360f;
        Bounds b = bounds.computeIfAbsent(e, GlintGuideScreen::measure);
        e.yBodyRot = spin;
        e.yBodyRotO = spin;
        e.setYRot(spin);
        e.yRotO = spin;
        e.yHeadRot = spin;
        e.yHeadRotO = spin;
        e.setXRot(0);
        // The camera tilt shows the top, so a point at height v and depth d lands at v*cos + d*sin, and turning
        // sweeps d through the whole reach. Width is the reach either side whatever the turn.
        float cos = (float) Math.cos(ENTITY_TILT), sin = (float) Math.sin(ENTITY_TILT);
        float top = b.maxY() * cos + b.reach() * sin, bottom = b.minY() * cos - b.reach() * sin;
        float size = Math.min((w - 2 * ENTITY_PAD) / Math.max(2 * b.reach(), 0.01f),
                (h - 2 * ENTITY_PAD) / Math.max(top - bottom, 0.01f));
        // Screen y runs down, model y up: centre the measured span on the frame's middle.
        float baseY = y + h / 2f + size * (top + bottom) / 2f;
        // renderEntityInInventory takes whole pixels per block, which rounds a big mob's size off by up to half.
        // Pass the whole part and make up the rest with a uniform scale, so the lighting's normals stay true and
        // the depth stays under the tooltips (z grows by less than 2x).
        int whole = Math.max(1, (int) size);
        float rest = size / whole;
        Quaternionf pose = new Quaternionf().rotateZ((float) Math.PI);
        Quaternionf camera = new Quaternionf().rotateX(-ENTITY_TILT);
        pose.mul(camera);
        PoseStack ps = g.pose();
        ps.pushPose();
        ps.translate(x + w / 2f, baseY, 0);
        ps.scale(rest, rest, rest);
        // Clipped to the frame as well, for an animation that reaches past the pose it was measured in. The scissor is
        // in window pixels, which an export's own target doesn't share; its picture is cropped to the page anyway.
        if (!exporting) g.enableScissor((int) (bookX + x * scale), (int) (bookY + y * scale),
                (int) Math.ceil(bookX + (x + w) * scale), (int) Math.ceil(bookY + (y + h) * scale));
        InventoryScreen.renderEntityInInventory(g, 0, 0, whole, pose, camera, e);
        if (!exporting) g.disableScissor();
        ps.popPose();
    }

    // How far round a page's mob or block is: by the clock, or in an export, how far its loop has got.
    private float turn(long spinMillis) {
        return exporting ? exportTurn : (Util.getMillis() % spinMillis) / (float) spinMillis;
    }

    private static final float ENTITY_TILT = (float) Math.toRadians(12);
    // One full turn of a page's mob or block
    private static final long ENTITY_SPIN_MILLIS = 12_000L, BLOCK_SPIN_MILLIS = 10_000L;
    private static final int ENTITY_PAD = 4; // book units between the mob and the frame's edge

    // A mob's drawn extent, in blocks from its feet: how far any part reaches from the turning axis, and the lowest
    // and highest points. Taken from the model, not the hitbox, which wings, tails, heads and wool all overhang.
    private record Bounds(float reach, float minY, float maxY) {}
    private final Map<LivingEntity, Bounds> bounds = new IdentityHashMap<>();

    // Draws the mob once into a recorder, as renderEntityInInventory draws it but unscaled, and reads off where its
    // vertices went. A guide mob holds still (no walk, its tick count never moves), so this pose is every frame's.
    private static Bounds measure(LivingEntity e) {
        EntityGlintRender.CapturingModelConsumer cap = new EntityGlintRender.CapturingModelConsumer();
        EntityRenderDispatcher dispatcher = Minecraft.getInstance().getEntityRenderDispatcher();
        // F3+B's hitbox lines, its 2-block look line among them, would count as part of the mob
        boolean hitBoxes = dispatcher.shouldRenderHitBoxes();
        dispatcher.setRenderShadow(false);
        dispatcher.setRenderHitBoxes(false);
        try {
            dispatcher.render(e, 0.0, 0.0, 0.0, 0.0f, 1.0f, new PoseStack(), type -> cap, LightTexture.FULL_BRIGHT);
        } catch (Throwable t) {
            cap.count = 0; // a renderer that can't draw here: fall back to the hitbox
        } finally {
            dispatcher.setRenderShadow(true);
            dispatcher.setRenderHitBoxes(hitBoxes);
        }
        if (cap.count < 5) {
            float half = e.getBbWidth() / 2;
            return new Bounds(half * (float) Math.sqrt(2), 0.0f, e.getBbHeight());
        }
        float reach = 0.0f, minY = Float.POSITIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY;
        float[] d = cap.data;
        for (int i = 0; i + 4 < cap.count; i += 5) { // x, y, z, u, v
            float px = d[i], py = d[i + 1], pz = d[i + 2];
            reach = Math.max(reach, px * px + pz * pz);
            minY = Math.min(minY, py);
            maxY = Math.max(maxY, py);
        }
        return new Bounds((float) Math.sqrt(reach), minY, maxY);
    }
    //endregion

    //region Picture export
    // Pixels per book unit. The book texture is drawn at 2x, so 4 keeps it sharp.
    private static final int EXPORT_PIXELS = 4;
    // Parchment around each picture, in book units
    private static final int EXPORT_MARGIN = 4;
    // Ten frames a second, the usual GIF rate, each moving the glints on by 50 ms: half the book's speed, so a
    // design's detail can be followed. Slots step a stack a second as in the book (cycle steps every TICKS_PER_STACK), a
    // mob or block turns once a loop, and a loop is at least 3 seconds, longer for a page whose slots cycle.
    private static final int GIF_FRAME_CENTISECONDS = 10;
    private static final int ANIMATION_MILLIS_PER_FRAME = 50;
    private static final int FRAMES_PER_STACK = 10, TICKS_PER_STACK = 20;
    private static final int MIN_LOOP_FRAMES = 30, SPIN_LOOP_FRAMES = 80;

    // Set on the screen an export draws with
    private boolean exporting;
    // How far round the page being recorded has turned its mob or block, 0 to 1
    private float exportTurn;

    /**
     * Records every crafting, smithing, smelting, spotlight, block, mob and advancements page's picture as the book
     * draws it on its left page (parchment, slots, items, glints, glow rings), at EXPORT_PIXELS per book unit: a
     * looping GIF and a PNG of its first frame. An advancements page comes out whole, every row in one picture.
     * Driven from the end of each rendered frame: start, then step until it is done. The glint clock is held for the
     * whole recording, so a frame shows its own moment however long the pages take to draw and encode.
     */
    public static final class PictureExport {
        private record Job(Page page, Path png, int frames, TextureTarget target,
                           ImageWriter writer, ImageOutputStream out) {}

        private final GlintGuideScreen screen;
        private final List<Job> jobs = new ArrayList<>();
        private int frame;
        // Frame 0 is drawn once and thrown away first: that draw asks for the chromatic slicks, which are only baked
        // at the start of the next rendered frame, and loads each page's mob.
        private boolean warmedUp;

        private PictureExport(GlintGuideScreen screen) {
            this.screen = screen;
        }

        public static PictureExport start(Path dir) throws IOException {
            Minecraft mc = Minecraft.getInstance();
            GlintGuideScreen screen = new GlintGuideScreen();
            if (screen.book == null) throw new IOException("the guide could not be read; the game log says why");
            screen.init(mc, mc.getWindow().getGuiScaledWidth(), mc.getWindow().getGuiScaledHeight());
            screen.exporting = true;
            Files.createDirectories(dir);
            PictureExport export = new PictureExport(screen);
            Map<String, Integer> names = new HashMap<>();
            try {
                for (Category category : screen.book.categories()) {
                    for (Entry entry : category.entries()) {
                        for (Page page : entry.pages()) {
                            if (!recorded(page)) continue;
                            String name = slug(page.title() == null ? entry.name() : entry.name() + " " + page.title());
                            int n = names.merge(name, 1, Integer::sum);
                            if (n > 1) name += "-" + n;
                            export.jobs.add(export.open(page, dir.resolve(name + ".gif"), dir.resolve(name + ".png")));
                        }
                    }
                }
            } catch (IOException | RuntimeException e) {
                export.close();
                throw e;
            }
            export.holdFrame();
            return export;
        }

        public int pages() {
            return jobs.size();
        }

        // How long the longest GIF plays
        public int seconds() {
            int frames = 0;
            for (Job job : jobs) frames = Math.max(frames, job.frames());
            return frames * GIF_FRAME_CENTISECONDS / 100;
        }

        // One frame of every page whose loop isn't finished. True once every GIF is.
        public boolean step() throws IOException {
            if (!warmedUp) {
                for (Job job : jobs) {
                    screen.exportTurn = 0;
                    screen.renderPicture(job.page(), job.target()).close();
                }
                warmedUp = true;
                return false;
            }
            boolean more = false;
            for (Job job : jobs) {
                if (frame >= job.frames()) continue;
                screen.exportTurn = frame / (float) job.frames();
                try (NativeImage image = screen.renderPicture(job.page(), job.target())) {
                    if (frame == 0) image.writeToFile(job.png());
                    BufferedImage rgb = toRgb(image);
                    job.writer().writeToSequence(new IIOImage(rgb, null, frameMetadata(job.writer(), rgb, frame == 0)),
                            job.writer().getDefaultWriteParam());
                }
                if (frame == job.frames() - 1) job.writer().endWriteSequence();
                else more = true;
            }
            frame++;
            // now, so the chromatic bake at the start of the next rendered frame is already at that frame's moment
            holdFrame();
            return !more;
        }

        private void holdFrame() {
            GlintClock.hold((long) frame * ANIMATION_MILLIS_PER_FRAME);
            screen.cycleTicks = frame * TICKS_PER_STACK / FRAMES_PER_STACK;
        }

        public void close() {
            GlintClock.release();
            for (Job job : jobs) {
                job.target().destroyBuffers();
                job.writer().dispose();
                try {
                    job.out().close();
                } catch (IOException ignored) {
                    // a half-written GIF is all that's lost
                }
            }
            jobs.clear();
            screen.removed();
        }

        private Job open(Page page, Path gif, Path png) throws IOException {
            int w = (PAGE_W + 2 * EXPORT_MARGIN) * EXPORT_PIXELS;
            int h = (screen.pictureHeight(page) + 2 * EXPORT_MARGIN) * EXPORT_PIXELS;
            ImageWriter writer = ImageIO.getImageWritersByFormatName("gif").next();
            Files.deleteIfExists(gif);
            ImageOutputStream out = ImageIO.createImageOutputStream(gif.toFile());
            try {
                writer.setOutput(out);
                writer.prepareWriteSequence(null);
                return new Job(page, png, loopFrames(page), new TextureTarget(w, h, true, Minecraft.ON_OSX), writer, out);
            } catch (IOException | RuntimeException e) {
                // not a job yet, so close() would never reach these
                writer.dispose();
                if (out != null) out.close();
                throw e;
            }
        }

        // A mob that also cycles turns once over whole rounds of its cycle, so the loop joins up on both.
        private static int loopFrames(Page page) {
            if (page instanceof BlockPage) return SPIN_LOOP_FRAMES;
            int cycle = cycleSteps(page) * FRAMES_PER_STACK;
            if (page instanceof EntityPage) {
                return cycle <= FRAMES_PER_STACK ? SPIN_LOOP_FRAMES
                        : cycle * Math.max(1, (SPIN_LOOP_FRAMES + cycle - 1) / cycle);
            }
            return Math.max(MIN_LOOP_FRAMES, cycle);
        }

        private static boolean recorded(Page page) {
            return page instanceof CraftingPage || page instanceof SmithingPage || page instanceof SmeltingPage
                    || page instanceof SpotlightPage || page instanceof BlockPage || page instanceof EntityPage
                    || page instanceof AdvancementsPage;
        }

        // The longest stack list on the page
        private static int cycleSteps(Page page) {
            List<List<ItemStack>> lists = new ArrayList<>();
            if (page instanceof SpotlightPage p) lists.add(p.items());
            else if (page instanceof CraftingPage p) { lists.addAll(p.grid()); lists.add(p.result()); }
            else if (page instanceof SmithingPage p) lists.addAll(List.of(p.template(), p.base(), p.addition(), p.result()));
            else if (page instanceof SmeltingPage p) lists.addAll(List.of(p.input(), p.result()));
            else if (page instanceof EntityPage p) lists.addAll(p.equipment().values());
            else if (page instanceof AdvancementsPage p) {
                for (AdvancementRow row : p.rows()) {
                    Advancement adv = advancementOf(row);
                    lists.add(icons(row, adv == null ? null : adv.getDisplay()));
                }
            }
            int steps = page instanceof EntityPage p ? Math.max(1, p.glints().size()) : 1;
            for (List<ItemStack> l : lists) steps = Math.max(steps, l.size());
            return steps;
        }

        // NativeImage holds ABGR.
        private static BufferedImage toRgb(NativeImage image) {
            BufferedImage out = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    int abgr = image.getPixelRGBA(x, y);
                    out.setRGB(x, y, (abgr & 0xFF) << 16 | (abgr & 0xFF00) | (abgr >> 16 & 0xFF));
                }
            }
            return out;
        }

        // The frame delay, and on the first frame the NETSCAPE2.0 block that makes the GIF loop forever.
        private static IIOMetadata frameMetadata(ImageWriter writer, BufferedImage image, boolean first)
                throws IIOInvalidTreeException {
            IIOMetadata meta = writer.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(image),
                    writer.getDefaultWriteParam());
            String format = meta.getNativeMetadataFormatName();
            IIOMetadataNode root = (IIOMetadataNode) meta.getAsTree(format);
            IIOMetadataNode control = child(root, "GraphicControlExtension");
            control.setAttribute("disposalMethod", "none");
            control.setAttribute("userInputFlag", "FALSE");
            control.setAttribute("transparentColorFlag", "FALSE");
            control.setAttribute("delayTime", String.valueOf(GIF_FRAME_CENTISECONDS));
            control.setAttribute("transparentColorIndex", "0");
            if (first) {
                IIOMetadataNode loop = new IIOMetadataNode("ApplicationExtension");
                loop.setAttribute("applicationID", "NETSCAPE");
                loop.setAttribute("authenticationCode", "2.0");
                loop.setUserObject(new byte[]{ 1, 0, 0 });
                child(root, "ApplicationExtensions").appendChild(loop);
            }
            meta.setFromTree(format, root);
            return meta;
        }

        private static IIOMetadataNode child(IIOMetadataNode root, String name) {
            for (int i = 0; i < root.getLength(); i++) {
                if (root.item(i).getNodeName().equalsIgnoreCase(name)) return (IIOMetadataNode) root.item(i);
            }
            IIOMetadataNode node = new IIOMetadataNode(name);
            root.appendChild(node);
            return node;
        }
    }

    // "Glint Trims Building a trim" to "glint-trims-building-a-trim"
    private static String slug(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
    }

    // The page's patch of the left page drawn into target, under a GUI projection in book units, as GameRenderer
    // sets one up for screens. The caller closes the image.
    private NativeImage renderPicture(Page page, TextureTarget target) {
        Minecraft mc = Minecraft.getInstance();
        int rx = LEFT_X - EXPORT_MARGIN, ry = PAGE_Y - EXPORT_MARGIN;
        int rw = PAGE_W + 2 * EXPORT_MARGIN, rh = pictureHeight(page) + 2 * EXPORT_MARGIN;
        float far = ForgeHooksClient.getGuiFarPlane();
        RenderSystem.backupProjectionMatrix();
        PoseStack modelView = RenderSystem.getModelViewStack();
        modelView.pushPose();
        try {
            target.setClearColor(0, 0, 0, 0);
            target.clear(Minecraft.ON_OSX);
            target.bindWrite(true);
            RenderSystem.setProjectionMatrix(new Matrix4f().setOrtho(0, rw, rh, 0, 1000, far),
                    VertexSorting.ORTHOGRAPHIC_Z);
            modelView.setIdentity();
            modelView.translate(0, 0, 1000 - far);
            RenderSystem.applyModelViewMatrix();
            Lighting.setupFor3DItems();

            GuiGraphics g = new GuiGraphics(mc, mc.renderBuffers().bufferSource());
            g.pose().translate(-rx, -ry, 0);
            sprite(g, 0, 0, BOOK_W, BOOK_H, 0, 0);
            drawPicture(g, page, LEFT_X, PAGE_Y, Integer.MIN_VALUE, Integer.MIN_VALUE);
            g.flush();
            GlowOutlineRenderer.drainGui(target);

            NativeImage image = new NativeImage(target.width, target.height, false);
            RenderSystem.bindTexture(target.getColorTextureId());
            image.downloadTexture(0, true);
            image.flipY();
            return image;
        } finally {
            modelView.popPose();
            RenderSystem.applyModelViewMatrix();
            RenderSystem.restoreProjectionMatrix();
            mc.getMainRenderTarget().bindWrite(true);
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
    // smallest size keeps that size and runs over onto extra pages, so nothing is cut. An advancements page with
    // more rows than a page holds runs over the same way, its text after the last of them.
    private List<Slice> slicesOf(Entry entry) {
        return slices.computeIfAbsent(entry, en -> {
            List<Slice> out = new ArrayList<>();
            for (int i = 0; i < en.pages().size(); i++) {
                Page page = en.pages().get(i);
                String header = page.title() != null ? page.title() : i == 0 ? en.name() : null;
                if (page instanceof AdvancementsPage p) {
                    List<GuideBook.AdvancementRow> rows = p.rows();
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
        return "Contents";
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
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (button == GLFW.GLFW_MOUSE_BUTTON_RIGHT) {
            back();
            return true;
        }
        if (button != GLFW.GLFW_MOUSE_BUTTON_LEFT || book == null) return super.mouseClicked(mouseX, mouseY, button);
        int mx = localX(mouseX), my = localY(mouseY);
        if (!history.isEmpty()) {
            int backW = font.width("« " + viewName(history.peek())) + 12;
            if (in(mx, my, 12, -TAB_RISE, backW, TAB_H)) { back(); return true; }
            if (history.size() > 1 && in(mx, my, 12 + backW + 4, -TAB_RISE, font.width("Contents") + 12, TAB_H)) {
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
        return super.mouseClicked(mouseX, mouseY, button);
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
    public boolean mouseScrolled(double mouseX, double mouseY, double delta) {
        turn(delta > 0 ? -1 : 1);
        return true;
    }

    @Override
    public boolean keyPressed(int key, int scan, int mods) {
        switch (key) {
            case GLFW.GLFW_KEY_LEFT, GLFW.GLFW_KEY_PAGE_UP -> { turn(-1); return true; }
            case GLFW.GLFW_KEY_RIGHT, GLFW.GLFW_KEY_PAGE_DOWN -> { turn(1); return true; }
            case GLFW.GLFW_KEY_BACKSPACE -> { back(); return true; }
            case GLFW.GLFW_KEY_HOME -> { home(); return true; }
            default -> {
                if (minecraft != null && minecraft.options.keyInventory.isActiveAndMatches(InputConstants.getKey(key, scan))) {
                    onClose();
                    return true;
                }
                return super.keyPressed(key, scan, mods);
            }
        }
    }
    //endregion
}
