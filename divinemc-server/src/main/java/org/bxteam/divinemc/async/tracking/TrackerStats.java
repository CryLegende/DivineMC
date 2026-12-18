package org.bxteam.divinemc.async.tracking;

import net.minecraft.server.level.ServerLevel;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bxteam.divinemc.config.DivineConfig;
import org.jspecify.annotations.NullMarked;

/**
 * SkyHand: wall time of one world's parallel entity tracker, logged every {@code report-seconds}.
 * <p>
 * Only the world's tick thread writes and reads it.
 */
@NullMarked
public final class TrackerStats {
    private static final Logger LOGGER = LogManager.getLogger("Parallel Entity Tracker");

    private long windowStart = System.nanoTime();
    private int ticks;
    private long total;
    private long scan;
    private long apply;
    private long send;
    private long tickThread;
    private long max;
    private long entities;
    private long pairs;
    private long pairingChanges;
    private long tickThreadSends;
    private long pendingScan;
    private long pendingApply;
    private int pendingEntities;
    private long pendingPairs;
    private int pendingPairingChanges;

    public void scanned(final long scan, final long apply, final int entities, final long pairs, final int pairingChanges) {
        this.pendingScan = scan;
        this.pendingApply = apply;
        this.pendingEntities = entities;
        this.pendingPairs = pairs;
        this.pendingPairingChanges = pairingChanges;
    }

    public void sent(final ServerLevel level, final long send, final long tickThread, final int tickThreadSends) {
        this.add(level, this.pendingScan, this.pendingApply, send, tickThread, this.pendingEntities, this.pendingPairs, this.pendingPairingChanges, tickThreadSends);
        this.pendingScan = this.pendingApply = this.pendingPairs = 0L;
        this.pendingEntities = this.pendingPairingChanges = 0;
    }

    private void add(final ServerLevel level, final long scan, final long apply, final long send, final long tickThread,
                     final int entities, final long pairs, final int pairingChanges, final int tickThreadSends) {
        final long tick = scan + apply + send + tickThread;
        this.ticks++;
        this.total += tick;
        this.scan += scan;
        this.apply += apply;
        this.send += send;
        this.tickThread += tickThread;
        this.max = Math.max(this.max, tick);
        this.entities += entities;
        this.pairs += pairs;
        this.pairingChanges += pairingChanges;
        this.tickThreadSends += tickThreadSends;

        final int reportSeconds = DivineConfig.AsyncCategory.parallelTrackerReportSeconds;
        final long now = System.nanoTime();
        if (reportSeconds <= 0) {
            this.reset(now);
            return;
        }
        if (now - this.windowStart < reportSeconds * 1_000_000_000L) {
            return;
        }

        final double n = Math.max(1, this.ticks);
        LOGGER.info(String.format(java.util.Locale.ROOT,
            "Tracker of %s, last %d s: %.3f ms a tick (scan %.3f, pairing %.3f, sends %.3f, tick thread sends %.3f), max %.2f ms;"
                + " a tick: %.0f entities, %.0f entity-player checks, %.1f pairing changes, %.1f sends on the tick thread",
            level.getWorld().getName(), (now - this.windowStart) / 1_000_000_000L, this.total / n / 1e6, this.scan / n / 1e6,
            this.apply / n / 1e6, this.send / n / 1e6, this.tickThread / n / 1e6, this.max / 1e6, this.entities / n, this.pairs / n,
            this.pairingChanges / n, this.tickThreadSends / n));
        this.reset(now);
    }

    private void reset(final long now) {
        this.windowStart = now;
        this.ticks = 0;
        this.total = this.scan = this.apply = this.send = this.tickThread = this.max = 0L;
        this.entities = this.pairs = this.pairingChanges = this.tickThreadSends = 0L;
    }
}
