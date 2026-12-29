package org.bxteam.divinemc.async.rct;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import org.bukkit.support.environment.VanillaFeature;
import org.bxteam.divinemc.block.TickerList;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SkyHand: whatever happens to the level's list (block entities placed, removed, chunks loaded, a plugin that takes tickers out
 * and puts its own in), each tile has the tickers and the order that sorting the whole list again would give.
 */
@VanillaFeature
class TileTickersTest {
    private static final class Ticker implements TickingBlockEntity {
        private final BlockPos pos;
        private boolean removed;

        private Ticker(final BlockPos pos) {
            this.pos = pos;
        }

        @Override
        public void tick() {
        }

        @Override
        public boolean isRemoved() {
            return this.removed;
        }

        @Override
        public BlockPos getPos() {
            return this.pos;
        }

        @Override
        public String getType() {
            return "test";
        }
    }

    private static Ticker somewhere(final Random random) {
        return new Ticker(new BlockPos(random.nextInt(-700, 700), random.nextInt(-64, 320), random.nextInt(-700, 700)));
    }

    private static Map<Long, List<TickingBlockEntity>> sorted(final List<TickingBlockEntity> tickers) {
        final Map<Long, List<TickingBlockEntity>> byTile = new LinkedHashMap<>();
        for (final TickingBlockEntity ticker : tickers) {
            if (!ticker.isRemoved()) {
                byTile.computeIfAbsent(ticker.skyhand$tileKey(), key -> new ArrayList<>()).add(ticker);
            }
        }
        return byTile;
    }

    private static void check(final TileTickers tiles, final TickerList tickers) {
        final Map<Long, List<TickingBlockEntity>> expected = sorted(tickers);
        final Map<Long, List<TickingBlockEntity>> actual = new LinkedHashMap<>();
        for (final TileTickers.Group group : tiles.groups()) {
            final List<TickingBlockEntity> alive = group.tickers.stream().filter(ticker -> !ticker.isRemoved()).toList();
            if (!alive.isEmpty()) {
                assertTrue(actual.put(group.key, alive) == null, "a tile listed twice");
            }
            assertEquals(group.tickers, tiles.of(group.key, new ObjectArrayList<>()));
        }
        assertEquals(expected, actual);
    }

    /** Block entities come and go every single tick, as when players fly over islands: the removed ones are still let go. */
    @Test
    void removedTickersDoNotPileUp() {
        final Random random = new Random(211);
        final TickerList tickers = new TickerList();
        final TileTickers tiles = new TileTickers();
        for (int tick = 1; tick <= 2000; tick++) {
            for (int i = 0; i < 50; i++) {
                tickers.add(somewhere(random));
            }
            if (tickers.size() > 50) {
                for (int i = 0; i < tickers.size() - 50; i++) {
                    ((Ticker) tickers.get(i)).removed = true;
                }
            }
            tiles.update(tickers, tick);
            check(tiles, tickers);
            assertTrue(tickers.size() <= 50 * 21, () -> tickers.size() + " tickers kept for 50 alive");
        }
    }

    @Test
    void sameAsSortingEverythingAgain() {
        final Random random = new Random(210);
        final TickerList tickers = new TickerList();
        final TileTickers tiles = new TileTickers();
        for (int tick = 0; tick < 3000; tick++) {
            for (int added = random.nextInt(4); added > 0; added--) {
                tickers.add(somewhere(random));
            }
            if (random.nextInt(40) == 0) { // a chunk loads
                final List<TickingBlockEntity> chunk = new ArrayList<>();
                for (int i = random.nextInt(60); i > 0; i--) {
                    chunk.add(somewhere(random));
                }
                tickers.addAll(chunk);
            }
            for (int removed = random.nextInt(4); removed > 0 && !tickers.isEmpty(); removed--) {
                ((Ticker) tickers.get(random.nextInt(tickers.size()))).removed = true;
            }
            if (!tickers.isEmpty()) {
                switch (random.nextInt(120)) { // a plugin works on the list
                    case 0 -> tickers.remove(random.nextInt(tickers.size()));
                    case 1 -> tickers.set(random.nextInt(tickers.size()), somewhere(random));
                    case 2 -> tickers.add(random.nextInt(tickers.size()), somewhere(random));
                    case 3 -> tickers.removeIf(TickingBlockEntity::isRemoved);
                    case 4 -> tickers.remove(tickers.get(random.nextInt(tickers.size())));
                    case 5 -> tickers.replaceAll(ticker -> random.nextInt(9) == 0 ? somewhere(random) : ticker);
                    case 6 -> tiles.clear();
                    case 9 -> tickers.addAll(random.nextInt(tickers.size()), it.unimi.dsi.fastutil.objects.ObjectList.of(somewhere(random), somewhere(random)));
                    case 7 -> {
                        final var iterator = tickers.listIterator();
                        iterator.next();
                        iterator.set(somewhere(random));
                    }
                    case 8 -> {
                        final var iterator = tickers.iterator();
                        iterator.next();
                        iterator.remove();
                    }
                    default -> {
                    }
                }
            }
            tiles.update(tickers, tick);
            check(tiles, tickers);
        }
        assertTrue(tickers.stream().filter(TickingBlockEntity::isRemoved).count() < 1000, "removed tickers are let go");
        for (final TickingBlockEntity ticker : tickers) {
            ((Ticker) ticker).removed = true;
        }
        for (int tick = 1; tick <= 200; tick++) {
            tiles.update(tickers, tick);
        }
        assertTrue(tickers.isEmpty() && tiles.groups().size() < 10, "and so are empty tiles");
    }
}
