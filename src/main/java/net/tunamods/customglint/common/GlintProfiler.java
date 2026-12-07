package net.tunamods.customglint.common;

import com.sun.management.ThreadMXBean;

import javax.annotation.Nullable;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Counters and timers for {@code /glintprofile}. Off unless a run is in progress, and then every hook costs one
 * static boolean test.
 *
 * <p>Server-safe (plain Java), so {@link CustomGlint} can count its own reads and writes. Only the thread that
 * started the run is counted: in single player the integrated server reads and writes glint components too, and
 * those calls are no part of a frame.
 */
public final class GlintProfiler {
    private GlintProfiler() {}

    public enum Stat {
        READ_FOR_RENDER("glint.readForRender", false),
        // every read of a stack, the render ones included
        READ("glint.read", false),
        WRITE("glint.write", false),
        // ItemFeatureRenderer.renderItem: one per item submit node drawn (world, hand and GUI item atlas)
        ITEM_RENDER("item.render", false),
        ITEM_GLINT("item.glint", true),
        // a GUI icon's glint overlay and glow halo, added as GUI render states beside the icon's blit
        GUI_GLINT("gui.glint", true),
        GUI_GLOW("gui.glowHalo", true),
        // GUI glints and halos added inside Gnetum's HUD pass (common.client.GnetumProbe)
        GNETUM_HUD("gui.gnetumHudPass", false),
        // wide sections, to place allocation no narrower one covers
        LEVEL_RENDER("frame.level", true),
        // LivingEntityRenderer.submit: the entity's submit nodes are collected here and drawn later in the frame
        ENTITY_RENDER("entity.render", true),
        ARMOR_PIECE("armor.piece", true),
        ENTITY_RESOLVE("entity.resolve", false),
        ENTITY_GLINT("entity.glint", true),
        ARMOR_GLINT("armor.glint", true),
        // a body or layer model drawn while it is teed into the glow mask, and the vertices that reached the mask
        // one at a time (none when a mod writes the model's cuboids in bulk)
        MODEL_GLOW_CAPTURE("model.glowCapture", true),
        GLOW_VERTICES("glow.maskVertices", false),
        // compat: our work around each mod's own draw, by mod
        COMPAT_ARTIFACTS("compat.artifacts", true),
        RT_BUILD("rt.build", false),
        ADOPT("buffer.adopt", false),
        FIXED_PUT("buffer.fixedPut", false),
        FIXED_REMOVE("buffer.fixedRemove", false),
        BUILDER_ALLOC("buffer.nativeAlloc", false),
        BUILDER_FREE("buffer.nativeFree", false),
        // a design, palette strip or GUI design atlas built and uploaded
        TEXTURE_BUILD("texture.build", true),
        // one batch of a glint or glow RenderType drawn: the pass set up, the vertices uploaded, the draw call
        GLINT_DRAW("glint.draw", true),
        // the batch those draws go out in: one vertex upload and one render pass (common.client.GlintDrawBatch)
        GLINT_BATCH("glint.batchDraw", true),
        // the post-Iris chromatic and textured overlay (shader pack only): jobs queued, and its passes
        CHROMA_JOB("chromatic.job", false),
        CHROMA_DRAIN("chromatic.drain", true),
        GLOW_JOB("glow.job", false),
        GLOW_DRAIN_WORLD("glow.drainWorld", true),
        GLOW_DRAIN_FP("glow.drainHeldFp", true),
        // a mob drawn into a GUI picture (the inventory figure, a guide page)
        GLOW_DRAIN_GUI("glow.drainGui", true),
        // translucent shells (slime): the opaque depth copy their glint tests against, and its draw
        SOLID_DEPTH_COPY("glint.solidDepthCopy", true),
        TRANSLUCENT_DRAIN("glint.translucentDrain", true),
        // GPU time of the same sections, from OpenGL timestamp queries read back a few frames later
        // (common.client.GlintGpuTimer); the KB column stays 0
        GPU_GLINT_DRAW("gpu.glintDraw", true),
        GPU_GLOW_DRAIN_WORLD("gpu.glowDrainWorld", true),
        GPU_GLOW_DRAIN_FP("gpu.glowDrainHeldFp", true),
        GPU_GLOW_DRAIN_GUI("gpu.glowDrainGui", true),
        // inside the glow drains: the row scans, and the composites onto the output
        GPU_GLOW_ROW_SCAN("gpu.glowRowScan", true),
        GPU_GLOW_COMPOSITE("gpu.glowComposite", true),
        GPU_CHROMA_DRAIN("gpu.chromaDrain", true),
        GPU_SOLID_DEPTH_COPY("gpu.solidDepthCopy", true),
        GPU_TRANSLUCENT_DRAIN("gpu.translucentDrain", true),
        GLOW_COMPOSITE_PASS("glow.compositePass", false),
        GLOW_ROW_SCAN("glow.rowScan", false),
        IRIS_CALL("iris.reflectiveCall", false),
        TABLE_PREVIEW_BUILD("table.previewBuild", false),
        TRIM_BUILD("trim.build", false);

        public final String label;
        public final boolean timed;

        Stat(String label, boolean timed) {
            this.label = label;
            this.timed = timed;
        }
    }

    private static final Stat[] STATS = Stat.values();
    private static final long[] COUNT = new long[STATS.length];
    private static final long[] NANOS = new long[STATS.length];
    private static final long[] BYTES = new long[STATS.length];

