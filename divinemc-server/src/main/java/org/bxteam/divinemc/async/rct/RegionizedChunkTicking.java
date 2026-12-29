package org.bxteam.divinemc.async.rct;

import ca.spottedleaf.moonrise.common.list.IteratorSafeOrderedReferenceSet;
import ca.spottedleaf.moonrise.common.list.ReferenceList;
import ca.spottedleaf.moonrise.common.util.CoordinateUtils;
import ca.spottedleaf.moonrise.common.util.TickThread;
import com.mojang.datafixers.DataFixer;
import io.papermc.paper.entity.activation.ActivationRange;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.entity.ChunkStatusUpdateListener;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.SavedDataStorage;
import org.bxteam.divinemc.config.DivineConfig;
import org.bxteam.divinemc.util.NamedAgnosticThreadFactoryAffinity;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.bxteam.divinemc.config.DivineConfig.AsyncCategory.regionizedChunkTickingExecutorThreadCount;
import static org.bxteam.divinemc.config.DivineConfig.AsyncCategory.regionizedChunkTickingExecutorThreadPriority;
import static org.bxteam.divinemc.config.DivineConfig.GuruMode.regionizedChunkTickingAffinity;

public final class RegionizedChunkTicking extends ServerChunkCache {
    public static final Executor REGION_EXECUTOR = Executors.newFixedThreadPool(regionizedChunkTickingExecutorThreadCount,
        new NamedAgnosticThreadFactoryAffinity<>("Region Ticking", TickThread.RegionTickThread::new, regionizedChunkTickingExecutorThreadPriority, regionizedChunkTickingAffinity)
    );
    public static final boolean CHECK_OWNERSHIP = Boolean.getBoolean("divinemc.rct.checkOwnership");
    private static final int TILE_SHIFT = 3;
    private static final int COLORS = 4;
    private static final int SERIAL_HOLD_TICKS = 100;
    private static final double DOMINANT_UNIT_SHARE = 0.9;
    private static final long MIN_PARALLEL_WORK_NANOS = 1_000_000L;
    private static final int TILE_EVICT_TICKS = 200;
    private static final int MIN_PROBE_GAP_TICKS = 300;
    private static final int PROBE_WARMUP_TICKS = 10;
    private static final int PROBE_TICKS = 100;
    private static final double SWITCH_MARGIN = 0.95;
    private static final int PROBE_ABORT_TICKS = 20;
    private static final double PROBE_ABORT_MARGIN = 1.1;
    private static final int VERIFY_TICKS = 40;
    private static final double REVERT_MARGIN = 1.05;
    private static final double DRIFT_RATIO = 1.3;
    private static final int PLAYERS_SETTLE_TICKS = 100;
    private static final ThreadLocal<Tile> CURRENT_TILE = new ThreadLocal<>();
    // SkyHand start - full regionized ticking - what a phase ticks in each unit
    private static final int TICK_BLOCKS = 0;
    private static final int TICK_ENTITIES = 1;
    private static final int TICK_BLOCK_ENTITIES = 2;
    // SkyHand end - full regionized ticking
    private static final ConcurrentHashMap<String, Boolean> REPORTED_VIOLATIONS = new ConcurrentHashMap<>();

    private AvgTimeLogger avgTimeLogger; // SkyHand - tick log only on demand - created by the first line, on the region threads
    public final RollingLongBuffer avgTime = new RollingLongBuffer(100);
    private final Long2ObjectOpenHashMap<Tile> tiles = new Long2ObjectOpenHashMap<>();
    @SuppressWarnings("unchecked")
    private final ObjectArrayList<Tile>[] tilesByColor = new ObjectArrayList[COLORS];
    private final ObjectArrayList<Tile> regionUnits = new ObjectArrayList<>();
    @SuppressWarnings("unchecked")
    private final ObjectArrayList<Tile>[] regionPhases = new ObjectArrayList[] {this.regionUnits};
    private final Long2IntOpenHashMap tileOwner = new Long2IntOpenHashMap();
    private final ObjectArrayList<Tile> mainThreadTiles = new ObjectArrayList<>();
    private final ObjectArrayList<Tile> phaseUnits = new ObjectArrayList<>();
    private final ObjectArrayList<Entity> mainThreadEntities = new ObjectArrayList<>();
    // SkyHand start - full regionized ticking
    private final TileTickers tileTickers = new TileTickers();
    private final ObjectArrayList<TileTickers.Group> mainThreadBlockEntities = new ObjectArrayList<>();
    private static final ObjectArrayList<TickingBlockEntity> NO_BLOCK_ENTITIES = new ObjectArrayList<>(0);
    private final ObjectArrayList<Tile> activeTiles = new ObjectArrayList<>();
    private int tilesVersion = -1;
    private boolean blockEntitiesThisTick;
    private boolean tickedBlockEntities;
    // SkyHand end - full regionized ticking
    // SkyHand start - scheduled ticks and block events per region
    private final Long2IntOpenHashMap tickRegionOfTile = new Long2IntOpenHashMap();
    private final Long2IntOpenHashMap tickRegionOwner = new Long2IntOpenHashMap();
    private int tickRegionCount;
    private int tickRegionsVersion = -1;
    /** With -Ddivinemc.rct.checkOwnership: the region whose scheduled ticks or block events this thread runs. */
    private static final ThreadLocal<TickRegion> CURRENT_TICK_REGION = new ThreadLocal<>();

    private record TickRegion(RegionizedChunkTicking rct, int region) {
    }
    // SkyHand end - scheduled ticks and block events per region
    private final RollingLongBuffer tileTimes = new RollingLongBuffer(PROBE_TICKS);
    private final RollingLongBuffer regionTimes = new RollingLongBuffer(PROBE_TICKS);
    private ObjectArrayList<Tile>[] phases;
    private int tickCount;
    private int serialTicksLeft;
    private boolean pendingEntityTick;
    private long blockPhaseNanos;
    private boolean regionMode;
    private boolean preferRegions = true;
    private boolean probing;
    private int probeTick;
    private int parallelTicksSinceProbe;
    private int verifyTicksLeft;
    private double verifyBaselineNanos;
    private double decisionNanos;
    private boolean degenerateFallback;
    private int lastPlayerCount;
    private int playersSettleTick = -1;

