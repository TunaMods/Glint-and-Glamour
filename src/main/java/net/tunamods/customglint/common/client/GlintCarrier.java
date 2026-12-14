package net.tunamods.customglint.common.client;

import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.tunamods.customglint.common.CustomGlint;

import java.util.Arrays;

/**
 * Thread-locals that bridge the two phases of the 26.1 item render:
 *
 * <ul>
 *   <li>{@link #SUBMIT_GLINT} is set during {@code ItemStackRenderState.submit(...)} (extraction) so
 *       every {@code ItemSubmit} node created inside that synchronous call captures the item's glint.</li>
 *   <li>{@link #DRAW_GLINT} is set during {@code ItemFeatureRenderer.renderItem(...)} (the deferred
 *       draw) from the node's carried glint, then read by the foil-buffer injection.</li>
 * </ul>
 *
 * <p>Lives outside the {@code common.mixin} package because Mixin reserves that package and forbids
 * direct references to non-mixin classes within it.
 */
public final class GlintCarrier {
    public static final ThreadLocal<CustomGlint.Data> SUBMIT_GLINT = new ThreadLocal<>();
    public static final ThreadLocal<CustomGlint.Data> DRAW_GLINT = new ThreadLocal<>();
    public static final ThreadLocal<CustomGlint.Data> SUBMIT_TRIM_GLINT = new ThreadLocal<>();
    public static final ThreadLocal<TextureAtlasSprite> SUBMIT_TRIM_SPRITE = new ThreadLocal<>();

    /**
     * Item glow state published during {@code ItemStackRenderState.submit(...)} so each
     * {@code ItemSubmit} node captures it for the deferred glow-outline draw. Glow is independent of
     * the glint, so it rides the carrier separately (see {@link CgGlintHolder}). No DRAW-side thread
     * local is needed: the item draw ({@code ItemFeatureRenderer.renderItem}) reads the glow back
     * straight off the {@code ItemSubmit} node, which is in scope there.
     */
    public static final ThreadLocal<Boolean> SUBMIT_GLOWING = new ThreadLocal<>();
    public static final ThreadLocal<int[]> SUBMIT_GLOW_COLORS = new ThreadLocal<>();
    public static final ThreadLocal<Float> SUBMIT_GLOW_SPEED = new ThreadLocal<>();
    public static final ThreadLocal<Boolean> SUBMIT_GLOW_INTERP = new ThreadLocal<>();

    /**
     * A fresh identity token per {@code ItemStackRenderState.submit} call, used as the outline GROUP key
     * for special-renderer items (shield, trident): one such item submits several model/part nodes
     * (base + patterns + foil), and keying them all by this token merges them into a single ring instead
     * of compositing the same silhouette several times. Distinct items get distinct tokens → distinct
     * rings. Read by {@code SubmitNodeStorageMixin} during the special renderer's submit.
     */
    public static final ThreadLocal<Object> SUBMIT_TOKEN = new ThreadLocal<>();

    // One enclosing item's submit context, saved while a nested submit(...) runs. Reused from item to item.
    private static final class SubmitFrame {
        CustomGlint.Data glint;
        CustomGlint.Data trimGlint;
        TextureAtlasSprite trimSprite;
        Boolean glowing;
        int[] glowColors;
        Object token;
        Float glowSpeed;
        Boolean glowInterp;
    }

    private static final class SubmitStack {
        SubmitFrame[] frames = new SubmitFrame[4];
        int depth;

        SubmitFrame push() {
            if (depth == frames.length) frames = Arrays.copyOf(frames, depth * 2);
            SubmitFrame frame = frames[depth];
            if (frame == null) frame = frames[depth] = new SubmitFrame();
            depth++;
            return frame;
        }
    }

    private static final ThreadLocal<SubmitStack> SUBMIT_STACK = ThreadLocal.withInitial(SubmitStack::new);
    // Nearly every item has no glow or the default speed, and Float.valueOf allocates.
    private static final Float DEFAULT_GLOW_SPEED = 1.0f;

    private GlintCarrier() {}

