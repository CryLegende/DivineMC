package org.bxteam.divinemc.util.collections;

import ca.spottedleaf.concurrentutil.collection.iterator.BaseLongIterator;
import ca.spottedleaf.concurrentutil.map.concurrent.longs.ConcurrentChainedLong2ReferenceHashTable;
import it.unimi.dsi.fastutil.longs.AbstractLongSet;
import it.unimi.dsi.fastutil.longs.LongIterator;

/**
 * SkyHand: a set of longs whose reads take no lock, backed by the concurrent chained table Moonrise uses for its chunk
 * holders. For sets that every tick thread reads many times per tick (is this chunk ticking?) while the chunk system writes
 * them now and then: a synchronized set made those reads wait for each other.
 */
public final class ConcurrentLongSet extends AbstractLongSet {
    private final ConcurrentChainedLong2ReferenceHashTable<Boolean> table =
        ConcurrentChainedLong2ReferenceHashTable.createWithCapacity(ConcurrentChainedLong2ReferenceHashTable.defaultCapacity(), 0.25f);

    @Override
    public boolean contains(final long key) {
        return this.table.containsKey(key);
    }

    @Override
    public boolean add(final long key) {
        return this.table.putIfAbsent(key, Boolean.TRUE) == null;
    }

    @Override
    public boolean remove(final long key) {
        return this.table.remove(key) != null;
    }

    @Override
    public int size() {
        return this.table.size();
    }

    @Override
    public boolean isEmpty() {
        return this.table.isEmpty();
    }

    @Override
    public void clear() {
        this.table.clear();
    }

    @Override
    public LongIterator iterator() {
        final BaseLongIterator keys = this.table.keyIterator();
        return new LongIterator() {
            @Override
            public boolean hasNext() {
                return keys.hasNext();
            }

            @Override
            public long nextLong() {
                return keys.nextLong();
            }

            @Override
            public void remove() {
                keys.remove();
            }
        };
    }
}