    public RegionizedChunkTicking(
        ServerLevel level,
        LevelStorageSource.LevelStorageAccess levelStorageAccess,
        DataFixer fixerUpper,
        StructureTemplateManager structureTemplateManager,
        Executor executor,
        ChunkGenerator generator,
        int viewDistance,
        int simulationDistance,
        boolean sync,
        ChunkStatusUpdateListener chunkStatusListener,
        final SavedDataStorage savedDataStorage
    ) {
        super(level, levelStorageAccess, fixerUpper, structureTemplateManager, executor, generator, viewDistance, simulationDistance, sync, chunkStatusListener, savedDataStorage);
        for (int color = 0; color < COLORS; color++) {
            this.tilesByColor[color] = new ObjectArrayList<>();
        }
        this.phases = this.tilesByColor;
        this.tileOwner.defaultReturnValue(-1);
        this.tickRegionOfTile.defaultReturnValue(-1); // SkyHand - scheduled ticks and block events per region
        this.tickRegionOwner.defaultReturnValue(-1); // SkyHand - scheduled ticks and block events per region
    }

    // SkyHand start - scheduled ticks and block events per region
    /**
     * Groups the tiles (8x8 chunks) holding block ticking chunks, where scheduled ticks and block events run, into
     * regions: tiles touching each other (diagonals included) share a region, so two regions are always at least one
     * free tile (128 blocks) apart and never reach each other's blocks. Chunks kept loaded without players (spawn chunks,
     * chunk loaders) and the block ticking ring around the players are covered too. Rebuilt only when a tile gains its
     * first or loses its last block ticking chunk.
     *
     * @return the number of regions (scheduled ticks and block events run in parallel only when 2 or more are busy)
     */
    public int prepareTickRegions() {
        final Long2IntOpenHashMap tickingTiles = this.level.divinemc$tickingTiles;
        synchronized (tickingTiles) {
            final int version = this.level.divinemc$tickingTilesVersion;
            if (version == this.tickRegionsVersion) {
                return this.tickRegionCount;
            }
            this.tickRegionsVersion = version;
            this.tickRegionOfTile.clear();
            this.tickRegionOwner.clear();
            int count = 0;
            for (final it.unimi.dsi.fastutil.longs.LongIterator iterator = tickingTiles.keySet().iterator(); iterator.hasNext(); ) {
                this.tickRegionOwner.put(iterator.nextLong(), count++);
            }
            final UnionFind groups = new UnionFind(count);
            for (final ObjectIterator<Long2IntMap.Entry> iterator = this.tickRegionOwner.long2IntEntrySet().fastIterator(); iterator.hasNext(); ) {
                final Long2IntMap.Entry entry = iterator.next();
                final int tileX = CoordinateUtils.getChunkX(entry.getLongKey());
                final int tileZ = CoordinateUtils.getChunkZ(entry.getLongKey());
                for (final int[] offset : FORWARD_NEIGHBOURS) {
                    final int neighbour = this.tickRegionOwner.get(CoordinateUtils.getChunkKey(tileX + offset[0], tileZ + offset[1]));
                    if (neighbour != -1) {
                        groups.union(entry.getIntValue(), neighbour);
                    }
                }
            }
            final int[] regionOfRoot = new int[count];
            Arrays.fill(regionOfRoot, -1);
            int regions = 0;
            for (final ObjectIterator<Long2IntMap.Entry> iterator = this.tickRegionOwner.long2IntEntrySet().fastIterator(); iterator.hasNext(); ) {
                final Long2IntMap.Entry entry = iterator.next();
                final int root = groups.find(entry.getIntValue());
                if (regionOfRoot[root] == -1) {
                    regionOfRoot[root] = regions++;
                }
                this.tickRegionOfTile.put(entry.getLongKey(), regionOfRoot[root]);
            }
            return this.tickRegionCount = regions;
        }
    }

    private static final int[][] FORWARD_NEIGHBOURS = {{1, -1}, {1, 0}, {1, 1}, {0, 1}};

    /** Region of a position for this level tick (see {@link #prepareTickRegions()}), -1 outside every region. */
    public int tickRegionOf(final net.minecraft.core.BlockPos pos) {
        return this.tickRegionOfTile.get(CoordinateUtils.getChunkKey((pos.getX() >> 4) >> TILE_SHIFT, (pos.getZ() >> 4) >> TILE_SHIFT));
    }

    public int tickRegionCount() {
        return this.tickRegionCount;
    }

    /**
     * Runs {@code task} for every index of {@code regions} (the region each task runs) on the region threads (largest
     * first is unknown: plain work queue), then returns.
     */
    public void runRegions(final int[] regions, final java.util.function.IntConsumer task) {
        final AtomicInteger next = new AtomicInteger();
        final int workers = Math.min(regions.length, regionizedChunkTickingExecutorThreadCount);
        final CompletableFuture<?>[] futures = new CompletableFuture<?>[workers];
        for (int worker = 0; worker < workers; worker++) {
            futures[worker] = CompletableFuture.runAsync(() -> runInLevel(this.level, () -> {
                int index;
                while ((index = next.getAndIncrement()) < regions.length) {
                    if (CHECK_OWNERSHIP) {
                        CURRENT_TICK_REGION.set(new TickRegion(this, regions[index]));
                    }
                    try {
                        task.accept(index);
                    } catch (final Throwable throwable) {
                        LOGGER.error("Exception while ticking scheduled ticks or block events of region {} in {}", regions[index], this.level, throwable);
                    } finally {
                        if (CHECK_OWNERSHIP) {
                            CURRENT_TICK_REGION.remove();
                        }
                    }
                }
            }), REGION_EXECUTOR);
        }
        RegionWorkerWait.join(this, CompletableFuture.allOf(futures)); // SkyHand - Region workers wait for the level's thread
    }

