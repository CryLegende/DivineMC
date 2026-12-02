package org.bxteam.divinemc.async.rct;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiConsumer;
import java.util.function.ToIntFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.LevelTicks;
import net.minecraft.world.ticks.ScheduledTick;
import net.minecraft.world.ticks.TickPriority;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Scheduled ticks per region must keep a LevelTicks subclass's tick override in the path (plugins wrap the ticker to see
 * what scheduled ticks change) and run each region's ticks in the order the vanilla path would.
 */
@VanillaFeature
class LevelTicksPerRegionTest {
    private static final String BLOCK = "block";
    private static final String OTHER = "other";
    private static final String REGION_THREAD = "test region thread";
    private static final ToIntFunction<BlockPos> REGION_OF = pos -> pos.getX() >= 4096 ? -1 : pos.getX() >= 512 ? 1 : 0;

    private final ExecutorService pool = Executors.newFixedThreadPool(2, task -> new Thread(task, REGION_THREAD));
    private final LevelTicks.RegionRunner runner = (regions, task) -> {
        final CompletableFuture<?>[] futures = new CompletableFuture<?>[regions.length];
        for (int i = 0; i < regions.length; i++) {
            final int index = i;
            futures[i] = CompletableFuture.runAsync(() -> task.accept(index), this.pool);
        }
        CompletableFuture.allOf(futures).join();
    };

    @AfterEach
    void shutdown() {
        this.pool.shutdownNow();
    }

    /** A plugin-style subclass: its override wraps the ticker and records where the wrapper ran. */
    private static final class WrappingTicks extends LevelTicks<String> {
        private final List<String> wrapperThreads = Collections.synchronizedList(new ArrayList<>());

        private WrappingTicks() {
            super(chunk -> true);
        }

        @Override
        public void tick(final long currentTick, final int maxTicksToProcess, final BiConsumer<BlockPos, String> output) {
            super.tick(currentTick, maxTicksToProcess, (pos, type) -> {
                this.wrapperThreads.add(Thread.currentThread().getName());
                output.accept(pos, type);
            });
        }
    }

    private static List<ScheduledTick<String>> schedule(final boolean withTickOutsideRegions) {
        final Random random = new Random(42L);
        final List<ScheduledTick<String>> ticks = new ArrayList<>();
        final TickPriority[] priorities = TickPriority.values();
        long subTick = 0;
        for (int i = 0; i < 40; i++) {
            final int x = (i % 3 == 0 ? 1024 : 0) + (i % 2) * 16 + i % 16;
            ticks.add(new ScheduledTick<>(i % 4 == 0 ? OTHER : BLOCK, new BlockPos(x, 64 + i, i % 16), 5 + random.nextInt(6),
                priorities[random.nextInt(priorities.length)], subTick++));
        }
        if (withTickOutsideRegions) {
            ticks.add(new ScheduledTick<>(BLOCK, new BlockPos(8192, 64, 0), 7, TickPriority.NORMAL, subTick));
        }
        return ticks;
    }

    private static <L extends LevelTicks<String>> L fill(final L levelTicks, final List<ScheduledTick<String>> ticks) {
        for (final int chunkX : new int[] {0, 1, 64, 65, 512}) {
            levelTicks.addContainer(new ChunkPos(chunkX, 0), new LevelChunkTicks<>());
        }
        for (final ScheduledTick<String> tick : ticks) {
            levelTicks.schedule(tick);
        }
        return levelTicks;
    }

    private static List<BlockPos> vanillaOrder(final List<ScheduledTick<String>> ticks) {
        final List<BlockPos> order = new ArrayList<>();
        fill(new LevelTicks<String>(chunk -> true), ticks).tick(10L, 65536, (pos, type) -> order.add(pos));
        return order;
    }

    private static List<BlockPos> inRegion(final List<BlockPos> order, final int region) {
        final List<BlockPos> part = new ArrayList<>();
        for (final BlockPos pos : order) {
            if (REGION_OF.applyAsInt(pos) == region) {
                part.add(pos);
            }
        }
        return part;
    }

    @Test
    void regionsRunThroughTheSubclassOverrideInVanillaOrder() {
        final List<ScheduledTick<String>> ticks = schedule(false);
        final List<BlockPos> vanilla = vanillaOrder(ticks);
        final WrappingTicks wrapping = fill(new WrappingTicks(), ticks);
        final List<BlockPos> ran = Collections.synchronizedList(new ArrayList<>());

        wrapping.tickPerRegion(10L, 65536, (pos, type) -> ran.add(pos), REGION_OF, 2, this.runner, type -> false);

        assertEquals(ticks.size(), vanilla.size());
        assertEquals(ticks.size(), ran.size());
        assertEquals(ticks.size(), wrapping.wrapperThreads.size(), "every tick went through the override's wrapper");
        assertTrue(wrapping.wrapperThreads.stream().allMatch(REGION_THREAD::equals), "the wrapper ran on the region threads");
        for (final int region : new int[] {0, 1}) {
            assertEquals(inRegion(vanilla, region), inRegion(new ArrayList<>(ran), region), "region " + region + " runs in the vanilla order");
        }
    }

    @Test
    void aTickOutsideEveryRegionRunsTheVanillaWayThroughTheOverride() {
        final List<ScheduledTick<String>> ticks = schedule(true);
        final WrappingTicks wrapping = fill(new WrappingTicks(), ticks);
        final List<BlockPos> ran = new ArrayList<>();

        wrapping.tickPerRegion(10L, 65536, (pos, type) -> ran.add(pos), REGION_OF, 2, this.runner, type -> false);

        assertEquals(vanillaOrder(ticks), ran);
        assertEquals(ticks.size(), wrapping.wrapperThreads.size());
        assertTrue(wrapping.wrapperThreads.stream().allMatch(Thread.currentThread().getName()::equals), "serial, on the calling thread");
    }
}
