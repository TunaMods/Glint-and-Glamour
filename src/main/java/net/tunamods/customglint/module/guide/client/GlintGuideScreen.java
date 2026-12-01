package net.tunamods.customglint.module.guide.client;

import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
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
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

/**
 * The Glint Guide: a two-page book with a contents page, categories, entries and illustrated pages, scaled up to
 * fill the window. Everything is laid out in book units (the spread is 272x180) and drawn under one scale. The
 * turning block and the mobs draw as picture-in-picture renders, which take screen coordinates, so their rects
 * are mapped out of book units first.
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
    private static final int LINE_H = 9, HEADER_H = 18, ROW_H = 18, ROW_GAP = 2, ROWS_PER_PAGE = 6;
    // Tabs stick out above the top edge, so the book needs this much room above it.
    private static final int TAB_H = 14, TAB_RISE = 11;
    private static final float MAX_SCALE = 3.0f;
    // Text shrinks in these steps to fit its page, down to half size.
    private static final float TEXT_STEP = 0.05f, MIN_TEXT_SCALE = 0.5f;
    // Text colors carry an opaque alpha byte: 26.x skips text drawn with alpha 0.
    private static final int INK = 0xFF3B2A1A, HEADER = 0xFF5A2E8C, FAINT = 0xFF8C7550, TAB_TEXT = 0xFFF6E7C1;
    // A block page's block, in book units along an edge, and the mob tilt, both as the 1.20.1 book had them.
    private static final float BLOCK_SIZE = 36.0f, MOB_TILT = -12.0f;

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
    private final Map<EntityPage, LivingEntity> entities = new IdentityHashMap<>();
    private View view = new Landing(0);
    private float scale = 1.0f, bookX, bookY;
    // Advances only while shift is up, so a reader can hold shift to stop a cycling slot.
    private int cycleTicks;
    @Nullable private ItemStack hovered;
    @Nullable private Component hoveredLabel;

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
        // Never added to the level, so there is nothing to discard but the references.
        entities.clear();
    }

    //region Drawing
    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        // The background is drawn by the framework before this.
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
            fitText(g, "The guide could not be read. The game log says why.", LEFT_X, PAGE_Y, PAGE_BOTTOM - PAGE_Y);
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

    // Book units to screen pixels, for the picture-in-picture renders.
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
        listRows(g, "Contents", book.categories().size(), l.spread(),
                i -> book.categories().get(i).icon(), i -> book.categories().get(i).name(), mx, my);
    }

    private void drawCategory(GuiGraphicsExtractor g, CategoryView c, int mx, int my) {
        if (c.spread() == 0) {
            header(g, c.category().name(), LEFT_X, PAGE_Y);
            fitText(g, c.category().description(), LEFT_X, PAGE_Y + HEADER_H, PAGE_BOTTOM - PAGE_Y - HEADER_H);
        }
        List<Entry> entries = c.category().entries();
        listRows(g, "Entries", entries.size(), c.spread(), i -> entries.get(i).icon(), i -> entries.get(i).name(), mx, my);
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
                if (in(mx, my, gx + 92, gy + 44, 9, 9)) hoveredLabel = Component.literal("Shapeless: any arrangement works");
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
            int h = imageHeight(p);
            g.blit(RenderPipelines.GUI_TEXTURED, p.image(), x, y, 0.0f, 0.0f, PAGE_W, h, p.width(), p.height(),
                    p.width(), p.height());
        }
        return y + pictureHeight(page);
    }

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
        x = tab(g, "« " + viewName(history.peek()), x, mx, my) + 4;
        if (history.size() > 1) tab(g, "Contents", x, mx, my);
    }

    private int tab(GuiGraphicsExtractor g, String label, int x, int mx, int my) {
        int w = font.width(label) + 12, y = -TAB_RISE;
        int v = in(mx, my, x, y, w, TAB_H) ? 400 : 368;
        // Three-sliced: 4-unit caps, the middle stretched to the label.
        sprite(g, x, y, 4, TAB_H, 336, v);
        g.blit(RenderPipelines.GUI_TEXTURED, TEX, x + 4, y, 344.0f, v, w - 8, TAB_H, 32, 28, TEX_W, TEX_H);
        sprite(g, x + w - 4, y, 4, TAB_H, 376, v);
        g.text(font, label, x + 6, y + 3, TAB_TEXT, false);
        return x + w;
    }

    private void drawFooter(GuiGraphicsExtractor g, int mx, int my) {
        int spreads = spreads();
        if (spreads <= 1) return;
        boolean prev = hasPrev(), next = hasNext();
        arrow(g, 16, FOOTER_Y, 288, prev, mx, my);
        g.text(font, "Prev", 36, FOOTER_Y + 1, prev ? INK : FAINT, false);
        int nextX = BOOK_W - 16 - 18;
        arrow(g, nextX, FOOTER_Y, 248, next, mx, my);
        g.text(font, "Next", nextX - 2 - font.width("Next"), FOOTER_Y + 1, next ? INK : FAINT, false);
        if (prev && in(mx, my, 16, FOOTER_Y, 18, 10)) hoveredLabel = Component.literal("Previous page");
        if (next && in(mx, my, nextX, FOOTER_Y, 18, 10)) hoveredLabel = Component.literal("Next page");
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
        Fit fit = fit(text, maxHeight);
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
        if (cached != null || Minecraft.getInstance().level == null) return cached;
        Entity e = p.entity().create(Minecraft.getInstance().level, EntitySpawnReason.LOAD);
        if (!(e instanceof LivingEntity living)) return null;
        if (p.glint() != null) {
            try {
                CustomGlint.writeEntity(living, p.glint());
            } catch (RuntimeException ex) {
                LOGGER.warn("Could not put the glint on the Glint Guide's {}: {}", p.entity(), ex.toString());
            }
        }
        entities.put(p, living);
        return living;
    }

    // Turning slowly, sized to fit the frame whatever the mob's height. The rect is in book units.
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
            // As the inventory preview: sized by the bounding box at scale 1, not the mob's own scale.
            living.boundingBoxWidth = living.boundingBoxWidth / living.scale;
            living.boundingBoxHeight = living.boundingBoxHeight / living.scale;
            living.scale = 1.0f;
        }
        float size = 44.0f / Math.max(state.boundingBoxHeight, state.boundingBoxWidth) * scale;
        Quaternionf camera = new Quaternionf().rotateX((float) Math.toRadians(MOB_TILT));
        Quaternionf rotation = new Quaternionf().rotateZ((float) Math.PI).mul(camera);
        g.entity(state, size, new Vector3f(0.0f, state.boundingBoxHeight / 2.0f, 0.0f), rotation, camera,
                screenX(x), screenY(y), screenX(x + w), screenY(y + h));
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
        return 0;
    }

    private int imageHeight(ImagePage p) {
        return Math.round(p.height() * (PAGE_W / (float) p.width()));
    }

    // An entry's pages as drawn. Each page's text shrinks to fit under its picture; text too long even at the
    // smallest size keeps that size and runs over onto extra pages, so nothing is cut.
    private List<Slice> slicesOf(Entry entry) {
        return slices.computeIfAbsent(entry, en -> {
            List<Slice> out = new ArrayList<>();
            for (int i = 0; i < en.pages().size(); i++) {
                Page page = en.pages().get(i);
                String header = page.title() != null ? page.title() : i == 0 ? en.name() : null;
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
            return out;
        });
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
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (event.button() == GLFW.GLFW_MOUSE_BUTTON_RIGHT) {
            back();
            return true;
        }
        if (event.button() != GLFW.GLFW_MOUSE_BUTTON_LEFT || book == null) return super.mouseClicked(event, doubleClick);
        int mx = localX(event.x()), my = localY(event.y());
        if (!history.isEmpty()) {
            int backW = font.width("« " + viewName(history.peek())) + 12;
            if (in(mx, my, 12, -TAB_RISE, backW, TAB_H)) { back(); return true; }
            if (history.size() > 1 && in(mx, my, 12 + backW + 4, -TAB_RISE, font.width("Contents") + 12, TAB_H)) {
                home();
                return true;
            }
        }
        if (spreads() > 1) {
            if (in(mx, my, 16, FOOTER_Y - 1, 18 + 2 + font.width("Prev") + 2, 12)) { turn(-1); return true; }
            int nextX = BOOK_W - 16 - 18;
            if (in(mx, my, nextX - 2 - font.width("Next"), FOOTER_Y - 1, font.width("Next") + 2 + 18, 12)) {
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
        if (scrollY != 0) turn(scrollY > 0 ? -1 : 1);
        return true;
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        switch (event.key()) {
            case GLFW.GLFW_KEY_LEFT, GLFW.GLFW_KEY_PAGE_UP -> { turn(-1); return true; }
            case GLFW.GLFW_KEY_RIGHT, GLFW.GLFW_KEY_PAGE_DOWN -> { turn(1); return true; }
            case GLFW.GLFW_KEY_BACKSPACE -> { back(); return true; }
            case GLFW.GLFW_KEY_HOME -> { home(); return true; }
            default -> {
                if (minecraft != null && minecraft.options.keyInventory.matches(event)) {
                    onClose();
                    return true;
                }
                return super.keyPressed(event);
            }
        }
    }
    //endregion
}