    /** A block whose scheduled tick or block event failed on a region thread: said in the log, then the region goes on. */
    public static void logBlockFailure(final String what, final Object block, final net.minecraft.core.BlockPos pos, final Throwable throwable) {
        if (throwable instanceof org.bxteam.divinemc.util.exception.UpdateSuppressorException) {
            LOGGER.info(throwable.getMessage()); // as MinecraftServer#tickLevel does
            return;
        }
        LOGGER.error("Exception during the {} of {} at {}", what, block, pos, throwable);
    }
    // SkyHand end - scheduled ticks and block events per region

    @Override
    protected void iterateTickingChunksFaster(final @NotNull CompletableFuture<Void> spawns) {
        this.tickCount++;
        if (this.serialTicksLeft > 0) {
            this.serialTicksLeft--;
            super.iterateTickingChunksFaster(spawns);
            return;
        }

        final long start = System.nanoTime();
        this.assignTiles();
        this.regionMode = this.chooseRegionMode();
        if (this.regionMode) {
            this.groupTilesIntoRegions();
            if (!this.isWorthParallel()) {
                this.abandonRegionMode();
            }
        }
        if (!this.regionMode) {
            this.phases = this.tilesByColor;
            this.mainThreadTiles.clear();
        }

        if (!this.isWorthParallel()) {
            this.serialTicksLeft = SERIAL_HOLD_TICKS;
            this.tileTickers.clear(); // SkyHand - full regionized ticking - the level ticks its own list until then
            for (final Tile tile : this.tiles.values()) {
                tile.lastCost = 0;
                tile.blockEntities = NO_BLOCK_ENTITIES; // SkyHand - full regionized ticking
            }
            this.logUnits("Ticking serially for " + SERIAL_HOLD_TICKS + " ticks\n");
            super.iterateTickingChunksFaster(spawns);
            return;
        }

        ActivationRange.activateEntities(this.level); // Paper - EAR

        final int randomTickSpeed = this.level.getGameRules().get(GameRules.RANDOM_TICK_SPEED);
        for (final ObjectArrayList<Tile> phase : this.phases) {
            this.runPhase(phase, TICK_BLOCKS, randomTickSpeed); // SkyHand - full regionized ticking
        }
        for (final Tile tile : this.mainThreadTiles) {
            this.tickTileBlocks(tile, randomTickSpeed);
        }

        RegionWorkerWait.join(this, spawns); // SkyHand - Region workers wait for the level's thread

        this.pendingEntityTick = true;
        this.blockPhaseNanos = System.nanoTime() - start;
    }

    public boolean hasPendingEntityTick() {
        return this.pendingEntityTick;
    }

    // SkyHand start - full regionized ticking
    /** True when the last tickEntitiesParallel() also ticked every block entity of the level. */
    public boolean tickedBlockEntities() {
        return this.tickedBlockEntities;
    }

    /**
     * Hands each tile its block entities, kept from one tick to the next ({@link TileTickers}). A tile without entity ticking
     * chunk can still hold some that tick, in the ring of block ticking chunks around the others: those tick on the level thread.
     */
    private void assignBlockEntities() {
        this.level.divinemc$mergePendingBlockEntityTickers();
        this.tileTickers.update((org.bxteam.divinemc.block.TickerList) this.level.blockEntityTickers, this.tickCount);
        for (final Tile tile : this.activeTiles) {
            tile.blockEntities = this.tileTickers.of(tile.key, NO_BLOCK_ENTITIES);
        }
        final Long2IntOpenHashMap tickingTiles = this.level.divinemc$tickingTiles;
        synchronized (tickingTiles) {
            for (final TileTickers.Group group : this.tileTickers.groups()) {
                if (tickingTiles.containsKey(group.key)) {
                    final Tile tile = this.tiles.get(group.key);
                    if (tile == null || tile.lastAssigned != this.tickCount) {
                        this.mainThreadBlockEntities.add(group);
                    }
                }
            }
        }
    }

    /** Ticks these block entities in order, and takes the removed ones out of the list. */
    private void tickBlockEntityList(final ObjectArrayList<TickingBlockEntity> tickers) {
        final int size = tickers.size();
        if (size == 0 || !this.level.tickRateManager().runsNormally()) {
            return;
        }
        // no chunk starts or stops ticking while block entities tick: each chunk of the tile is looked at once
        final Object[] raw = tickers.elements();
        final byte[] chunks = new byte[64];
        int write = 0;
        int read = 0;
        try {
            for (; read < size; read++) {
                final TickingBlockEntity ticker = (TickingBlockEntity) raw[read];
                if (ticker.isRemoved()) {
                    continue;
                }
                if (write != read) {
                    raw[write] = ticker;
                }
                write++;
                final long chunk = ticker.skyhand$chunkKey();
                final int inTile = CoordinateUtils.getChunkX(chunk) & 7 | (CoordinateUtils.getChunkZ(chunk) & 7) << 3;
                byte state = chunks[inTile];
                if (state == 0) {
                    state = this.level.shouldTickBlocksAt(chunk) ? SOME_TICK : NONE_TICKS;
                    chunks[inTile] = state;
                }
                if (state == SOME_TICK) {
                    final LevelChunk in = ticker.skyhand$chunk();
                    if (in != null) { // looked at only for those it matters to
                        state = this.allBlockEntitiesTickIn(in, chunk) ? ALL_TICK : EACH_DECIDES;
                        chunks[inTile] = state;
                    }
                }
                if (state == ALL_TICK) {
                    ticker.skyhand$tickInTickingChunk();
                } else if (state != NONE_TICKS) {
                    ticker.tick();
                }
            }
        } finally {
            if (read < size) {
                read++; // this one threw: it stays, and so do the ones after it
            }
            if (write != read) {
                tickers.removeElements(write, read);
            }
        }
    }

    /** What LevelChunk#isTicking asks for each block entity, for a whole chunk. */
    private static final byte NONE_TICKS = 1, SOME_TICK = 2, EACH_DECIDES = 3, ALL_TICK = 4;

