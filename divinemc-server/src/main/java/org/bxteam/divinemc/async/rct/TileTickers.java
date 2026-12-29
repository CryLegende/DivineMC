package org.bxteam.divinemc.async.rct;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.bxteam.divinemc.block.TickerList;
import org.jspecify.annotations.NullMarked;

/**
 * The block entities of a level, kept by 8x8 chunk tile from one tick to the next: each one stays in the list of its tile,
 * in the level's order, until it is removed. Only the new ones are looked at every tick, where sorting them all again was
 * most of what block entities cost the level's thread. Used by the level's thread, except {@link Group#tickers} while the
 * regions tick: each list then belongs to the region that ticks it.
 */
@NullMarked
final class TileTickers {
    /** Each tile's list loses its removed tickers where it ticks, and at least once in this many ticks. */
    private static final int CLEANUP_TICKS = 20;
    private static final int LEVEL_CLEANUP_TICKS = 20;

    static final class Group {
        final long key;
        final ObjectArrayList<TickingBlockEntity> tickers = new ObjectArrayList<>();

        private Group(final long key) {
            this.key = key;
        }
    }

    private final Long2ObjectOpenHashMap<Group> byTile = new Long2ObjectOpenHashMap<>();
    private final ObjectArrayList<Group> groups = new ObjectArrayList<>();
    private int assigned;
    private int reorders = -1;
    private int cleanupCursor;

    ObjectArrayList<Group> groups() {
        return this.groups;
    }

    /** The tickers of a tile, or {@code none}. */
    ObjectArrayList<TickingBlockEntity> of(final long tile, final ObjectArrayList<TickingBlockEntity> none) {
        final Group group = this.byTile.get(tile);
        return group == null ? none : group.tickers;
    }

    void clear() {
        if (this.reorders == -1) {
            return;
        }
        this.byTile.clear();
        this.groups.clear();
        this.assigned = 0;
        this.reorders = -1;
        this.cleanupCursor = 0;
    }

    void update(final TickerList tickers, final int tick) {
        if (this.reorders != tickers.reorders() || this.assigned > tickers.size()) {
            this.clear();
            compact(tickers);
            this.reorders = tickers.reorders();
        }

        final Object[] raw = tickers.elements();
        long lastKey = 0L;
        Group group = null;
        for (int i = this.assigned, size = tickers.size(); i < size; i++) {
            final TickingBlockEntity ticker = (TickingBlockEntity) raw[i];
            final long key = ticker.skyhand$tileKey();
            if (group == null || key != lastKey) {
                lastKey = key;
                group = this.byTile.get(key);
                if (group == null) {
                    group = new Group(key);
                    this.byTile.put(key, group);
                    this.groups.add(group);
                }
            }
            group.tickers.add(ticker);
        }
        this.assigned = tickers.size();
        if (tick % LEVEL_CLEANUP_TICKS == 0) {
            // every ticker is in the list of its tile by now, and those lists keep the same ones in the same order
            compact(tickers);
            this.assigned = tickers.size();
            this.reorders = tickers.reorders();
        }

        for (int left = this.groups.size() / CLEANUP_TICKS + 1; left > 0 && !this.groups.isEmpty(); left--) {
            if (this.cleanupCursor >= this.groups.size()) {
                this.cleanupCursor = 0;
            }
            final Group cleaned = this.groups.get(this.cleanupCursor);
            compact(cleaned.tickers);
            if (!cleaned.tickers.isEmpty()) {
                this.cleanupCursor++;
                continue;
            }
            this.byTile.remove(cleaned.key);
            final Group last = this.groups.remove(this.groups.size() - 1);
            if (last != cleaned) {
                this.groups.set(this.cleanupCursor, last);
            }
        }
    }

    /** Takes the removed tickers out, the others keep their order. */
    private static void compact(final ObjectArrayList<TickingBlockEntity> tickers) {
        final Object[] raw = tickers.elements();
        final int size = tickers.size();
        int write = 0;
        for (int i = 0; i < size; i++) {
            final Object ticker = raw[i];
            if (((TickingBlockEntity) ticker).isRemoved()) {
                continue;
            }
            if (write != i) {
                raw[write] = ticker;
            }
            write++;
        }
        if (write != size) {
            tickers.removeElements(write, size);
        }
    }
}
