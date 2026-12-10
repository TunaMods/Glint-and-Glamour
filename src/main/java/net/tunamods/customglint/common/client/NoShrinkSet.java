package net.tunamods.customglint.common.client;

import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;

/**
 * An open-addressing identity set that keeps the table it grew to. fastutil halves the table as removals empty it, so
 * a set filled and emptied every frame (BufferSource.startedBuffers: every glint type a world batch starts, then one
 * remove per type at the batch end) climbs and comes back down the whole ladder of table sizes each time, an array a
 * step.
 */
public final class NoShrinkSet<K> extends ReferenceOpenHashSet<K> {
    @Override
    protected void rehash(int newN) {
        if (newN > n) super.rehash(newN);
    }
}