    private boolean allBlockEntitiesTickIn(final LevelChunk chunk, final long key) {
        final int chunkX = CoordinateUtils.getChunkX(key);
        final int chunkZ = CoordinateUtils.getChunkZ(key);
        final net.minecraft.world.level.border.WorldBorder border = this.level.getWorldBorder();
        return chunk.getFullStatus().isOrAfter(net.minecraft.server.level.FullChunkStatus.BLOCK_TICKING)
            && this.level.areEntitiesLoaded(key)
            && border.isWithinBounds((double) (chunkX << 4), (double) (chunkZ << 4)) && border.isWithinBounds((double) (chunkX << 4 | 15), (double) (chunkZ << 4 | 15));
    }
    // SkyHand end - full regionized ticking

    public void tickEntitiesParallel() {
        if (!this.pendingEntityTick) {
            return;
        }
        this.pendingEntityTick = false;

        final long start = System.nanoTime();
        org.bxteam.divinemc.async.sensing.ParallelSensorTicker.preTickSensors(this.level);

        this.assignEntities();
        for (final ObjectArrayList<Tile> phase : this.phases) {
            this.runPhase(phase, TICK_ENTITIES, 0); // SkyHand - full regionized ticking
        }
        for (final Tile tile : this.mainThreadTiles) {
            this.tickTileEntities(tile);
        }
        for (final Entity entity : this.mainThreadEntities) {
            this.tickEntity(entity);
        }
        this.mainThreadEntities.clear();
        // SkyHand start - full regionized ticking - block entities in their own pass once every entity has ticked, as in
        // the vanilla level tick; assigned now so the ones the entities created this tick tick this tick too
        this.blockEntitiesThisTick = DivineConfig.AsyncCategory.rctBlockEntities && this.level.paperConfig().unsupportedSettings.ticking.blockEntities;
        this.tickedBlockEntities = this.blockEntitiesThisTick;
        if (this.blockEntitiesThisTick) {
            this.assignBlockEntities();
            for (final ObjectArrayList<Tile> phase : this.phases) {
                this.runPhase(phase, TICK_BLOCK_ENTITIES, 0);
            }
            for (final Tile tile : this.mainThreadTiles) {
                this.tickTileBlockEntities(tile);
            }
            // block entities outside every tile (chunks of tiles not ticking this tick)
            for (final TileTickers.Group group : this.mainThreadBlockEntities) {
                this.tickBlockEntityList(group.tickers);
            }
            this.mainThreadBlockEntities.clear();
        }
        // SkyHand end - full regionized ticking

        this.finishUnits();
        final long total = this.blockPhaseNanos + (System.nanoTime() - start);
        this.avgTime.add(total);
        final boolean warmingUp = this.probing ? this.probeTick <= PROBE_WARMUP_TICKS : this.verifyTicksLeft > VERIFY_TICKS;
        if (!warmingUp) {
            (this.regionMode ? this.regionTimes : this.tileTimes).add(total);
        }
    }

    private boolean chooseRegionMode() {
        if (this.probing) {
            if (++this.probeTick <= PROBE_WARMUP_TICKS + PROBE_TICKS && !this.isProbeClearlyLosing()) {
                return !this.preferRegions;
            }
            this.finishProbe();
            return this.preferRegions;
        }
        if (this.verifyTicksLeft > 0) {
            if (--this.verifyTicksLeft == 0) {
                this.finishVerify();
            }
            return this.preferRegions;
        }

        this.parallelTicksSinceProbe++;
        final boolean playersSettled = this.havePlayersSettled();
        if (playersSettled && this.degenerateFallback && this.lastPlayerCount >= 2) {
            this.playersSettleTick = -1;
            this.degenerateFallback = false;
            this.switchLayout(true, this.tileTimes.average().orElse(Double.MAX_VALUE), Double.NaN);
            return this.preferRegions;
        }
        if (this.parallelTicksSinceProbe < MIN_PROBE_GAP_TICKS) {
            return this.preferRegions;
        }
        if (playersSettled || this.hasLoadDrifted()) {
            this.playersSettleTick = -1;
            this.startProbe();
        }
        return this.probing != this.preferRegions;
    }

    private RollingLongBuffer preferredTimes() {
        return this.preferRegions ? this.regionTimes : this.tileTimes;
    }

    private RollingLongBuffer probedTimes() {
        return this.preferRegions ? this.tileTimes : this.regionTimes;
    }

    private boolean havePlayersSettled() {
        final int players = this.level.players().size();
        if (players != this.lastPlayerCount) {
            this.lastPlayerCount = players;
            this.playersSettleTick = this.tickCount + PLAYERS_SETTLE_TICKS;
            return false;
        }
        return this.playersSettleTick != -1 && this.tickCount >= this.playersSettleTick;
    }

    private boolean hasLoadDrifted() {
        final RollingLongBuffer preferred = this.preferredTimes();
        if (preferred.size() < PROBE_TICKS) {
            return false;
        }
        final double current = preferred.average().orElse(0);
        if (this.decisionNanos <= 0) {
            this.decisionNanos = current;
            return false;
        }
        return current > this.decisionNanos * DRIFT_RATIO || current * DRIFT_RATIO < this.decisionNanos;
    }

    private void startProbe() {
        this.probing = true;
        this.probeTick = 1;
        this.probedTimes().clear();
    }

    private boolean isProbeClearlyLosing() {
        final RollingLongBuffer probed = this.probedTimes();
        if (probed.size() < PROBE_ABORT_TICKS) {
            return false;
        }
        final double preferredNanos = this.preferredTimes().average().orElse(Double.MAX_VALUE);
        return probed.average().orElse(0) > preferredNanos * PROBE_ABORT_MARGIN;
    }

    private void finishProbe() {
        this.probing = false;
        this.degenerateFallback = false;
        this.parallelTicksSinceProbe = 0;
        final double tileNanos = this.tileTimes.average().orElse(Double.MAX_VALUE);
        final double regionNanos = this.regionTimes.average().orElse(Double.MAX_VALUE);
        final boolean switchToRegions = !this.preferRegions && regionNanos < tileNanos * SWITCH_MARGIN;
        final boolean switchToTiles = this.preferRegions && tileNanos < regionNanos * SWITCH_MARGIN;
        if (switchToRegions || switchToTiles) {
            this.switchLayout(switchToRegions, tileNanos, regionNanos);
            return;
        }
        this.decisionNanos = this.preferredTimes().average().orElse(0);
    }

