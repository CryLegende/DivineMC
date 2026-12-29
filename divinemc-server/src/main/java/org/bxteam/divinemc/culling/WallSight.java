package org.bxteam.divinemc.culling;

import net.minecraft.util.Mth;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.jspecify.annotations.Nullable;

/**
 * Whether solid blocks stand between an eye and a box.
 *
 * <p>Rays go from the eye to points of the faces of the box turned towards it, half a block apart (more for one that is far: what an opening
 * shows of it is wider there): hardly anything a player would notice of it escapes them. They walk over maps of the solid blocks of each section, a bit per block, kept by the sections themselves
 * ({@code LevelChunkSection.skyhand$solid}) and shared by every player and every place he is looked from.
 *
 * <p>A block that stops a ray is most often part of a wall: the wall is kept, and what is wholly behind it from an eye is hidden without another
 * ray. It changes nothing to the answer.
 *
 * <p>Every doubt is on the side of "seen": a chunk that is not loaded, an eye inside a block, a box around the eye. Used by one thread at a
 * time.
 */
public final class WallSight {
    /** How far inside a face its points are taken: on the edge, they could be those of the next block. */
    private static final double INSET = 0.05;
    private static final double BETWEEN_POINTS = 0.5;
    /** Past this many blocks, points are twice further apart, and twice again past twice as many. */
    private static final double FAR = 32.0;
    private static final int KNOWN = 1024;

    /** Where the solid blocks are read. */
    @FunctionalInterface
    public interface Blocks {
        /** The solid blocks of a section, a bit each ({@code y << 8 | z << 4 | x}), null when its chunk is not loaded. */
        long @Nullable [] solid(int sectionX, int sectionY, int sectionZ);
    }

    private final long[] keys = new long[KNOWN];
    private final long[][] maps = new long[KNOWN][];
    private final int[] readAt = new int[KNOWN];
    private int reading;
    private Blocks blocks = (x, y, z) -> null;

    private double eyeX;
    private double eyeY;
    private double eyeZ;
    private int blockX;
    private int blockY;
    private int blockZ;
    private boolean eyeInSolid;

    /** How many walls are kept, and how far they are followed from the block that stopped a ray. */
    private static final int WALLS = 12;
    private static final int WALL_REACH = 8;

    /** Solid blocks only, from one corner to the other. */
    private static final class Wall {
        double minX;
        double minY;
        double minZ;
        double maxX;
        double maxY;
        double maxZ;
    }

    /** The last one that hid something first. */
    private final Wall[] walls = new Wall[WALLS];
    private int wallCount;

    /** To be called before each series of questions: what is known of the blocks is read again. */
    public void open(final Blocks blocks) {
        this.open(blocks, false);
    }

    /** @param sameWalls whether none of the solid blocks known until now can have changed: the walls found are still there */
    void open(final Blocks blocks, final boolean sameWalls) {
        this.blocks = blocks;
        this.reading++;
        if (!sameWalls) {
            this.wallCount = 0;
        }
    }

    public void lookFrom(final double x, final double y, final double z) {
        this.eyeX = x;
        this.eyeY = y;
        this.eyeZ = z;
        this.blockX = Mth.floor(x);
        this.blockY = Mth.floor(y);
        this.blockZ = Mth.floor(z);
        this.eyeInSolid = this.isSolid(this.blockX, this.blockY, this.blockZ);
    }

