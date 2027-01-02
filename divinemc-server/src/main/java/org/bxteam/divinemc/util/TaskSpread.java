package org.bxteam.divinemc.util;

import java.util.HashMap;
import java.util.Map;

/**
 * Gives each plugin its own place within a period, so that the tasks several plugins run every second do not all run in the same
 * tick. The tasks of one plugin move together: two of them that go in step keep doing so.
 */
public final class TaskSpread {
    /** Shorter periods come back too often for their place to matter. */
    private static final long SHORTEST = 10L;
    /** A task that runs every hour is not put off by more than this. */
    private static final long LONGEST_SHIFT = 200L;
    /** Each new place falls in the widest gap left by the ones before it. */
    private static final double GOLDEN_RATIO = 0.6180339887498949D;

    private final Map<String, Double> places = new HashMap<>();

    /** Ticks by which the tasks of this plugin that run every {@code period} ticks are put off, always less than the period. */
    public synchronized long shift(final String plugin, final long period) {
        if (period < SHORTEST) {
            return 0L;
        }
        final double place = this.places.computeIfAbsent(plugin, name -> this.places.size() * GOLDEN_RATIO % 1D);
        return (long) (place * Math.min(period, LONGEST_SHIFT));
    }
}