    private void switchLayout(final boolean regions, final double tileNanos, final double regionNanos) {
        this.verifyBaselineNanos = regions ? tileNanos : regionNanos;
        this.preferRegions = regions;
        this.preferredTimes().clear();
        this.verifyTicksLeft = PROBE_WARMUP_TICKS + VERIFY_TICKS;
        this.parallelTicksSinceProbe = 0;
        this.logLayout("Switched to", tileNanos, regionNanos);
    }

    private void finishVerify() {
        final double current = this.preferredTimes().average().orElse(Double.MAX_VALUE);
        if (current <= this.verifyBaselineNanos * REVERT_MARGIN) {
            this.decisionNanos = current;
            return;
        }
        this.preferRegions = !this.preferRegions;
        this.decisionNanos = this.verifyBaselineNanos;
        this.parallelTicksSinceProbe = 0;
        this.logLayout("Reverted to", this.tileTimes.average().orElse(0), this.regionTimes.average().orElse(0));
    }

    private void abandonRegionMode() {
        this.regionMode = false;
        if (this.probing) {
            this.probing = false;
            this.parallelTicksSinceProbe = 0;
        } else if (this.preferRegions) {
            this.preferRegions = false;
            this.verifyTicksLeft = 0;
            this.degenerateFallback = true;
            this.decisionNanos = 0;
            this.logLayout("Switched to", this.tileTimes.average().orElse(Double.MAX_VALUE), Double.MAX_VALUE);
        }
    }

    private void logLayout(final String action, final double tileNanos, final double regionNanos) {
        if (!DivineConfig.AsyncCategory.rctTickLog) { // SkyHand - tick log only on demand
            return;
        }
        final String text = action + " " + (this.preferRegions ? "player regions" : "tiles")
            + " (tiles " + formatNanos(tileNanos, "unmeasured") + ", player regions " + formatNanos(regionNanos, "degenerate") + ")\n";
        REGION_EXECUTOR.execute(() -> this.writeTickLog(text));
    }

    private static String formatNanos(final double nanos, final String maxLabel) {
        if (Double.isNaN(nanos)) {
            return "unmeasured";
        }
        return nanos == Double.MAX_VALUE ? maxLabel : Math.round(nanos / 1000.0) + " us";
    }

    private void assignTiles() {
        for (int color = 0; color < COLORS; color++) {
            this.tilesByColor[color].clear();
        }

        // SkyHand start - full regionized ticking - same entity ticking chunks as last tick: same tiles, same chunk lists
        final int version = this.level.divinemc$entityTickingChunksVersion.get();
        if (DivineConfig.AsyncCategory.rctIncrementalTiles && version == this.tilesVersion) {
            for (final Tile tile : this.activeTiles) {
                tile.lastAssigned = this.tickCount;
                tile.entities.clear();
                tile.players.clear();
                tile.blockEntities = NO_BLOCK_ENTITIES;
                this.tilesByColor[tile.color].add(tile);
            }
            this.evictTiles();
            return;
        }
        this.activeTiles.clear();
        this.tilesVersion = version;
        // SkyHand end - full regionized ticking

        final ReferenceList<LevelChunk> tickingChunks = this.level.moonrise$getEntityTickingChunks();
        final LevelChunk[] raw = tickingChunks.getRawDataUnchecked();
        final int size = tickingChunks.size();
        for (int i = 0; i < size; i++) {
            final LevelChunk chunk = raw[i];
            final int tileX = chunk.getPos().x() >> TILE_SHIFT;
            final int tileZ = chunk.getPos().z() >> TILE_SHIFT;
            final long key = CoordinateUtils.getChunkKey(tileX, tileZ);
            Tile tile = this.tiles.get(key);
            if (tile == null) {
                tile = new Tile(this.level, key, color(tileX, tileZ));
                this.tiles.put(key, tile);
            }
            if (tile.lastAssigned != this.tickCount) {
                tile.lastAssigned = this.tickCount;
                tile.chunks.clear();
                tile.entities.clear();
                tile.players.clear();
                tile.blockEntities = NO_BLOCK_ENTITIES; // SkyHand - full regionized ticking
                this.tilesByColor[tile.color].add(tile);
                this.activeTiles.add(tile); // SkyHand - full regionized ticking
            }
            tile.chunks.add(chunk);
        }

        this.evictTiles(); // SkyHand - full regionized ticking
    }

    private void evictTiles() { // SkyHand - full regionized ticking
        if (this.tickCount % TILE_EVICT_TICKS == 0) {
            for (final ObjectIterator<Tile> iterator = this.tiles.values().iterator(); iterator.hasNext(); ) {
                if (this.tickCount - iterator.next().lastAssigned > TILE_EVICT_TICKS) {
                    iterator.remove();
                }
            }
        }
    }

