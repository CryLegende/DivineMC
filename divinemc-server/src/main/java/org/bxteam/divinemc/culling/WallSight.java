package org.bxteam.divinemc.culling;

import net.minecraft.util.Mth;
import org.jspecify.annotations.Nullable;

/**
 * Whether solid blocks stand between an eye and a box.
 *
 * <p>Rays go from the eye to points of the faces of the box turned towards it, half a block apart: hardly anything a player would notice of it
 * escapes them. They walk over maps of the solid blocks of each section, a bit per block, kept by the sections themselves
 * ({@code LevelChunkSection.skyhand$solid}) and shared by every player and every place he is looked from.
 *
 * <p>Every doubt is on the side of "seen": a chunk that is not loaded, an eye inside a block, a box around the eye. Used by one thread at a
 * time.
 */
public final class WallSight {
    /** How far inside a face its points are taken: on the edge, they could be those of the next block. */
    private static final double INSET = 0.05;
    private static final double BETWEEN_POINTS = 0.5;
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

    /** To be called before each series of questions: what is known of the blocks is read again. */
    public void open(final Blocks blocks) {
        this.blocks = blocks;
        this.reading++;
    }

    public void lookFrom(final double x, final double y, final double z) {
        this.eyeX = x;
        this.eyeY = y;
        this.eyeZ = z;
        this.blockX = Mth.floor(x);
        this.blockY = Mth.floor(y);
        this.blockZ = Mth.floor(z);
    }

    /** Whether a part of this box can be seen from the eye. */
    public boolean sees(final double minX, final double minY, final double minZ, final double maxX, final double maxY, final double maxZ) {
        final boolean insideX = this.eyeX >= minX && this.eyeX <= maxX;
        final boolean insideY = this.eyeY >= minY && this.eyeY <= maxY;
        final boolean insideZ = this.eyeZ >= minZ && this.eyeZ <= maxZ;
        if (insideX && insideY && insideZ) {
            return true;
        }
        if (!insideX) {
            final double x = this.eyeX < minX ? minX + INSET : maxX - INSET;
            final int alongY = steps(minY, maxY);
            final int alongZ = steps(minZ, maxZ);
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
            final int alongX = steps(minX, maxX);
            final int alongY = steps(minY, maxY);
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
            final int alongX = steps(minX, maxX);
            final int alongZ = steps(minZ, maxZ);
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

    private static int steps(final double min, final double max) {
        return Math.max(1, Mth.ceil((max - min - 2 * INSET) / BETWEEN_POINTS));
    }

    private static double point(final double min, final double max, final int step, final int steps) {
        return min + INSET + Math.max(0.0, max - min - 2 * INSET) * step / steps;
    }

    private boolean seesPoint(final double x, final double y, final double z) {
        // what is inside a solid block shows nowhere
        return !this.isSolid(Mth.floor(x), Mth.floor(y), Mth.floor(z)) && this.isClear(x, y, z);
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
            if (!isSet(solid, x, y, z)) {
                out = true;
            } else if (out) {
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
