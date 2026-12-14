package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.systems.RenderSystem;
import net.tunamods.customglint.common.GlintProfiler;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL33;

/**
 * GPU time of a /glintprofile section, from a pair of OpenGL timestamp queries around it. The CPU sections time only
 * the calls that queue the work; a glow composite or a glint draw costs its time on the GPU, which shows only as frame
 * time. Results are read once a frame without waiting (poll stops at the first query not back yet) and land a few
 * frames late; one that comes back after the next scenario began is dropped (GlintProfiler.generation). One frame in
 * SAMPLE_EVERY is timed. Only while a run is on, render thread only.
 */
public final class GlintGpuTimer {
    private GlintGpuTimer() {}

    // Sections in flight. 8x8 GUI grids draw about 720 glint batches a frame and results lag 2-3 frames.
    private static final int SLOTS = 8192;
    private static int[] queries; // begin and end query of each slot, created on first use
    private static final GlintProfiler.Stat[] STAT = new GlintProfiler.Stat[SLOTS]; // null until the slot's end
    private static final int[] GENERATION = new int[SLOTS];
    private static final int[] OPENED = new int[SLOTS]; // the poll frame a slot was begun in
    private static int head, tail, frame;
    // A section still unended this many polls on (a draw that threw between its setup and clear) is skipped, so it
    // can't hold the ring.
    private static final int ABANDON_AFTER = 8;

    // Only one frame in this many is timed, and its results count this many times over. Two queries per glint draw,
    // and reading them back, cost the 8x8 GUI rows 0.4-0.5 ms a frame (720 draws; every 8x8 row rose by that much
    // between the suites before and after this timer came in, CPU glint.draw 1.90 to 2.24 ms). Sampled, the frames
    // the report's median comes from carry none of it, and the per-frame averages stay the same in expectation.
    private static final int SAMPLE_EVERY = 8;

    // 26.2 can run on Vulkan, where there is no GL context to query: the GPU rows stay empty there.
    private static Boolean openGl;

    private static boolean openGl() {
        if (openGl == null) openGl = !"Vulkan".equals(RenderSystem.getDevice().getDeviceInfo().backendName());
        return openGl;
    }

    // -1 when not profiling, not a sampled frame, or the ring is full; pass it to end either way.
    public static int begin() {
        if (!GlintProfiler.isOn() || frame % SAMPLE_EVERY != 0 || !RenderSystem.isOnRenderThread()) return -1;
        if (!openGl()) return -1;
        if (queries == null) {
            queries = new int[SLOTS * 2];
            GL15.glGenQueries(queries);
        }
        int next = (head + 1) % SLOTS;
        if (next == tail) {
            collect();
            if (next == tail) return -1;
        }
        int slot = head;
        head = next;
        STAT[slot] = null;
        OPENED[slot] = frame;
        GL33.glQueryCounter(queries[slot * 2], GL33.GL_TIMESTAMP);
        return slot;
    }

    public static void end(int slot, GlintProfiler.Stat stat) {
        if (slot < 0 || queries == null) return;
        GL33.glQueryCounter(queries[slot * 2 + 1], GL33.GL_TIMESTAMP);
        GENERATION[slot] = GlintProfiler.generation();
        STAT[slot] = stat;
    }

    // Once a frame (CustomGlintClientInit): adds every finished section, in order.
    public static void poll() {
        if (queries == null) return;
        frame++;
        collect();
    }

    // Apart from poll: a full ring collects mid-frame, and counting a frame there would end that frame's sampling.
    private static void collect() {
        while (tail != head) {
            GlintProfiler.Stat stat = STAT[tail];
            if (stat == null) {
                // its end isn't issued yet: a section still open, or one that never ended
                if (frame - OPENED[tail] < ABANDON_AFTER) break;
                tail = (tail + 1) % SLOTS;
                continue;
            }
            int end = queries[tail * 2 + 1];
            if (GL15.glGetQueryObjecti(end, GL15.GL_QUERY_RESULT_AVAILABLE) == 0) break;
            long nanos = GL33.glGetQueryObjecti64(end, GL15.GL_QUERY_RESULT)
                    - GL33.glGetQueryObjecti64(queries[tail * 2], GL15.GL_QUERY_RESULT);
            if (GENERATION[tail] == GlintProfiler.generation()) GlintProfiler.addTimed(stat, nanos * SAMPLE_EVERY, SAMPLE_EVERY);
            STAT[tail] = null;
            tail = (tail + 1) % SLOTS;
        }
    }
}