    private void groupTilesIntoRegions() {
        this.phases = this.regionPhases;
        this.regionUnits.clear();
        this.mainThreadTiles.clear();
        this.tileOwner.clear();

        final List<ServerPlayer> players = this.level.players();
        final int count = players.size();
        final int defaultDistance = this.level.moonrise$getViewDistanceHolder().getViewDistances().tickViewDistance();
        final UnionFind groups = new UnionFind(count);
        for (int i = 0; i < count; i++) {
            final ServerPlayer player = players.get(i);
            final int playerDistance = player.moonrise$getViewDistanceHolder().getViewDistances().tickViewDistance();
            final int distance = playerDistance == -1 ? defaultDistance : playerDistance;
            final int chunkX = player.chunkPosition().x();
            final int chunkZ = player.chunkPosition().z();
            for (int tileX = (chunkX - distance) >> TILE_SHIFT, maxX = (chunkX + distance) >> TILE_SHIFT; tileX <= maxX; tileX++) {
                for (int tileZ = (chunkZ - distance) >> TILE_SHIFT, maxZ = (chunkZ + distance) >> TILE_SHIFT; tileZ <= maxZ; tileZ++) {
                    final long key = CoordinateUtils.getChunkKey(tileX, tileZ);
                    final Tile tile = this.tiles.get(key);
                    if (tile == null || tile.lastAssigned != this.tickCount) {
                        continue;
                    }
                    final int owner = this.tileOwner.putIfAbsent(key, i);
                    if (owner != -1) {
                        groups.union(owner, i);
                    }
                }
            }
        }

        // Regions on touching tiles would tick side by side with nothing between their border entities, so merge
        // them. Every pair of regions is then at least one unowned tile apart, which runs on the main thread.
        for (final ObjectIterator<Long2IntMap.Entry> iterator = this.tileOwner.long2IntEntrySet().fastIterator(); iterator.hasNext(); ) {
            final Long2IntMap.Entry entry = iterator.next();
            final int tileX = CoordinateUtils.getChunkX(entry.getLongKey());
            final int tileZ = CoordinateUtils.getChunkZ(entry.getLongKey());
            this.unionNeighbour(groups, entry.getIntValue(), tileX + 1, tileZ - 1);
            this.unionNeighbour(groups, entry.getIntValue(), tileX + 1, tileZ);
            this.unionNeighbour(groups, entry.getIntValue(), tileX + 1, tileZ + 1);
            this.unionNeighbour(groups, entry.getIntValue(), tileX, tileZ + 1);
        }

        final int[] unitByRoot = new int[count];
        Arrays.fill(unitByRoot, -1);
        for (final ObjectIterator<Long2IntMap.Entry> iterator = this.tileOwner.long2IntEntrySet().fastIterator(); iterator.hasNext(); ) {
            final Long2IntMap.Entry entry = iterator.next();
            final int root = groups.find(entry.getIntValue());
            if (unitByRoot[root] == -1) {
                unitByRoot[root] = this.regionUnits.size();
                this.regionUnits.add(Tile.region(this.level, this.regionUnits.size()));
            }
            this.regionUnits.get(unitByRoot[root]).members.add(this.tiles.get(entry.getLongKey()));
        }

        for (final ObjectArrayList<Tile> colorTiles : this.tilesByColor) {
            for (final Tile tile : colorTiles) {
                if (!this.tileOwner.containsKey(tile.key)) {
                    this.mainThreadTiles.add(tile);
                }
            }
        }
    }

    private void unionNeighbour(final UnionFind groups, final int owner, final int tileX, final int tileZ) {
        final int neighbour = this.tileOwner.get(CoordinateUtils.getChunkKey(tileX, tileZ));
        if (neighbour != -1) {
            groups.union(owner, neighbour);
        }
    }

    private boolean isWorthParallel() {
        int nonEmpty = 0;
        long totalChunks = 0;
        long largestChunks = 0;
        long lastWork = 0;
        for (final ObjectArrayList<Tile> phase : this.phases) {
            for (final Tile unit : phase) {
                final int chunks = unit.chunkCount();
                if (chunks == 0) {
                    continue;
                }
                nonEmpty++;
                totalChunks += chunks;
                largestChunks = Math.max(largestChunks, chunks);
                lastWork += unit.lastCost;
            }
        }
        if (nonEmpty < 2 || largestChunks >= totalChunks * DOMINANT_UNIT_SHARE) {
            return false;
        }
        return lastWork == 0 || lastWork >= MIN_PARALLEL_WORK_NANOS;
    }

    private void assignEntities() {
        final IteratorSafeOrderedReferenceSet<Entity> entities = this.getEntityTickList().entities;
        synchronized (entities) {
            entities.createRawIterator();
            try {
                final Entity[] raw = entities.getListRaw();
                final int limit = entities.getListSize();
                long lastKey = Long.MIN_VALUE; // SkyHand - full regionized ticking
                Tile lastTile = null; // SkyHand - full regionized ticking
                for (int i = 0; i < limit; i++) {
                    final Entity entity = raw[i];
                    if (entity == null) {
                        continue;
                    }
                    // SkyHand start - full regionized ticking - consecutive entities often share a tile
                    final long key = CoordinateUtils.getChunkKey(entity.chunkPosition().x() >> TILE_SHIFT, entity.chunkPosition().z() >> TILE_SHIFT);
                    final Tile tile;
                    if (key == lastKey) {
                        tile = lastTile;
                    } else {
                        tile = this.tiles.get(key);
                        lastKey = key;
                        lastTile = tile;
                    }
                    // SkyHand end - full regionized ticking
                    if (tile == null || tile.lastAssigned != this.tickCount || mustTickOnMainThread(entity)) {
                        this.mainThreadEntities.add(entity);
                        continue;
                    }
                    tile.entities.add(entity);
                    if (entity instanceof ServerPlayer player) {
                        tile.players.add(player);
                    }
                }
            } finally {
                entities.finishRawIterator();
            }
        }
    }

    private void runPhase(final ObjectArrayList<Tile> units, final int mode, final int randomTickSpeed) { // SkyHand - full regionized ticking
        final ObjectArrayList<Tile> work = this.phaseUnits;
        work.clear();
        for (final Tile unit : units) {
            // SkyHand start - full regionized ticking
            final boolean hasWork = switch (mode) {
                case TICK_ENTITIES -> unit.entityCount() > 0;
                case TICK_BLOCK_ENTITIES -> unit.blockEntityCount() > 0;
                default -> unit.chunkCount() > 0;
            };
            if (hasWork) {
            // SkyHand end - full regionized ticking
                work.add(unit);
            }
        }
        final int count = work.size();
        if (count == 0) {
            return;
        }
        work.unstableSort((a, b) -> Long.compare(b.lastCost, a.lastCost));

        final Tile[] ordered = work.toArray(new Tile[0]);
        final boolean checkOwnership = CHECK_OWNERSHIP && !this.regionMode;
        final AtomicInteger next = new AtomicInteger();
        final int workers = Math.min(count, regionizedChunkTickingExecutorThreadCount);
        final CompletableFuture<?>[] futures = new CompletableFuture<?>[workers];
        for (int worker = 0; worker < workers; worker++) {
            futures[worker] = CompletableFuture.runAsync(() -> runInLevel(this.level, () -> {
                int index;
                while ((index = next.getAndIncrement()) < ordered.length) {
                    final Tile unit = ordered[index];
                    if (checkOwnership) {
                        CURRENT_TILE.set(unit);
                    }
                    try {
                        // SkyHand start - full regionized ticking
                        switch (mode) {
                            case TICK_ENTITIES -> this.tickTileEntities(unit);
                            case TICK_BLOCK_ENTITIES -> this.tickTileBlockEntities(unit);
                            default -> this.tickTileBlocks(unit, randomTickSpeed);
                        }
                        // SkyHand end - full regionized ticking
                    } catch (final Throwable throwable) {
                        LOGGER.error("Exception while ticking region unit {}", unit.describe(), throwable);
                    } finally {
                        if (checkOwnership) {
                            CURRENT_TILE.remove();
                        }
                    }
                }
            }), REGION_EXECUTOR);
        }
        RegionWorkerWait.join(this, CompletableFuture.allOf(futures)); // SkyHand - Region workers wait for the level's thread
    }

