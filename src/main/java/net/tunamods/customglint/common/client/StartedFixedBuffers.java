package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;

import java.util.AbstractSet;
import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * The fixed types of the main buffer source that have a batch to end, in fixed-buffer order, for
 * BufferSource.endBatch(). Vanilla asks every fixed type in turn, and each ask is a map remove whether the type has
 * drawn or not. A GUI ends the batch after every item, and every glint layer and color on screen is a fixed type: 90
 * icons of 8 layers left 745 of them, 67,000 asks a frame to end two or three batches each time (a third of the
 * render thread's samples in that scene on 1.20.1, JFR, 2026-12-10). The started map holds the few that matter, so
 * they are ended in the order the walk would have reached them.
 *
 * <p>Anything unexpected hands vanilla's own key set back: another source, more started types than fit, a fixed map
 * that changed under the index, or a walk already in progress. Render thread only.
 */
public final class StartedFixedBuffers {
    private StartedFixedBuffers() {}

    private static final int MAX_STARTED = 64;

    // each fixed type's place in the fixed map, as of the map, size and version the indexed* fields hold
    private static final Reference2IntOpenHashMap<RenderType> ORDER = new Reference2IntOpenHashMap<>();
    private static Map<RenderType, ByteBufferBuilder> indexed;
    private static int indexedSize = -1, indexedVersion = -1;

    static { ORDER.defaultReturnValue(-1); }

    // Bumped by CustomGlintRenderer whenever it puts a builder into a fixed map or takes one out; a change by
    // anything else shows as a size change or as a started fixed type the index doesn't hold.
    private static int version;

    static void fixedChanged() { version++; }

    // A walk that threw never reached its end; cleared at frame start.
    static void beginFrame() { walking = false; }

    private static boolean walking;
    private static final RenderType[] STARTED = new RenderType[MAX_STARTED];
    private static final int[] STARTED_ORDER = new int[MAX_STARTED];
    private static int startedCount;

    private static final Set<RenderType> VIEW = new AbstractSet<>() {
        @Override public int size() { return startedCount; }
        @Override public Iterator<RenderType> iterator() {
            walking = true;
            WALK.at = 0;
            return WALK;
        }
    };

    private static final class Walk implements Iterator<RenderType> {
        int at;
        @Override public boolean hasNext() {
            if (at < startedCount) return true;
            walking = false;
            return false;
        }
        @Override public RenderType next() {
            if (at >= startedCount) throw new NoSuchElementException();
            return STARTED[at++];
        }
    }

    private static final Walk WALK = new Walk();

    /** What endBatch() should walk in place of {@code fixed.keySet()}. */
    public static Set<RenderType> of(Map<RenderType, ByteBufferBuilder> fixed, Map<RenderType, BufferBuilder> started) {
        if (walking || fixed != mainFixed()) return fixed.keySet();
        int n = started.size();
        if (n == 0) return Collections.emptySet();
        if (n > MAX_STARTED) return fixed.keySet();
        if (indexed != fixed || indexedSize != fixed.size() || indexedVersion != version) index(fixed);
        int count = 0;
        for (RenderType type : started.keySet()) {
            // a started type the fixed map doesn't hold is one the walk wouldn't end either
            if (!fixed.containsKey(type)) continue;
            int order = ORDER.getInt(type);
            if (order < 0) {
                index(fixed);
                order = ORDER.getInt(type);
                if (order < 0) return fixed.keySet();
            }
            int at = count++;
            for (; at > 0 && STARTED_ORDER[at - 1] > order; at--) {
                STARTED[at] = STARTED[at - 1];
                STARTED_ORDER[at] = STARTED_ORDER[at - 1];
            }
            STARTED[at] = type;
            STARTED_ORDER[at] = order;
        }
        startedCount = count;
        return count == 0 ? Collections.emptySet() : VIEW;
    }

    // The main source's fixed map: the one the game's RenderBuffers holds now. Not fixedBufferRegistry, which is the
    // map of whichever RenderBuffers was built last, and another mod may build one of its own.
    private static Map<RenderType, ByteBufferBuilder> mainFixed() {
        return Minecraft.getInstance().renderBuffers().bufferSource().fixedBuffers;
    }

    private static void index(Map<RenderType, ByteBufferBuilder> fixed) {
        ORDER.clear();
        int order = 0;
        for (RenderType type : fixed.keySet()) ORDER.put(type, order++);
        indexed = fixed;
        indexedSize = fixed.size();
        indexedVersion = version;
    }
}
