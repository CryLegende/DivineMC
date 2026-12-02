package org.bxteam.divinemc.async.rct;

import java.util.concurrent.atomic.LongAdder;

/**
 * How often scheduled ticks and block events ran per region, and why they did not: logged with the plugin guard report
 * (plugin-guard.report-minutes), so a server can tell whether the per-region keys actually take effect.
 */
public final class RegionTickStats {
    /** Level ticks whose due block or fluid ticks ran per region. */
    public static final LongAdder SCHEDULED_PARALLEL = new LongAdder();
    /** Level ticks run serially because a due tick lay outside every region. */
    public static final LongAdder SCHEDULED_SERIAL_OUTSIDE = new LongAdder();
    /** Level ticks run serially because a command block tick was due. */
    public static final LongAdder SCHEDULED_SERIAL_COMMAND = new LongAdder();
    /** Level ticks run serially because a plugin the guard keeps on one thread replaced the world's scheduled ticks. */
    public static final LongAdder SCHEDULED_SERIAL_GUARDED = new LongAdder();
    /** Level ticks whose block events ran per region. */
    public static final LongAdder EVENTS_PARALLEL = new LongAdder();
    /** Level ticks whose block events ran serially because one lay outside every region. */
    public static final LongAdder EVENTS_SERIAL_OUTSIDE = new LongAdder();
    /** Block events triggered by a region away from it while regions ran, run on the level thread afterwards. */
    public static final LongAdder EVENTS_LATE = new LongAdder();

    private RegionTickStats() {
    }

    /** One line for the periodic report, null when nothing ran per region and nothing fell back. */
    static String reportAndReset(final int minutes) {
        final long scheduledParallel = SCHEDULED_PARALLEL.sumThenReset();
        final long scheduledOutside = SCHEDULED_SERIAL_OUTSIDE.sumThenReset();
        final long scheduledCommand = SCHEDULED_SERIAL_COMMAND.sumThenReset();
        final long scheduledGuarded = SCHEDULED_SERIAL_GUARDED.sumThenReset();
        final long eventsParallel = EVENTS_PARALLEL.sumThenReset();
        final long eventsOutside = EVENTS_SERIAL_OUTSIDE.sumThenReset();
        final long eventsLate = EVENTS_LATE.sumThenReset();
        if (scheduledParallel + scheduledOutside + scheduledCommand + scheduledGuarded + eventsParallel + eventsOutside + eventsLate == 0) {
            return null;
        }
        return "Regions, last " + minutes + " min: scheduled ticks " + scheduledParallel + " per region, " + scheduledOutside
            + " serial (tick outside every region), " + scheduledCommand + " serial (command block), " + scheduledGuarded
            + " serial (ticks replaced by a guarded plugin); block events "
            + eventsParallel + " per region, " + eventsOutside + " serial (event outside every region), " + eventsLate
            + " run after their region";
    }
}