    private void tickTileBlocks(final Tile unit, final int randomTickSpeed) {
        final long start = System.nanoTime();
        if (unit.members == null) {
            for (final LevelChunk chunk : unit.chunks) {
                this.level.tickChunk(chunk, randomTickSpeed);
            }
        } else {
            for (final Tile tile : unit.members) {
                for (final LevelChunk chunk : tile.chunks) {
                    this.level.tickChunk(chunk, randomTickSpeed);
                }
            }
        }
        unit.blockNanos = System.nanoTime() - start;
    }

    private void tickTileEntities(final Tile unit) {
        final long start = System.nanoTime();
        if (unit.members == null) {
            for (final Entity entity : unit.entities) {
                this.tickEntity(entity);
            }
        } else {
            for (final Tile tile : unit.members) {
                for (final Entity entity : tile.entities) {
                    this.tickEntity(entity);
                }
            }
        }
        unit.entityNanos = System.nanoTime() - start; // first pass of the tick: block entities add their time after
    }

    // SkyHand start - full regionized ticking
    private void tickTileBlockEntities(final Tile unit) {
        final long start = System.nanoTime();
        if (unit.members == null) {
            this.tickBlockEntityList(unit.blockEntities);
        } else {
            for (final Tile tile : unit.members) {
                this.tickBlockEntityList(tile.blockEntities);
            }
        }
        unit.entityNanos += System.nanoTime() - start;
    }
    // SkyHand end - full regionized ticking

    private void finishUnits() {
        for (final ObjectArrayList<Tile> phase : this.phases) {
            for (final Tile unit : phase) {
                final int chunks = unit.chunkCount();
                final int entities = unit.entityCount();
                final long cost = unit.blockNanos + (entities == 0 && unit.blockEntityCount() == 0 ? 0 : unit.entityNanos); // SkyHand - full regionized ticking
                unit.lastCost = cost;
                final int hash = unit.members == null ? Long.hashCode(unit.key) : ~Long.hashCode(unit.key);
                if (unit.members == null) {
                    this.recordPlayers(unit, unit, hash, chunks, entities, cost);
                } else {
                    for (final Tile tile : unit.members) {
                        this.recordPlayers(tile, unit, hash, chunks, entities, cost);
                    }
                }
                unit.entityNanos = 0;
            }
        }
        if (this.tickCount % 100 == 0) {
            this.logUnits("");
        }
    }

    private void recordPlayers(final Tile tile, final Tile unit, final int hash, final int chunks, final int entities, final long cost) {
        for (final ServerPlayer player : tile.players) {
            player.regionBlockTickNanos = unit.blockNanos;
            player.lastRegionChunkSize = chunks;
            player.lastRegionEntityAmount = entities;
            player.regionHash = hash;
            player.avgTickTimeNanos.add(cost);
        }
    }

    private void logUnits(final String suffix) {
        if (!DivineConfig.AsyncCategory.rctTickLog) { // SkyHand - tick log only on demand
            return;
        }
        final StringBuilder sb = new StringBuilder();
        for (final ObjectArrayList<Tile> phase : this.phases) {
            for (final Tile unit : phase) {
                sb.append("Region with ").append(unit.chunkCount()).append(" chunks and ").append(unit.entityCount()).append(" entities ticked for Players:\n");
                if (unit.members == null) {
                    this.appendPlayers(sb, unit);
                } else {
                    for (final Tile tile : unit.members) {
                        this.appendPlayers(sb, tile);
                    }
                }
            }
        }
        if (sb.isEmpty()) {
            return;
        }
        sb.append(suffix);
        final String text = sb.toString();
        REGION_EXECUTOR.execute(() -> this.writeTickLog(text));
    }

    // SkyHand start - tick log only on demand
    private synchronized void writeTickLog(final String text) {
        if (this.avgTimeLogger == null) {
            this.avgTimeLogger = new AvgTimeLogger(this.level.bukkitName);
        }
        this.avgTimeLogger.logTickTime(text);
    }
    // SkyHand end - tick log only on demand

    private void appendPlayers(final StringBuilder sb, final Tile tile) {
        for (final ServerPlayer player : tile.players) {
            final long avgNanos = Math.round(player.avgTickTimeNanos.average().orElse(0));
            sb.append("- ").append(player.displayName).append(" avg region tick time: ")
                .append(avgNanos / 1_000_000).append(" ms ")
                .append((avgNanos % 1_000_000) / 1_000).append(" us ")
                .append(avgNanos % 1_000).append(" ns\n");
        }
    }

    /**
     * Runs {@code task} with the current region worker marked as ticking {@code level}, so that thread checks done
     * under parallel world ticking accept this level and reject every other one.
     */
    public static void runInLevel(final ServerLevel level, final Runnable task) {
        if (!(Thread.currentThread() instanceof TickThread.RegionTickThread thread)) {
            task.run();
            return;
        }
        final ServerLevel previous = thread.currentlyTickingServerLevel;
        thread.currentlyTickingServerLevel = level;
        try {
            task.run();
        } finally {
            thread.currentlyTickingServerLevel = previous;
        }
    }

