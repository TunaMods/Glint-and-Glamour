package net.tunamods.customglint.common;

import com.sun.management.ThreadMXBean;

import javax.annotation.Nullable;
import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Counters and timers for the glint and glow render paths, read by the client's {@code /glintprofile} command.
 * Off unless a profile run is in progress, and then every hook costs one static boolean test.
 *
 * <p>Server-safe (plain Java), so {@link CustomGlint} can count its own reads and writes. Only the thread that
 * started the run is counted: in single player the integrated server reads and writes glint NBT too, and those
 * calls are no part of a frame.
 */
public final class GlintProfiler {
    private GlintProfiler() {}

    public enum Stat {
        READ_CACHED("nbt.readCached", false),
        READ_PARSE("nbt.parse", false),
        READ_UNCACHED("nbt.read", false),
        NBT_WRITE("nbt.write", false),
        ITEM_RENDER("item.render", false),
        ITEM_GLINT("item.glint", true),
        ITEM_PACK_GLINT("item.packGlint", true),
        ITEM_GLOW_CAPTURE("item.glowCapture", true),
        TRIM_TINT("item.trimTint", false),
        GNETUM_CALL("item.gnetumCall", false),
        // wide sections, to place allocation no narrower one covers: the whole level render, every living
        // entity render (ours and vanilla's work alike), every vanilla armor piece
        LEVEL_RENDER("frame.level", true),
        ENTITY_RENDER("entity.render", true),
        ARMOR_PIECE("armor.piece", true),
        ENTITY_RESOLVE("entity.resolve", false),
        ENTITY_GLINT("entity.glint", true),
        ARMOR_GLINT("armor.glint", true),
        MODEL_GLOW_CAPTURE("model.glowCapture", true),
        // compat: our work around each mod's own draw, by mod (the shared glint fan-out inside it included)
        COMPAT_ARTIFACTS("compat.artifacts", true),
        COMPAT_ELYTRASLOT("compat.elytraslot", true),
        COMPAT_EPICFIGHT("compat.epicfight", true),
        COMPAT_EPICKNIGHTS("compat.epicknights", true),
        COMPAT_GECKOLIB("compat.geckolib", true),
        COMPAT_ICEANDFIRE("compat.iceandfire", true),
        COMPAT_IMMERSIVE_ARMORS("compat.immersivearmors", true),
        COMPAT_MEKANISM("compat.mekanism", true),
        COMPAT_BACKPACKS("compat.backpacks", true),
        FANOUT_LAYERS("glint.layerBuffers", false),
        RT_BUILD("rt.build", false),
        FIXED_PUT("buffer.fixedPut", false),
        FIXED_REMOVE("buffer.fixedRemove", false),
        BUILDER_ALLOC("buffer.nativeAlloc", false),
        BUILDER_FREE("buffer.nativeFree", false),
        TINT_UPLOAD("texture.tintUpload", true),
        // one glint batch drawn: the program and state set up, the vertices uploaded, the draw call
        GLINT_DRAW("glint.draw", true),
        CHROMA_BAKE("chromatic.bake", true),
        GLOW_JOB("glow.job", false),
        // primitives dropped from model silhouettes before replay, their texture area fully transparent
        GLOW_CULLED("glow.culledPrims", false),
        GLOW_DRAIN_GUI("glow.drainGui", true),
        GLOW_DRAIN_WORLD("glow.drainWorld", true),
        GLOW_COMPOSITE_PASS("glow.compositePass", false),
        GLOW_ROW_SCAN("glow.rowScan", false),
        GL_QUERY("gl.stateQuery", true),
        ALPHA_CLEAR("gl.alphaClear", false),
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

    // A per-thread JVM counter, tens of nanoseconds a read with no allocation.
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
    // of its kind (a passenger, an entity drawn inside a screen) or a hook fired twice (the SRG and the named
    // inject both resolve in a dev run) is timed once.
    public static void enter(Stat s) {
        if (Thread.currentThread() != thread) return;
        if (WIDE_DEPTH[s.ordinal()]++ == 0) WIDE_TOKEN[s.ordinal()] = begin();
    }

    public static void exit(Stat s) {
        if (Thread.currentThread() != thread) return;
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
        resetAt = Math.max(System.nanoTime(), lastToken + 1);
        lastToken = resetAt;
    }

    // A section begun before the last reset ends after it with time from the run before: end drops it.
    private static long resetAt;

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