    private static boolean on;
    private static Thread thread;

    // The sections begun and not yet ended, innermost last: the token begin handed out and the thread's allocated
    // bytes at that point. A section a throw skipped the end of is dropped when an enclosing one ends.
    private static final int MAX_OPEN = 32;
    private static final long[] OPEN_TOKEN = new long[MAX_OPEN];
    private static final long[] OPEN_BYTES = new long[MAX_OPEN];
    private static int open;
    // Tokens are System.nanoTime() values, pushed up by 1 where needed so two sections never share one: the clock
    // ticks in 100 ns steps on Windows, coarser than a nested begin.
    private static long lastToken;

    @Nullable private static final LongSupplier ALLOCATED = allocatedBytesReader();

    @Nullable
    private static LongSupplier allocatedBytesReader() {
        try {
            if (ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean
                    && bean.isThreadAllocatedMemorySupported() && bean.isThreadAllocatedMemoryEnabled()) {
                LongSupplier reader = bean::getCurrentThreadAllocatedBytes;
                reader.getAsLong();
                return reader;
            }
        } catch (Throwable ignored) {
            // no com.sun.management on this JVM: sections are timed without their allocations
        }
        return null;
    }

    public static boolean measuresAllocation() {
        return ALLOCATED != null;
    }

    // A supplier runs on the profiled thread.
    private static final Map<String, LongSupplier> GAUGES = new ConcurrentHashMap<>();

    public static void gauge(String name, LongSupplier value) {
        GAUGES.put(name, value);
    }

    public static Map<String, LongSupplier> gauges() {
        return GAUGES;
    }

    public static boolean isOn() {
        return on;
    }

    public static void start() {
        thread = Thread.currentThread();
        reset();
        Arrays.fill(WIDE_DEPTH, 0);
        on = true;
    }

    private static final long[] WIDE_TOKEN = new long[STATS.length];
    private static final int[] WIDE_DEPTH = new int[STATS.length];

    // From a HEAD inject whose RETURN calls exit. Only the outermost pair counts, so a render nested in another
    // of its kind (a passenger, an entity drawn inside a screen) is timed once.
    public static void enter(Stat s) {
        if (!on || Thread.currentThread() != thread) return;
        if (WIDE_DEPTH[s.ordinal()]++ == 0) WIDE_TOKEN[s.ordinal()] = begin();
    }

    public static void exit(Stat s) {
        if (!on || Thread.currentThread() != thread) return;
        int i = s.ordinal();
        if (WIDE_DEPTH[i] == 0) return;
        if (--WIDE_DEPTH[i] == 0) end(s, WIDE_TOKEN[i]);
    }

    public static void stop() {
        on = false;
        thread = null;
    }

    public static void reset() {
        Arrays.fill(COUNT, 0L);
        Arrays.fill(NANOS, 0L);
        Arrays.fill(BYTES, 0L);
        open = 0;
        generation++;
        resetAt = Math.max(System.nanoTime(), lastToken + 1);
        lastToken = resetAt;
    }

    // A section begun before the last reset ends after it with time from the run before: end drops it.
    private static long resetAt;

    // Bumped by every reset, so a measurement that comes back after the next scenario began (a GPU query) is dropped.
    private static int generation;

    public static int generation() {
        return generation;
    }

    // A section timed elsewhere (the GPU), with no allocation. calls is how many calls it counts for: a sampled
    // measurement stands in for the frames that weren't timed.
    public static void addTimed(Stat s, long nanos, int calls) {
        if (!on) return;
        COUNT[s.ordinal()] += calls;
        NANOS[s.ordinal()] += nanos;
    }

    public static void count(Stat s) {
        if (on && Thread.currentThread() == thread) COUNT[s.ordinal()]++;
    }

    public static void add(Stat s, long n) {
        if (on && Thread.currentThread() == thread) COUNT[s.ordinal()] += n;
    }

    // 0 while nothing is being profiled. Sections may nest; an outer one's time and bytes include the inner one's.
    public static long begin() {
        if (!on || Thread.currentThread() != thread) return 0L;
        long token = Math.max(System.nanoTime(), lastToken + 1);
        lastToken = token;
        if (open < MAX_OPEN) {
            OPEN_TOKEN[open] = token;
            OPEN_BYTES[open] = ALLOCATED != null ? ALLOCATED.getAsLong() : 0L;
        }
        open++;
        return token;
    }

    public static void end(Stat s, long startedAt) {
        if (startedAt == 0L || !on || startedAt < resetAt) return;
        long bytes = ALLOCATED != null ? ALLOCATED.getAsLong() : 0L;
        COUNT[s.ordinal()]++;
        NANOS[s.ordinal()] += System.nanoTime() - startedAt;
        while (open > 0) {
            int top = --open;
            if (top >= MAX_OPEN) continue; // nested too deep to have been recorded
            if (OPEN_TOKEN[top] == startedAt) {
                BYTES[s.ordinal()] += bytes - OPEN_BYTES[top];
                return;
            }
        }
    }

    // Indexed by Stat.ordinal(). bytes stays zero where measuresAllocation is false.
    public static void snapshot(long[] counts, long[] nanos, long[] bytes) {
        System.arraycopy(COUNT, 0, counts, 0, STATS.length);
        System.arraycopy(NANOS, 0, nanos, 0, STATS.length);
        System.arraycopy(BYTES, 0, bytes, 0, STATS.length);
    }

    public static int size() {
        return STATS.length;
    }
}
