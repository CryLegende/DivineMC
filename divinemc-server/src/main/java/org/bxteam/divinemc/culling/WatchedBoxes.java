package org.bxteam.divinemc.culling;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.plugin.Plugin;
import org.bxteam.divinemc.visibility.HiddenBoxes;
import org.jspecify.annotations.Nullable;

/** The boxes a plugin watches for a player: given by the plugin on any thread, looked at by the passes of his {@link PlayerCullTracker}. */
final class WatchedBoxes implements HiddenBoxes {
    private static final Box[] NONE = new Box[0];
    private static final int[] NOTHING = new int[0];
    /** Blocks: what moves less is where it was. */
    private static final double SAME_PLACE = 0.2;
    private static final double MOST_AHEAD = 2.0;
    /** Blocks: something is always seen of what is larger. */
    private static final double LARGEST = 64.0;

    static final class Box {
        final double minX;
        final double minY;
        final double minZ;
        final double maxX;
        final double maxY;
        final double maxZ;
        final int id;
        /** What it moves with, null for a box that stays where it is: its bounds are then those of the world. */
        final @Nullable Entity entity;
        volatile boolean hidden;
        // used by the passes only: seen until then, looked at once already, and where the entity was then
        long seenUntil;
        boolean looked;
        double lookedX;
        double lookedY;
        double lookedZ;
        // where it is in this pass, and how far it may be from there once the player is shown it
        double x;
        double y;
        double z;
        double ahead;
        private double lastX;
        private double lastY;
        private double lastZ;
        private long placedAt;

        Box(final int id, final @Nullable Entity entity, final double minX, final double minY, final double minZ, final double maxX, final double maxY, final double maxZ) {
            this.minX = minX;
            this.minY = minY;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxY = maxY;
            this.maxZ = maxZ;
            this.id = id;
            this.entity = entity;
        }

        /**
         * Finds out where it is.
         *
         * @param delay how long what a pass finds takes to reach the player, in seconds
         * @return whether it is where it was when it was last looked for
         */
        boolean place(final long now, final double delay) {
            final Entity entity = this.entity;
            if (entity == null) {
                return this.looked;
            }
            this.x = entity.getX();
            this.y = entity.getY();
            this.z = entity.getZ();
            final long since = now - this.placedAt;
            final double moved = Math.sqrt(Mth.square(this.x - this.lastX) + Mth.square(this.y - this.lastY) + Mth.square(this.z - this.lastZ));
            this.ahead = since <= 0L ? 0.0 : Math.min(MOST_AHEAD, moved * 1000.0 / since * delay);
            this.lastX = this.x;
            this.lastY = this.y;
            this.lastZ = this.z;
            this.placedAt = now;
            if (this.looked && Math.abs(this.x - this.lookedX) < SAME_PLACE && Math.abs(this.y - this.lookedY) < SAME_PLACE && Math.abs(this.z - this.lookedZ) < SAME_PLACE) {
                return true;
            }
            this.lookedX = this.x;
            this.lookedY = this.y;
            this.lookedZ = this.z;
            return false;
        }

        boolean isTooLarge() {
            return this.maxX - this.minX > LARGEST || this.maxY - this.minY > LARGEST || this.maxZ - this.minZ > LARGEST;
        }

        double distanceSqr(final double x, final double y, final double z) {
            final double awayX = Math.max(0.0, Math.max(this.x + this.minX - x, x - this.x - this.maxX));
            final double awayY = Math.max(0.0, Math.max(this.y + this.minY - y, y - this.y - this.maxY));
            final double awayZ = Math.max(0.0, Math.max(this.z + this.minZ - z, z - this.z - this.maxZ));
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
        this.dropped(this.boxes.put(id, new Box(id, null, minX, minY, minZ, maxX, maxY, maxZ)));
    }

    @Override
    public synchronized void follow(final int id, final org.bukkit.entity.Entity entity, final double minX, final double minY, final double minZ, final double maxX, final double maxY, final double maxZ) {
        this.dropped(this.boxes.put(id, new Box(id, ((CraftEntity) entity).getHandle(), minX, minY, minZ, maxX, maxY, maxZ)));
    }

    @Override
    public synchronized void move(final int id, final double minX, final double minY, final double minZ, final double maxX, final double maxY, final double maxZ) {
        final Box before = this.boxes.get(id);
        if (before != null) {
            final Box box = new Box(id, before.entity, minX, minY, minZ, maxX, maxY, maxZ);
            box.hidden = before.hidden;
            box.seenUntil = before.seenUntil;
            this.boxes.put(id, box);
            this.all = null;
        }
    }

    @Override
    public synchronized void forget(final int id) {
        this.dropped(this.boxes.remove(id));
    }

    private void dropped(final @Nullable Box box) {
        this.all = null;
        if (box != null && box.hidden) {
            this.changed.add(box.id);
        }
    }

    @Override
    public synchronized void forgetAll() {
        this.boxes.clear();
        this.all = NONE;
        this.changed.clear();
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
