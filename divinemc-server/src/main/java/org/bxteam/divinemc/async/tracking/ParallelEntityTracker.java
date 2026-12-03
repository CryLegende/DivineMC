package org.bxteam.divinemc.async.tracking;

import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.misc.NearbyPlayers;
import ca.spottedleaf.moonrise.common.util.TickThread;
import ca.spottedleaf.moonrise.patches.chunk_system.entity.ChunkSystemEntity;
import ca.spottedleaf.moonrise.patches.entity_tracker.EntityTrackerEntity;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bxteam.divinemc.config.DivineConfig;
import org.bxteam.divinemc.util.NamedAgnosticThreadFactoryAffinity;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.bxteam.divinemc.config.DivineConfig.GuruMode.parallelEntityTrackerAffinity;

public class ParallelEntityTracker {
    private static final String THREAD_PREFIX = "Parallel Entity Tracker";
    private static final Logger LOGGER = LogManager.getLogger(THREAD_PREFIX);
    private static final int MIN_BATCH_SIZE = 64;
    private static final int SLICE_SIZE = 16; // SkyHand - Balanced tracker phases

    public static final ThreadPoolExecutor TRACKER_EXECUTOR = DivineConfig.AsyncCategory.parallelTrackerEnabled ? newPool() : null;

    private static ThreadPoolExecutor newPool() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
            DivineConfig.AsyncCategory.parallelTrackerThreads, DivineConfig.AsyncCategory.parallelTrackerThreads,
            DivineConfig.AsyncCategory.parallelTrackerKeepalive, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            new NamedAgnosticThreadFactoryAffinity<>(THREAD_PREFIX, TickThread::new,
                Thread.NORM_PRIORITY - 2, parallelEntityTrackerAffinity
            ),
            new ThreadPoolExecutor.CallerRunsPolicy()
        );
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    public record ScanResult(ChunkMap.TrackedEntity tracker, @Nullable List<ServerPlayer> toAdd, @Nullable List<ServerPlayer> toRemove, boolean clearAll) { }

    private record ScanBatch(@Nullable List<ScanResult> deltas, @Nullable List<Entity> tickThreadSends, long checks) { } // SkyHand - Tracker report

    public static void tick(final ServerLevel level, final ReferenceList<Entity> trackerEntities, final TrackerStats stats) { // SkyHand - Tracker report
        final long start = System.nanoTime(); // SkyHand - Tracker report
        final NearbyPlayers nearbyPlayers = level.moonrise$getNearbyPlayers();
        final Entity[] scanEntitiesRaw = trackerEntities.getRawDataUnchecked();
        final int scanLen = Math.min(scanEntitiesRaw.length, trackerEntities.size());
        if (scanLen == 0) {
            return;
        }
        // SkyHand start - Parallel player sends, balanced tracker phases
        final boolean parallelPlayers = DivineConfig.AsyncCategory.parallelTrackerPlayerSends;
        final boolean balanced = DivineConfig.AsyncCategory.parallelTrackerBalancedPhases;
        final boolean report = DivineConfig.AsyncCategory.parallelTrackerReportSeconds > 0;
        final long[] checks = new long[1];
        // SkyHand end - Parallel player sends, balanced tracker phases

        final List<ScanResult> deltas = new ArrayList<>();
        final List<Entity> tickThreadSends = new ArrayList<>();
        runPhase(scanLen, (from, to) -> {
            List<ScanResult> batchDeltas = null;
            List<Entity> batchTickThreadSends = null;
            long batchChecks = 0L; // SkyHand - Tracker report
            for (int i = from; i < to; ++i) {
                final Entity entity = scanEntitiesRaw[i];
                if (entity == null) continue;
                if (mustSendOnTickThread(entity, parallelPlayers)) { // SkyHand - Parallel player sends
                    if (batchTickThreadSends == null) batchTickThreadSends = new ArrayList<>();
                    batchTickThreadSends.add(entity);
                }
                final ChunkMap.TrackedEntity tracker = ((EntityTrackerEntity) entity).moonrise$getTrackedEntity();
                if (tracker == null) continue;
                try {
                    final NearbyPlayers.TrackedChunk chunk = nearbyPlayers.getChunk(entity.chunkPosition()); // SkyHand - Tracker report
                    if (report) batchChecks += viewers(chunk); // SkyHand - Tracker report
                    final ScanResult delta = tracker.scanPlayers(chunk); // SkyHand - Tracker report
                    if (delta != null) {
                        if (batchDeltas == null) batchDeltas = new ArrayList<>();
                        batchDeltas.add(delta);
                    }
                } catch (Throwable throwable) {
                    LOGGER.error("Error scanning tracked players of entity {}", entity, throwable);
                }
            }
            return new ScanBatch(batchDeltas, batchTickThreadSends, batchChecks); // SkyHand - Tracker report
        }, batch -> {
            if (batch.deltas() != null) deltas.addAll(batch.deltas());
            if (batch.tickThreadSends() != null) tickThreadSends.addAll(batch.tickThreadSends());
            checks[0] += batch.checks(); // SkyHand - Tracker report
        }, balanced); // SkyHand - Balanced tracker phases
        final long scanned = System.nanoTime(); // SkyHand - Tracker report

        for (int i = 0, size = deltas.size(); i < size; ++i) {
            final ScanResult delta = deltas.get(i);
            try {
                delta.tracker().applyScan(delta);
            } catch (Throwable throwable) {
                LOGGER.error("Error applying tracker changes", throwable);
            }
        }
        final long applied = System.nanoTime(); // SkyHand - Tracker report

        final Entity[] sendEntitiesRaw = trackerEntities.getRawDataUnchecked();
        final int sendLen = Math.min(sendEntitiesRaw.length, trackerEntities.size());
        runPhase(sendLen, (from, to) -> {
            List<Entity> deferred = null; // SkyHand - Parallel player sends
            for (int i = from; i < to; ++i) {
                final Entity entity = sendEntitiesRaw[i];
                if (entity == null || mustSendOnTickThread(entity, parallelPlayers)) continue; // SkyHand - Parallel player sends
                // SkyHand start - Parallel player sends
                // A pending velocity fires PlayerVelocityEvent from sendChanges: that player is sent from the tick thread.
                if (entity instanceof ServerPlayer && entity.syncVelocity) {
                    if (deferred == null) deferred = new ArrayList<>(2);
                    deferred.add(entity);
                    continue;
                }
                // SkyHand end - Parallel player sends
                sendChanges(entity);
            }
            return deferred; // SkyHand - Parallel player sends
        }, tickThreadSends::addAll, balanced); // SkyHand - Parallel player sends, balanced tracker phases
        final long sent = System.nanoTime(); // SkyHand - Tracker report

        for (int i = 0, size = tickThreadSends.size(); i < size; ++i) {
            sendChanges(tickThreadSends.get(i));
        }
        // SkyHand start - Tracker report
        final long end = System.nanoTime();
        stats.add(level, scanned - start, applied - scanned, sent - applied, end - sent, scanLen, checks[0], deltas.size(), tickThreadSends.size());
        // SkyHand end - Tracker report
    }

    // SkyHand start - Parallel player sends
    private static boolean mustSendOnTickThread(final Entity entity, final boolean parallelPlayers) {
        return entity instanceof ItemFrame || entity instanceof ServerPlayer && !parallelPlayers;
    }
    // SkyHand end - Parallel player sends

    // SkyHand start - Tracker report
    private static int viewers(final NearbyPlayers.TrackedChunk chunk) {
        final ReferenceList<ServerPlayer> players = chunk == null ? null : chunk.getPlayers(NearbyPlayers.NearbyMapType.VIEW_DISTANCE);
        return players == null ? 0 : players.size();
    }
    // SkyHand end - Tracker report

    private static void sendChanges(final Entity entity) {
        final ChunkMap.TrackedEntity tracker = ((EntityTrackerEntity) entity).moonrise$getTrackedEntity();
        if (tracker == null) {
            return;
        }
        final FullChunkStatus chunkStatus = ((ChunkSystemEntity) entity).moonrise$getChunkStatus();
        if (!tracker.moonrise$hasPlayers() && (chunkStatus == null || !chunkStatus.isOrAfter(FullChunkStatus.ENTITY_TICKING))) {
            return;
        }
        try {
            tracker.serverEntity.sendChanges();
        } catch (Throwable throwable) {
            LOGGER.error("Error sending tracker changes of entity {}", entity, throwable);
        }
    }

    private interface BatchTask<T> {
        @Nullable T run(int from, int to);
    }

    private static <T> void runPhase(final int len, final BatchTask<T> task, final @Nullable Consumer<T> resultConsumer, final boolean balanced) { // SkyHand - Balanced tracker phases
        final int batches = Math.min(TRACKER_EXECUTOR.getMaximumPoolSize() + 1, Math.max(1, len / MIN_BATCH_SIZE));
        if (batches <= 1) {
            final T result = task.run(0, len);
            if (result != null && resultConsumer != null) {
                resultConsumer.accept(result);
            }
            return;
        }
        // SkyHand start - Balanced tracker phases
        if (balanced) {
            runSlices(len, batches, task, resultConsumer);
            return;
        }
        // SkyHand end - Balanced tracker phases

        final int step = (len + batches - 1) / batches;
        final List<CompletableFuture<T>> futures = new ArrayList<>(batches - 1);
        int from = 0;
        for (; from + step < len; from += step) {
            final int batchFrom = from;
            final int batchTo = from + step;
            futures.add(CompletableFuture.supplyAsync(() -> task.run(batchFrom, batchTo), TRACKER_EXECUTOR));
        }

        T inlineResult = null;
        try {
            inlineResult = task.run(from, len);
        } catch (Throwable throwable) {
            LOGGER.error("Error executing tracker batch", throwable);
        }

        for (int i = 0, size = futures.size(); i < size; ++i) {
            try {
                final T result = futures.get(i).join();
                if (result != null && resultConsumer != null) {
                    resultConsumer.accept(result);
                }
            } catch (Throwable throwable) {
                LOGGER.error("Error executing tracker batch", throwable);
            }
        }
        if (inlineResult != null && resultConsumer != null) {
            resultConsumer.accept(inlineResult);
        }
    }

    // SkyHand start - Balanced tracker phases
    /**
     * The tick thread and {@code threads - 1} workers take small slices of the list until none is left, so the tick thread
     * no longer waits for (or does alone) a fixed share that holds the busiest entities. Results are handed over in list
     * order, as with fixed shares.
     */
    @SuppressWarnings("unchecked")
    private static <T> void runSlices(final int len, final int threads, final BatchTask<T> task, final @Nullable Consumer<T> resultConsumer) {
        final int slices = (len + SLICE_SIZE - 1) / SLICE_SIZE;
        final Object[] results = new Object[slices];
        final AtomicInteger next = new AtomicInteger();
        final Runnable worker = () -> {
            int slice;
            while ((slice = next.getAndIncrement()) < slices) {
                final int from = slice * SLICE_SIZE;
                try {
                    results[slice] = task.run(from, Math.min(len, from + SLICE_SIZE));
                } catch (Throwable throwable) {
                    LOGGER.error("Error executing tracker batch", throwable);
                }
            }
        };

        final CompletableFuture<?>[] futures = new CompletableFuture<?>[threads - 1];
        for (int i = 0; i < futures.length; ++i) {
            futures[i] = CompletableFuture.runAsync(worker, TRACKER_EXECUTOR);
        }
        worker.run();
        for (final CompletableFuture<?> future : futures) {
            try {
                future.join();
            } catch (Throwable throwable) {
                LOGGER.error("Error executing tracker batch", throwable);
            }
        }

        if (resultConsumer != null) {
            for (final Object result : results) {
                if (result != null) {
                    resultConsumer.accept((T) result);
                }
            }
        }
    }
    // SkyHand end - Balanced tracker phases
}