    /** Whether a part of this box can be seen from the eye. */
    public boolean sees(final double minX, final double minY, final double minZ, final double maxX, final double maxY, final double maxZ) {
        final boolean insideX = this.eyeX >= minX && this.eyeX <= maxX;
        final boolean insideY = this.eyeY >= minY && this.eyeY <= maxY;
        final boolean insideZ = this.eyeZ >= minZ && this.eyeZ <= maxZ;
        if (insideX && insideY && insideZ) {
            return true;
        }
        if (!this.eyeInSolid) {
            for (int i = 0; i < this.wallCount; i++) {
                if (this.hides(this.walls[i], minX, minY, minZ, maxX, maxY, maxZ)) {
                    this.first(i);
                    return false;
                }
            }
        }
        final double awayX = insideX ? 0.0 : Math.min(Math.abs(this.eyeX - minX), Math.abs(this.eyeX - maxX));
        final double awayY = insideY ? 0.0 : Math.min(Math.abs(this.eyeY - minY), Math.abs(this.eyeY - maxY));
        final double awayZ = insideZ ? 0.0 : Math.min(Math.abs(this.eyeZ - minZ), Math.abs(this.eyeZ - maxZ));
        final double awaySqr = awayX * awayX + awayY * awayY + awayZ * awayZ;
        final double between = awaySqr < FAR * FAR ? BETWEEN_POINTS : awaySqr < 4.0 * FAR * FAR ? 2.0 * BETWEEN_POINTS : 4.0 * BETWEEN_POINTS;
        if (!insideX) {
            final double x = this.eyeX < minX ? minX + INSET : maxX - INSET;
            final int alongY = steps(minY, maxY, between);
            final int alongZ = steps(minZ, maxZ, between);
            for (int i = 0; i <= alongY; i++) {
                final double y = point(minY, maxY, i, alongY);
                for (int j = 0; j <= alongZ; j++) {
                    if (this.seesPoint(x, y, point(minZ, maxZ, j, alongZ))) {
                        return true;
                    }
                }
            }
        }
        if (!insideZ) {
            final double z = this.eyeZ < minZ ? minZ + INSET : maxZ - INSET;
            final int alongX = steps(minX, maxX, between);
            final int alongY = steps(minY, maxY, between);
            for (int i = 0; i <= alongX; i++) {
                final double x = point(minX, maxX, i, alongX);
                for (int j = 0; j <= alongY; j++) {
                    if (this.seesPoint(x, point(minY, maxY, j, alongY), z)) {
                        return true;
                    }
                }
            }
        }
        if (!insideY) {
            final double y = this.eyeY < minY ? minY + INSET : maxY - INSET;
            final int alongX = steps(minX, maxX, between);
            final int alongZ = steps(minZ, maxZ, between);
            for (int i = 0; i <= alongX; i++) {
                final double x = point(minX, maxX, i, alongX);
                for (int j = 0; j <= alongZ; j++) {
                    if (this.seesPoint(x, y, point(minZ, maxZ, j, alongZ))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static int steps(final double min, final double max, final double between) {
        return Math.max(1, Mth.ceil((max - min - 2 * INSET) / between));
    }

    private static double point(final double min, final double max, final int step, final int steps) {
        return min + INSET + Math.max(0.0, max - min - 2 * INSET) * step / steps;
    }

    private boolean seesPoint(final double x, final double y, final double z) {
        if (!this.eyeInSolid && (this.wallCount > 0 && this.meets(this.walls[0], x, y, z) || this.wallCount > 1 && this.meets(this.walls[1], x, y, z))) {
            return false;
        }
        // what is inside a solid block shows nowhere
        return !this.isSolid(Mth.floor(x), Mth.floor(y), Mth.floor(z)) && this.isClear(x, y, z);
    }

    /** Whether the way from the eye to a point goes through a wall. */
    private boolean meets(final Wall wall, final double toX, final double toY, final double toZ) {
        return share(this.eyeX, toX, wall.minX, wall.maxX, this.eyeY, toY, wall.minY, wall.maxY, this.eyeZ, toZ, wall.minZ, wall.maxZ) > 1.0E-7;
    }

    /** Whether a box is wholly behind a wall. What a wall hides has no hollow: the corners of the box say it for all of it. */
    private boolean hides(final Wall wall, final double minX, final double minY, final double minZ, final double maxX, final double maxY, final double maxZ) {
        for (int corner = 0; corner < 8; corner++) {
            if (!this.meets(wall, (corner & 1) == 0 ? minX : maxX, (corner & 2) == 0 ? minY : maxY, (corner & 4) == 0 ? minZ : maxZ)) {
                return false;
            }
        }
        return true;
    }

    /** How much of the way from a point to another is within bounds, on the three axes at once. Not above 0 when none is. */
    private static double share(final double fromX, final double toX, final double minX, final double maxX, final double fromY, final double toY, final double minY, final double maxY,
                                final double fromZ, final double toZ, final double minZ, final double maxZ) {
        double enters = 0.0;
        double leaves = 1.0;
        final double x = toX - fromX;
        if (x == 0.0) {
            if (fromX <= minX || fromX >= maxX) {
                return 0.0;
            }
        } else {
            final double low = (minX - fromX) / x;
            final double high = (maxX - fromX) / x;
            enters = Math.max(enters, Math.min(low, high));
            leaves = Math.min(leaves, Math.max(low, high));
        }
        final double y = toY - fromY;
        if (y == 0.0) {
            if (fromY <= minY || fromY >= maxY) {
                return 0.0;
            }
        } else {
            final double low = (minY - fromY) / y;
            final double high = (maxY - fromY) / y;
            enters = Math.max(enters, Math.min(low, high));
            leaves = Math.min(leaves, Math.max(low, high));
        }
        final double z = toZ - fromZ;
        if (z == 0.0) {
            if (fromZ <= minZ || fromZ >= maxZ) {
                return 0.0;
            }
        } else {
            final double low = (minZ - fromZ) / z;
            final double high = (maxZ - fromZ) / z;
            enters = Math.max(enters, Math.min(low, high));
            leaves = Math.min(leaves, Math.max(low, high));
        }
        return leaves - enters;
    }

    private void first(final int at) {
        final Wall wall = this.walls[at];
        for (int i = at; i > 0; i--) {
            this.walls[i] = this.walls[i - 1];
        }
        this.walls[0] = wall;
    }

    /** Keeps the wall this solid block is part of, across the way of the ray it stopped. */
    private void keepWall(final int x, final int y, final int z, final double wayX, final double wayY, final double wayZ) {
        final boolean flat = wayY >= wayX && wayY >= wayZ;
        final boolean alongX = flat || wayZ > wayX;
        final boolean alongZ = flat || !alongX;
        int minX = x;
        int minY = y;
        int minZ = z;
        int maxX = x;
        int maxY = y;
        int maxZ = z;
        if (!flat) {
            while (maxY - y < WALL_REACH && this.allSolid(minX, maxY + 1, minZ, maxX, maxY + 1, maxZ)) {
                maxY++;
            }
            while (y - minY < WALL_REACH && this.allSolid(minX, minY - 1, minZ, maxX, minY - 1, maxZ)) {
                minY--;
            }
        }
        if (alongX) {
            while (maxX - x < WALL_REACH && this.allSolid(maxX + 1, minY, minZ, maxX + 1, maxY, maxZ)) {
                maxX++;
            }
            while (x - minX < WALL_REACH && this.allSolid(minX - 1, minY, minZ, minX - 1, maxY, maxZ)) {
                minX--;
            }
        }
        if (alongZ) {
            while (maxZ - z < WALL_REACH && this.allSolid(minX, minY, maxZ + 1, maxX, maxY, maxZ + 1)) {
                maxZ++;
            }
            while (z - minZ < WALL_REACH && this.allSolid(minX, minY, minZ - 1, maxX, maxY, minZ - 1)) {
                minZ--;
            }
        }
        final int last = Math.min(this.wallCount, WALLS - 1);
        final Wall wall = this.walls[last] == null ? this.walls[last] = new Wall() : this.walls[last];
        this.wallCount = last + 1;
        wall.minX = minX;
        wall.minY = minY;
        wall.minZ = minZ;
        wall.maxX = maxX + 1;
        wall.maxY = maxY + 1;
        wall.maxZ = maxZ + 1;
        this.first(last);
    }

    private boolean allSolid(final int minX, final int minY, final int minZ, final int maxX, final int maxY, final int maxZ) {
        for (int x = minX; x <= maxX; x++) {
            for (int y = minY; y <= maxY; y++) {
                for (int z = minZ; z <= maxZ; z++) {
                    if (!this.isSolid(x, y, z)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private boolean isSolid(final int x, final int y, final int z) {
        final long[] solid = this.section(x >> 4, y >> 4, z >> 4);
        return solid != null && isSet(solid, x, y, z);
    }

    private static boolean isSet(final long[] solid, final int x, final int y, final int z) {
        final int index = (y & 15) << 8 | (z & 15) << 4 | x & 15;
        return (solid[index >>> 6] & 1L << index) != 0L;
    }

    private long @Nullable [] section(final int x, final int y, final int z) {
        final long key = (x & 0x3FFFFFL) << 42 | (z & 0x3FFFFFL) << 20 | y & 0xFFFFFL;
        final int slot = (int) ((key * 0x9E3779B97F4A7C15L) >>> 54);
        if (this.readAt[slot] == this.reading && this.keys[slot] == key) {
            return this.maps[slot];
        }
        final long[] solid = this.blocks.solid(x, y, z);
        this.keys[slot] = key;
        this.maps[slot] = solid;
        this.readAt[slot] = this.reading;
        return solid;
    }

    /** Whether no solid block stands between the eye and a point, that of the point aside. */
    private boolean isClear(final double toX, final double toY, final double toZ) {
        final double deltaX = toX - this.eyeX;
        final double deltaY = toY - this.eyeY;
        final double deltaZ = toZ - this.eyeZ;
        final int stepX = deltaX > 0 ? 1 : -1;
        final int stepY = deltaY > 0 ? 1 : -1;
        final int stepZ = deltaZ > 0 ? 1 : -1;
        final double acrossX = deltaX == 0 ? Double.MAX_VALUE : Math.abs(1 / deltaX);
        final double acrossY = deltaY == 0 ? Double.MAX_VALUE : Math.abs(1 / deltaY);
        final double acrossZ = deltaZ == 0 ? Double.MAX_VALUE : Math.abs(1 / deltaZ);
        int x = this.blockX;
        int y = this.blockY;
        int z = this.blockZ;
        double nextX = deltaX == 0 ? Double.MAX_VALUE : (deltaX > 0 ? x + 1 - this.eyeX : this.eyeX - x) * acrossX;
        double nextY = deltaY == 0 ? Double.MAX_VALUE : (deltaY > 0 ? y + 1 - this.eyeY : this.eyeY - y) * acrossY;
        double nextZ = deltaZ == 0 ? Double.MAX_VALUE : (deltaZ > 0 ? z + 1 - this.eyeZ : this.eyeZ - z) * acrossZ;
        int sectionX = x >> 4;
        int sectionY = y >> 4;
        int sectionZ = z >> 4;
        long[] solid = this.section(sectionX, sectionY, sectionZ);
        // an eye inside a block sees out of it
        boolean out = false;
        for (int left = Math.abs(Mth.floor(toX) - x) + Math.abs(Mth.floor(toY) - y) + Math.abs(Mth.floor(toZ) - z); left > 0; left--) {
            if (solid == null) {
                return true;
            }
            if (solid == LevelChunkSection.SKYHAND$NOTHING_SOLID) {
                // nothing in this section: straight to where the ray leaves it
                final int moreX = stepX > 0 ? 15 - (x & 15) : x & 15;
                final int moreY = stepY > 0 ? 15 - (y & 15) : y & 15;
                final int moreZ = stepZ > 0 ? 15 - (z & 15) : z & 15;
                final double leaves = Math.min(nextX + moreX * acrossX, Math.min(nextY + moreY * acrossY, nextZ + moreZ * acrossZ));
                if (leaves >= 1.0) {
                    return true;
                }
                final int goneX = nextX < leaves ? Math.min(moreX, (int) ((leaves - nextX) / acrossX) + 1) : 0;
                final int goneY = nextY < leaves ? Math.min(moreY, (int) ((leaves - nextY) / acrossY) + 1) : 0;
                final int goneZ = nextZ < leaves ? Math.min(moreZ, (int) ((leaves - nextZ) / acrossZ) + 1) : 0;
                x += goneX * stepX;
                y += goneY * stepY;
                z += goneZ * stepZ;
                nextX += goneX * acrossX;
                nextY += goneY * acrossY;
                nextZ += goneZ * acrossZ;
                left -= goneX + goneY + goneZ;
                out = true;
                if (left <= 0) {
                    return true;
                }
            } else if (!isSet(solid, x, y, z)) {
                out = true;
            } else if (out) {
                this.keepWall(x, y, z, Math.abs(deltaX), Math.abs(deltaY), Math.abs(deltaZ));
                return false;
            }
            if (nextX < nextY && nextX < nextZ) {
                x += stepX;
                nextX += acrossX;
                if (x >> 4 != sectionX) {
                    sectionX = x >> 4;
                    solid = this.section(sectionX, sectionY, sectionZ);
                }
            } else if (nextY < nextZ) {
                y += stepY;
                nextY += acrossY;
                if (y >> 4 != sectionY) {
                    sectionY = y >> 4;
                    solid = this.section(sectionX, sectionY, sectionZ);
                }
            } else {
                z += stepZ;
                nextZ += acrossZ;
                if (z >> 4 != sectionZ) {
                    sectionZ = z >> 4;
                    solid = this.section(sectionX, sectionY, sectionZ);
                }
            }
        }
        return true;
    }

    /**
     * How much of the way from the eye to a point is free of solid blocks, from 0 to 1, stopping a little before the first one: how far a
     * player or his camera can go this way.
     */
    public double free(final double toX, final double toY, final double toZ) {
        final double deltaX = toX - this.eyeX;
        final double deltaY = toY - this.eyeY;
        final double deltaZ = toZ - this.eyeZ;
        final double length = Math.sqrt(deltaX * deltaX + deltaY * deltaY + deltaZ * deltaZ);
        if (length < 1.0E-3) {
            return 0.0;
        }
        for (double at = 0.1; at < length + 0.1; at += 0.1) {
            final double share = Math.min(1.0, at / length);
            if (this.isSolid(Mth.floor(this.eyeX + deltaX * share), Mth.floor(this.eyeY + deltaY * share), Mth.floor(this.eyeZ + deltaZ * share))) {
                return Math.max(0.0, (at - 0.25) / length);
            }
        }
        return 1.0;
    }
}
