package org.bxteam.divinemc;

import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.support.environment.VanillaFeature;
import org.bxteam.divinemc.util.collections.ConcurrentLongSet;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SkyHand: the lock-free set behind the « is this chunk ticking? » checks answers exactly like a plain set, and readers on
 * other threads never fail or see a key that was never added while the chunk system adds and removes keys.
 */
@VanillaFeature
class ConcurrentLongSetTest {
    @Test
    void sameAnswersAsAPlainSet() {
        final Random random = new Random(42);
        final LongSet expected = new LongOpenHashSet();
        final ConcurrentLongSet set = new ConcurrentLongSet();
        for (int i = 0; i < 200_000; i++) {
            final long key = random.nextInt(5_000) - 2_500L + ((long) random.nextInt(3) << 32);
            switch (random.nextInt(3)) {
                case 0 -> assertEquals(expected.add(key), set.add(key));
                case 1 -> assertEquals(expected.remove(key), set.remove(key));
                default -> assertEquals(expected.contains(key), set.contains(key));
            }
            if ((i & 1023) == 0) {
                assertEquals(expected.size(), set.size());
            }
        }
        final ConcurrentLongSet zero = new ConcurrentLongSet();
        assertTrue(zero.add(0L));
        assertTrue(zero.contains(0L));
        assertFalse(zero.add(0L));
        assertTrue(zero.remove(0L));
        assertFalse(zero.contains(0L));
        assertTrue(zero.isEmpty());
        final LongSet seen = new LongOpenHashSet();
        for (final LongIterator it = set.iterator(); it.hasNext(); ) {
            seen.add(it.nextLong());
        }
        assertEquals(expected, seen);
    }

    @Test
    void readersOnOtherThreads() throws InterruptedException {
        final ConcurrentLongSet set = new ConcurrentLongSet();
        final long stable = 7L << 32 | 3L;
        set.add(stable);
        final AtomicBoolean stop = new AtomicBoolean();
        final AtomicLong wrong = new AtomicLong();
        final CountDownLatch done = new CountDownLatch(4);
        for (int t = 0; t < 4; t++) {
            new Thread(() -> {
                try {
                    while (!stop.get()) {
                        if (!set.contains(stable) || set.contains(-1L)) {
                            wrong.incrementAndGet();
                        }
                    }
                } finally {
                    done.countDown();
                }
            }).start();
        }
        final Random random = new Random(1);
        for (int i = 0; i < 2_000_000; i++) {
            final long key = random.nextInt(100_000);
            if ((i & 1) == 0) {
                set.add(key);
            } else {
                set.remove(key);
            }
        }
        stop.set(true);
        done.await();
        assertEquals(0L, wrong.get());
    }
}
