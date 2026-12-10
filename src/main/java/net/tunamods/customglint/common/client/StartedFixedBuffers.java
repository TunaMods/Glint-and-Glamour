package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.vertex.BufferBuilder;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderType;

import java.util.AbstractSet;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;

/**
 * The fixed types of the main buffer source that have a batch to end, in fixed-buffer order, for
 * BufferSource.endBatch(). Vanilla asks every fixed type in turn, and each ask is a map lookup, an Optional compare and
 * a set remove whether the type has drawn or not. A GUI ends the batch after every item, and every glint layer and
 * color on screen is a fixed type: 90 icons of 8 layers left 748 of them, 67,000 asks a frame to end two or three
 * batches each time, a third of the render thread's samples in that scene (JFR, 2026-12-10). The started set is the
 * few that matter, so they are looked up by builder and ended in the order the walk would have reached them.
 *
 * <p>Anything unexpected hands vanilla's own key set back: another source, more started builders than fit, two
 * fixed types on one builder, a fixed map that changed under the index, or a walk already in progress. Render thread
 * only.
 */
public final class StartedFixedBuffers {
    private StartedFixedBuffers() {}

    private static final int MAX_STARTED = 64;

    private static final class Slot {
        final RenderType type;
        final int order;
        Slot(RenderType type, int order) { this.type = type; this.order = order; }
    }

    // each fixed builder's type and place in the fixed map, for the map and state `indexed*` name
    private static final Map<BufferBuilder, Slot> INDEX = new IdentityHashMap<>();
    private static Map<RenderType, BufferBuilder> indexed;
    private static int indexedSize = -1, indexedVersion = -1;

    // Bumped by CustomGlintRenderer whenever it puts a builder into a fixed map or takes one out; a change by
    // anything else shows as a size change or as a started builder the index doesn't hold.
    private static int version;

    static void fixedChanged() { version++; }

    // A walk that threw never reached its end; cleared at frame start.
    static void beginFrame() { walking = false; }

    private static boolean walking;
    private static final Slot[] STARTED = new Slot[MAX_STARTED];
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
            return STARTED[at++].type;
        }
    }

    private static final Walk WALK = new Walk();

    /** What endBatch() should walk in place of {@code fixed.keySet()}. {@code shared} is the source's own builder,
     *  which no fixed type ends. */
    public static Set<RenderType> of(Map<RenderType, BufferBuilder> fixed, Set<BufferBuilder> started,
                                     BufferBuilder shared) {
        if (walking || fixed != mainFixed()) return fixed.keySet();
        int n = started.size();
        if (n == 0) return Collections.emptySet();
        if (n > MAX_STARTED) return fixed.keySet();
        if (indexed != fixed || indexedSize != fixed.size() || indexedVersion != version) {
            index(fixed);
            STRANGERS.clear();
        }
        if (ambiguous) return fixed.keySet();
        int count = 0;
        for (BufferBuilder builder : started) {
            if (builder == shared || STRANGERS.contains(builder)) continue;
            Slot slot = INDEX.get(builder);
            if (slot == null) {
                // No fixed type holds this builder as the map stands, so the walk couldn't end it either: one a mod
                // ended itself, or whose type has left the map. The map is read once more to be sure of that.
                index(fixed);
                if (ambiguous) return fixed.keySet();
                slot = INDEX.get(builder);
                if (slot == null) {
                    STRANGERS.add(builder);
                    continue;
                }
            }
            if (fixed.get(slot.type) != builder) {
                indexedSize = -1; // read the map again next time
                return fixed.keySet();
            }
            int at = count++;
            for (; at > 0 && STARTED[at - 1].order > slot.order; at--) STARTED[at] = STARTED[at - 1];
            STARTED[at] = slot;
        }
        startedCount = count;
        return count == 0 ? Collections.emptySet() : VIEW;
    }

    // The main source's fixed map: the one the game's RenderBuffers holds now. Not fixedBufferRegistry, which is the
    // map of whichever RenderBuffers was built last, and another mod may build one of its own.
    private static Map<RenderType, BufferBuilder> mainFixed() {
        return Minecraft.getInstance().renderBuffers().fixedBuffers;
    }

    // Two fixed types on one builder: the builder alone doesn't say which of them began it, so the walk is vanilla's.
    private static boolean ambiguous;

    // Started builders found in no fixed type since the map last changed, so a walk doesn't read the map again for them.
    private static final Set<BufferBuilder> STRANGERS = Collections.newSetFromMap(new IdentityHashMap<>());

    private static void index(Map<RenderType, BufferBuilder> fixed) {
        INDEX.clear();
        ambiguous = false;
        int order = 0;
        for (Map.Entry<RenderType, BufferBuilder> e : fixed.entrySet()) {
            if (INDEX.put(e.getValue(), new Slot(e.getKey(), order++)) != null) ambiguous = true;
        }
        indexed = fixed;
        indexedSize = fixed.size();
        indexedVersion = version;
    }
}