    /**
     * Publishes one item's submit context for the duration of its {@code submit(...)}, saving whatever was
     * already bound. Pairs with {@link #popSubmit()} at RETURN. The save/restore (rather than a plain
     * set/remove) keeps nesting safe: if a special/BEWLR-style renderer resolves and submits a sub-item
     * while an outer item's submit is still on the stack, the inner pop restores the outer item's context
     * instead of wiping it. Without that, the rest of the outer item's geometry would lose its glint/glow.
     */
    public static void pushSubmit(CustomGlint.Data glint, CustomGlint.Data trimGlint, TextureAtlasSprite trimSprite,
            boolean glowing, int[] glowColors, Object token, float glowSpeed, boolean glowInterp) {
        SubmitFrame saved = SUBMIT_STACK.get().push();
        saved.glint = SUBMIT_GLINT.get();
        saved.trimGlint = SUBMIT_TRIM_GLINT.get();
        saved.trimSprite = SUBMIT_TRIM_SPRITE.get();
        saved.glowing = SUBMIT_GLOWING.get();
        saved.glowColors = SUBMIT_GLOW_COLORS.get();
        saved.token = SUBMIT_TOKEN.get();
        saved.glowSpeed = SUBMIT_GLOW_SPEED.get();
        saved.glowInterp = SUBMIT_GLOW_INTERP.get();
        SUBMIT_GLINT.set(glint);
        SUBMIT_TRIM_GLINT.set(trimGlint);
        SUBMIT_TRIM_SPRITE.set(trimSprite);
        SUBMIT_GLOWING.set(glowing);
        SUBMIT_GLOW_COLORS.set(glowColors);
        SUBMIT_TOKEN.set(token);
        SUBMIT_GLOW_SPEED.set(glowSpeed == 1.0f ? DEFAULT_GLOW_SPEED : glowSpeed);
        SUBMIT_GLOW_INTERP.set(glowInterp);
    }

    public static void popSubmit() {
        SubmitStack stack = SUBMIT_STACK.get();
        if (stack.depth == 0) {
            clearSubmit();
            return;
        }
        SubmitFrame prev = stack.frames[--stack.depth];
        SUBMIT_GLINT.set(prev.glint);
        SUBMIT_TRIM_GLINT.set(prev.trimGlint);
        SUBMIT_TRIM_SPRITE.set(prev.trimSprite);
        SUBMIT_GLOWING.set(prev.glowing);
        SUBMIT_GLOW_COLORS.set(prev.glowColors);
        SUBMIT_TOKEN.set(prev.token);
        SUBMIT_GLOW_SPEED.set(prev.glowSpeed);
        SUBMIT_GLOW_INTERP.set(prev.glowInterp);
        prev.glint = null;
        prev.trimGlint = null;
        prev.trimSprite = null;
        prev.glowColors = null;
        prev.token = null;
    }

    // Set to null, never remove(): a removed thread-local allocates a new map entry on its next get or set, and
    // these are read and written per item (5% of what a frame of glinted items allocated, JFR, world_glint).
    private static void clearSubmit() {
        SUBMIT_GLINT.set(null);
        SUBMIT_TRIM_GLINT.set(null);
        SUBMIT_TRIM_SPRITE.set(null);
        SUBMIT_GLOWING.set(null);
        SUBMIT_GLOW_COLORS.set(null);
        SUBMIT_TOKEN.set(null);
        SUBMIT_GLOW_SPEED.set(null);
        SUBMIT_GLOW_INTERP.set(null);
    }

    /**
     * Per-frame reset. The HEAD injects that set these locals pair with RETURN injects that
     * clear them, but a RETURN inject does not fire if the wrapped render method throws. A thrown frame
     * would otherwise leave stale glint/glow state bound to the render thread and poison the next frame.
     * Called once at frame start (see {@code CustomGlintClientInit}) so each frame starts clean.
     */
    public static void resetSubmitState() {
        clearSubmit();
        DRAW_GLINT.set(null);
        SubmitStack stack = SUBMIT_STACK.get();
        while (stack.depth > 0) {
            SubmitFrame frame = stack.frames[--stack.depth];
            frame.glint = null;
            frame.trimGlint = null;
            frame.trimSprite = null;
            frame.glowColors = null;
            frame.token = null;
        }
    }
}