    public static void checkOwnership(final Level level, final int chunkX, final int chunkZ) {
        final Tile own = CURRENT_TILE.get();
        if (own == null || own.level != level) {
            checkTickRegionOwnership(level, chunkX, chunkZ); // SkyHand - scheduled ticks and block events per region
            return;
        }
        final int tileX = chunkX >> TILE_SHIFT;
        final int tileZ = chunkZ >> TILE_SHIFT;
        if (CoordinateUtils.getChunkKey(tileX, tileZ) == own.key || color(tileX, tileZ) != own.color) {
            return;
        }
        final Throwable trace = new Throwable("write from tile " + own.describe()
            + " into tile " + tileX + "," + tileZ + " of the same colour phase in " + level);
        final StackTraceElement[] stack = trace.getStackTrace();
        final String site = stack.length > 2 ? stack[1] + " <- " + stack[2] : String.valueOf(stack.length);
        if (REPORTED_VIOLATIONS.putIfAbsent(site, Boolean.TRUE) == null) {
            LOGGER.warn("Regionized chunk ticking ownership violation", trace);
        }
    }

    // SkyHand start - scheduled ticks and block events per region
    /** A write from a region's scheduled ticks or block events into another region's tiles (tiles of no region are free). */
    private static void checkTickRegionOwnership(final Level level, final int chunkX, final int chunkZ) {
        final TickRegion own = CURRENT_TICK_REGION.get();
        if (own == null || own.rct.level != level) {
            return;
        }
        final int region = own.rct.tickRegionOfTile.get(CoordinateUtils.getChunkKey(chunkX >> TILE_SHIFT, chunkZ >> TILE_SHIFT));
        if (region < 0 || region == own.region) {
            return;
        }
        final Throwable trace = new Throwable("write from tick region " + own.region + " into tick region " + region
            + " (chunk " + chunkX + "," + chunkZ + ") in " + level);
        final StackTraceElement[] stack = trace.getStackTrace();
        final String site = stack.length > 2 ? stack[1] + " <- " + stack[2] : String.valueOf(stack.length);
        if (REPORTED_VIOLATIONS.putIfAbsent(site, Boolean.TRUE) == null) {
            LOGGER.warn("Regionized chunk ticking ownership violation", trace);
        }
    }
    // SkyHand end - scheduled ticks and block events per region

    private static int color(final int tileX, final int tileZ) {
        return (tileX & 1) | ((tileZ & 1) << 1);
    }

    private static boolean mustTickOnMainThread(Entity entity) {
        return entity instanceof net.minecraft.world.entity.item.PrimedTnt
            // runs arbitrary commands, which can reach anything in any world
            || entity instanceof net.minecraft.world.entity.vehicle.minecart.MinecartCommandBlock
            // SkyHand - follows the entity it looks through, which another region may be moving or removing
            || entity instanceof ServerPlayer player && player.getCamera() != player;
    }

    private void tickEntity(Entity entity) {
        entity.activatedPriorityReset = false; // DivineMC - Dynamic Activation of Brain - matches the non-RCT entity tick path
        if (!entity.isRemoved() && !level.tickRateManager().isEntityFrozen(entity)) {
            if (entity.moonrise$isUpdatingSectionStatus()) {
                LOGGER.info("Skipping tick for entity {} as it is in the process of updating section status", entity);
                return;
            }
            entity.checkDespawn();
            // Paper - rewrite chunk system
            Entity vehicle = entity.getVehicle();
            if (vehicle != null) {
                if (!vehicle.isRemoved() && vehicle.hasPassenger(entity)) {
                    return;
                }

                entity.stopRiding();
            }

            level.guardEntityTick(level::tickNonPassenger, entity);
        }
    }

    @Override
    public void close() throws IOException {
        // SkyHand start - tick log only on demand
        synchronized (this) {
            if (this.avgTimeLogger != null) {
                this.avgTimeLogger.close();
            }
        }
        // SkyHand end - tick log only on demand
        super.close();
    }

    private static final class Tile {
        private final ServerLevel level;
        private final long key;
        private final int color;
        private final ObjectArrayList<LevelChunk> chunks = new ObjectArrayList<>();
        private final ObjectArrayList<Entity> entities = new ObjectArrayList<>();
        private final ObjectArrayList<ServerPlayer> players = new ObjectArrayList<>();
        private ObjectArrayList<TickingBlockEntity> blockEntities = NO_BLOCK_ENTITIES; // SkyHand - full regionized ticking - the tile's list in TileTickers, for this tick
        private final ObjectArrayList<Tile> members;
        private int lastAssigned = -1;
        private long blockNanos;
        private long entityNanos;
        private long lastCost;

        private Tile(final ServerLevel level, final long key, final int color) {
            this(level, key, color, null);
        }

        private Tile(final ServerLevel level, final long key, final int color, final ObjectArrayList<Tile> members) {
            this.level = level;
            this.key = key;
            this.color = color;
            this.members = members;
        }

        private static Tile region(final ServerLevel level, final int index) {
            return new Tile(level, index, -1, new ObjectArrayList<>());
        }

        private int chunkCount() {
            if (this.members == null) {
                return this.chunks.size();
            }
            int count = 0;
            for (final Tile tile : this.members) {
                count += tile.chunks.size();
            }
            return count;
        }

        private int entityCount() {
            if (this.members == null) {
                return this.entities.size();
            }
            int count = 0;
            for (final Tile tile : this.members) {
                count += tile.entities.size();
            }
            return count;
        }

        // SkyHand start - full regionized ticking
        private int blockEntityCount() {
            if (this.members == null) {
                return this.blockEntities.size();
            }
            int count = 0;
            for (final Tile tile : this.members) {
                count += tile.blockEntities.size();
            }
            return count;
        }
        // SkyHand end - full regionized ticking

        private String describe() {
            return this.members == null
                ? CoordinateUtils.getChunkX(this.key) + "," + CoordinateUtils.getChunkZ(this.key)
                : "player region " + this.key + " (" + this.members.size() + " tiles)";
        }
    }
}
