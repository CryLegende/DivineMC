package org.bxteam.divinemc.async;

import ca.spottedleaf.moonrise.common.list.IteratorSafeOrderedReferenceSet;
import ca.spottedleaf.moonrise.common.list.ReferenceList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The lists of a world's entities and chunks, changed by several region threads at the same time. */
@VanillaFeature
public class SharedListsTest {
    private static final int THREADS = 4;
    private static final int ELEMENTS = 800;
    private static final int ROUNDS = 150_000;

    /** Runs one changing task per thread, with {@code reader} looping beside them, and gives the first error back. */
    private static Throwable race(final java.util.function.IntConsumer changes, final Runnable reader) throws InterruptedException {
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicBoolean running = new AtomicBoolean(true);
        final CountDownLatch start = new CountDownLatch(1);
        final List<Thread> threads = new ArrayList<>();
        for (int thread = 0; thread < THREADS; thread++) {
            final int index = thread;
            threads.add(new Thread(() -> {
                try {
                    start.await();
                    changes.accept(index);
                } catch (final Throwable throwable) {
                    failure.compareAndSet(null, throwable);
                }
            }));
        }
        final Thread readerThread = new Thread(() -> {
            try {
                start.await();
                while (running.get()) {
                    reader.run();
                }
            } catch (final Throwable throwable) {
                failure.compareAndSet(null, throwable);
            }
        });
        threads.forEach(Thread::start);
        readerThread.start();
        start.countDown();
        for (final Thread thread : threads) {
            thread.join();
        }
        running.set(false);
        readerThread.join();
        return failure.get();
    }

    private static Object[][] elements() {
        final Object[][] elements = new Object[THREADS][ELEMENTS];
        for (final Object[] own : elements) {
            for (int i = 0; i < own.length; i++) {
                own[i] = new Object();
            }
        }
        return elements;
    }

    @Test
    public void theMobSpawningThreadMayWalkTheEntitiesWhileRegionsRemoveSome() throws InterruptedException {
        final IteratorSafeOrderedReferenceSet<Object> list = new IteratorSafeOrderedReferenceSet<>();
        final Object[][] elements = elements();
        final Set<Object> expected = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
        final Throwable failure = race(thread -> {
            final Random random = new Random(thread);
            final boolean[] present = new boolean[ELEMENTS];
            for (int round = 0; round < ROUNDS; round++) {
                final int i = random.nextInt(ELEMENTS);
                final Object element = elements[thread][i];
                assertTrue(present[i] ? list.remove(element) : list.add(element));
                present[i] = !present[i];
            }
            for (int i = 0; i < ELEMENTS; i++) {
                if (present[i]) {
                    expected.add(elements[thread][i]);
                }
            }
        }, () -> {
            final IteratorSafeOrderedReferenceSet.Iterator<Object> iterator = list.iterator(IteratorSafeOrderedReferenceSet.ITERATOR_FLAG_SEE_ADDITIONS);
            try {
                while (iterator.hasNext()) {
                    iterator.next();
                }
            } finally {
                iterator.finishedIterating();
            }
        });
        assertNull(failure, () -> String.valueOf(failure));

        final Set<Object> walked = Collections.newSetFromMap(new IdentityHashMap<>());
        for (final Iterator<Object> iterator = list.unsafeIterator(); iterator.hasNext(); ) {
            assertTrue(walked.add(iterator.next()), "an entity is there twice");
        }
        assertEquals(expected, walked);
        assertEquals(expected.size(), list.size());
    }

    @Test
    public void chunkListsKeepExactlyWhatWasAdded() throws InterruptedException {
        final ReferenceList<Object> list = new ReferenceList<>();
        final Object[][] elements = elements();
        final Set<Object> expected = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
        final Throwable failure = race(thread -> {
            final Random random = new Random(thread);
            final boolean[] present = new boolean[ELEMENTS];
            for (int round = 0; round < ROUNDS; round++) {
                final int i = random.nextInt(ELEMENTS);
                final Object element = elements[thread][i];
                assertTrue(present[i] ? list.remove(element) : list.add(element));
                present[i] = !present[i];
                assertEquals(present[i], list.contains(element));
            }
            for (int i = 0; i < ELEMENTS; i++) {
                if (present[i]) {
                    expected.add(elements[thread][i]);
                }
            }
        }, () -> {
            final int size = list.size();
            final Object[] raw = list.getRawDataUnchecked();
            for (int i = 0; i < size; i++) {
                final Object ignored = raw[i]; // never out of bounds when the size was read first
            }
        });
        assertNull(failure, () -> String.valueOf(failure));

        final Set<Object> walked = Collections.newSetFromMap(new IdentityHashMap<>());
        for (final Object element : list) {
            assertTrue(walked.add(element), "a chunk is there twice");
        }
        assertEquals(expected, walked);
        assertEquals(expected.size(), list.size());
    }

    @Test
    public void aListIsASetWithAnOrder() {
        final ReferenceList<Object> list = new ReferenceList<>();
        final Object a = new Object();
        final Object b = new Object();
        final Object c = new Object();
        assertTrue(list.add(a));
        assertFalse(list.add(a), "the same element twice");
        assertTrue(list.add(b));
        assertTrue(list.add(c));
        assertEquals(3, list.size());

        final ReferenceList<Object> copy = list.copy();
        assertTrue(list.remove(a));
        assertFalse(list.remove(a));
        assertArrayEquals(new Object[] {c, b}, list.toArray(new Object[0]), "the last element takes the place of the removed one");
        assertArrayEquals(new Object[] {a, b, c}, copy.toArray(new Object[0]), "a copy has the elements and does not follow the list");
        assertTrue(copy.contains(a));

        for (final Iterator<Object> iterator = copy.iterator(); iterator.hasNext(); ) {
            if (iterator.next() != b) {
                iterator.remove();
            }
        }
        assertArrayEquals(new Object[] {b}, copy.toArray(new Object[0]));

        list.clear();
        assertTrue(list.isEmpty());
        assertFalse(list.contains(b));
        assertTrue(list.add(b));
        assertArrayEquals(new Object[] {b}, list.toArray(new Object[0]));
    }
}
