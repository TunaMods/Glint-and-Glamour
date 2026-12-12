package net.tunamods.customglint.common.client;

import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;

/**
 * An open-addressing map that keeps the table it grew to. fastutil halves the table as removals empty it, so a map
 * filled and emptied every frame (BufferSource.startedBuilders: every glint type a world batch starts, then one remove
 * per type at the batch end) climbed and came back down the whole ladder of table sizes each time, two arrays a step.
 * Linked, so walking the few entries it holds (StartedFixedBuffers) doesn't scan the grown table.
 */
public final class NoShrinkMap<K, V> extends Object2ObjectLinkedOpenHashMap<K, V> {
    @Override
    protected void rehash(int newN) {
        if (newN > n) super.rehash(newN);
    }
}
