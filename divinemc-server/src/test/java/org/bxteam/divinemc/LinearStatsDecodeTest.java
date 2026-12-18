package org.bxteam.divinemc;

import com.google.gson.JsonObject;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.JsonOps;
import java.lang.reflect.Field;
import java.util.Map;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.stats.ServerStatsCounter;
import net.minecraft.stats.Stat;
import net.minecraft.stats.StatType;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SkyHand: a statistics file read with the linear decode gives the same statistics, and the same errors and partial result for
 * entries the game no longer knows, as the game's own codec.
 */
@VanillaFeature
class LinearStatsDecodeTest {
    @SuppressWarnings("unchecked")
    private static Codec<Map<Stat<?>, Integer>> codec(final String field) throws ReflectiveOperationException {
        final Field declared = ServerStatsCounter.class.getDeclaredField(field);
        declared.setAccessible(true);
        return (Codec<Map<Stat<?>, Integer>>) declared.get(null);
    }

    /** Every statistic the game has, as in the biggest veteran files but larger. */
    private static JsonObject allStats(final boolean withUnknownEntries) {
        final JsonObject stats = new JsonObject();
        int value = 1;
        for (final StatType<?> type : BuiltInRegistries.STAT_TYPE) {
            final JsonObject values = new JsonObject();
            final Registry<?> registry = type.getRegistry();
            for (final var key : registry.keySet()) {
                values.addProperty(key.toString(), value++);
            }
            if (withUnknownEntries) {
                values.addProperty("minecraft:no_such_" + value, 7);
                values.addProperty(registry.keySet().iterator().next().toString().replace("minecraft:", "minecraft:gone_"), 8);
            }
            stats.add(BuiltInRegistries.STAT_TYPE.getKey(type).toString(), values);
        }
        if (withUnknownEntries) {
            final JsonObject unknownType = new JsonObject();
            unknownType.addProperty("minecraft:stone", 3);
            stats.add("minecraft:no_such_type", unknownType);
        }
        return stats;
    }

    @Test
    void sameStatistics() throws ReflectiveOperationException {
        final JsonObject json = allStats(false);
        final DataResult<Map<Stat<?>, Integer>> vanilla = codec("STATS_CODEC").parse(JsonOps.INSTANCE, json);
        final DataResult<Map<Stat<?>, Integer>> linear = codec("LINEAR_STATS_CODEC").parse(JsonOps.INSTANCE, json);
        assertTrue(vanilla.isSuccess());
        assertTrue(linear.isSuccess());
        assertEquals(vanilla.getOrThrow(), linear.getOrThrow());
        assertTrue(linear.getOrThrow().size() > 3_000, "the test file holds every statistic");
    }

    @Test
    void sameErrorsAndPartialResult() throws ReflectiveOperationException {
        final JsonObject json = allStats(true);
        final DataResult<Map<Stat<?>, Integer>> vanilla = codec("STATS_CODEC").parse(JsonOps.INSTANCE, json);
        final DataResult<Map<Stat<?>, Integer>> linear = codec("LINEAR_STATS_CODEC").parse(JsonOps.INSTANCE, json);
        assertTrue(vanilla.isError());
        assertTrue(linear.isError());
        assertEquals(vanilla.error().orElseThrow().message(), linear.error().orElseThrow().message());
        assertEquals(vanilla.resultOrPartial().orElseThrow(), linear.resultOrPartial().orElseThrow());
    }

    /** Not a pass/fail check: prints the decode time of the whole file, game codec vs linear. */
    @Test
    void decodeCost() throws ReflectiveOperationException {
        final JsonObject json = allStats(false);
        final Codec<Map<Stat<?>, Integer>> vanilla = codec("STATS_CODEC");
        final Codec<Map<Stat<?>, Integer>> linear = codec("LINEAR_STATS_CODEC");
        for (int run = 0; run < 5; run++) {
            long start = System.nanoTime();
            final int a = vanilla.parse(JsonOps.INSTANCE, json).getOrThrow().size();
            final long vanillaNanos = System.nanoTime() - start;
            start = System.nanoTime();
            final int b = linear.parse(JsonOps.INSTANCE, json).getOrThrow().size();
            final long linearNanos = System.nanoTime() - start;
            System.out.printf("stats decode, %d entries: game codec %.2f ms, linear %.2f ms%n", a, vanillaNanos / 1e6, linearNanos / 1e6);
            assertEquals(a, b);
        }
    }
}
