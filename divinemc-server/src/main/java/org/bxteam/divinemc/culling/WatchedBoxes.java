package org.bxteam.divinemc.culling;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import org.bukkit.plugin.Plugin;
import org.bxteam.divinemc.visibility.HiddenBoxes;
import org.jspecify.annotations.Nullable;

/** The boxes a plugin watches for a player: given by the plugin on any thread, looked at by the passes of his {@link PlayerCullTracker}. */
final class WatchedBoxes implements HiddenBoxes {
    private static final Box[] NONE = new Box[0];
    private static final int[] NOTHING = new int[0];

    static final class Box {
        final double minX;
        final double minY;
        final double minZ;
        final double maxX;
        final double maxY;
        final double maxZ;
        final int id;
        volatile boolean hidden;
        // used by the passes only: seen until then, and looked at once already
        long seenUntil;
        boolean looked;

        Box(final int id, final double minX, final double minY, final double minZ, final double maxX, final double maxY, final double maxZ) {
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
            this.id = id;
        }

        double distanceSqr(final double x, final double y, final double z) {
            final double awayX = Math.max(0.0, Math.max(this.minX - x, x - this.maxX));
            final double awayY = Math.max(0.0, Math.max(this.minY - y, y - this.maxY));
            final double awayZ = Math.max(0.0, Math.max(this.minZ - z, z - this.maxZ));
            return awayX * awayX + awayY * awayY + awayZ * awayZ;
        }
    }

    final Plugin plugin;
    private final Int2ObjectOpenHashMap<Box> boxes = new Int2ObjectOpenHashMap<>();
    // the same boxes for the passes, null when it is to be made again
    private Box @Nullable [] all = NONE;
    // the ids of those that changed since the plugin last asked
    private final IntOpenHashSet changed = new IntOpenHashSet();

    WatchedBoxes(final Plugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public synchronized void watch(final int id, final double minX, final double minY, final double minZ, final double maxX, final double maxY, final double maxZ) {
        this.dropped(this.boxes.put(id, new Box(id, minX, minY, minZ, maxX, maxY, maxZ)));
    }

    @Override
    public synchronized void forget(final int id) {
        this.dropped(this.boxes.remove(id));
    }

    @Override
    public synchronized void forgetAll() {
        this.boxes.clear();
        this.all = NONE;
        this.changed.clear();
    }

    private void dropped(final @Nullable Box box) {
        this.all = null;
        if (box != null && box.hidden) {
            this.changed.add(box.id);
        }
    }

    @Override
    public synchronized boolean isHidden(final int id) {
        final Box box = this.boxes.get(id);
        return box != null && box.hidden;
    }

    @Override
    public synchronized int[] takeChanged() {
        if (this.changed.isEmpty()) {
            return NOTHING;
        }
        final int[] changed = this.changed.toIntArray();
        this.changed.clear();
        return changed;
    }

    /** The boxes to look at in a pass. */
    synchronized Box[] all() {
        Box[] all = this.all;
        if (all == null) {
            this.all = all = this.boxes.values().toArray(NONE);
        }
        return all;
    }

    /** What a pass found of a box. */
    synchronized void found(final Box box, final boolean hidden) {
        if (box.hidden != hidden) {
            box.hidden = hidden;
            if (this.boxes.get(box.id) == box) {
                this.changed.add(box.id);
            }
        }
    }

    /** Everything is seen again: the server no longer looks through walls. */
    void release() {
        for (final Box box : this.all()) {
            this.found(box, false);
            box.looked = false;
        }
    }
}
