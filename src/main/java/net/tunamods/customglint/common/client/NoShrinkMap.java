package net.tunamods.customglint.common.client;

import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;

/**
 * An open-addressing map that keeps the table it grew to. fastutil halves the table as removals empty it, so a map
 * filled and emptied every frame (BufferSource.startedBuilders: every glint type a world batch starts, then one remove
 * per type at the batch end) climbed and came back down the whole ladder of table sizes each time, two arrays a step.
 */
public final class NoShrinkMap<K, V> extends Object2ObjectOpenHashMap<K, V> {
    @Override
    protected void rehash(int newN) {
        if (newN > n) super.rehash(newN);
    }
}
