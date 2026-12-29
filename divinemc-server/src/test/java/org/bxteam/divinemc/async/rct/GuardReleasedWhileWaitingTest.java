package org.bxteam.divinemc.async.rct;

import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredListener;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SkyHand: a handler that waits for a chunk on a region thread does not keep the rest of its plugin waiting, and has its lock again afterwards. */
@VanillaFeature
class GuardReleasedWhileWaitingTest {
    private static final class Something extends Event {
        private static final HandlerList HANDLERS = new HandlerList();

        @Override
        public HandlerList getHandlers() {
            return HANDLERS;
        }
    }

    private interface Body {
        void run() throws Exception;
    }

    private static Plugin plugin(final String name) {
        return (Plugin) Proxy.newProxyInstance(GuardReleasedWhileWaitingTest.class.getClassLoader(), new Class<?>[] {Plugin.class}, (proxy, method, args) -> switch (method.getName()) {
            case "getName", "toString" -> name;
            case "hashCode" -> name.hashCode();
            case "equals" -> args[0] instanceof Plugin other && name.equals(other.getName());
            case "isEnabled" -> true;
            default -> throw new UnsupportedOperationException(method.getName());
        });
    }

    private static void call(final Plugin plugin, final Body body) {
        try {
            PluginEventGuard.call(PluginEventGuard.entry(plugin), new RegisteredListener(new Listener() {}, (listener, event) -> {
                try {
                    body.run();
                } catch (final Exception e) {
                    throw new RuntimeException(e);
                }
            }, EventPriority.NORMAL, plugin, false), new Something());
        } catch (final Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static long millis(final Runnable action) {
        final long start = System.nanoTime();
        action.run();
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    @AfterEach
    void clear() {
        PluginEventGuard.reset();
    }

    @Test
    @Timeout(30)
    void thePluginIsFreeDuringTheWaitAndGuardedAfterwards() throws Exception {
        PluginEventGuard.reset();
        final Plugin plugin = plugin("A");
        final CountDownLatch waiting = new CountDownLatch(1);
        final CountDownLatch loaded = new CountDownLatch(1);
        final CountDownLatch guardedAgain = new CountDownLatch(1);
        final CountDownLatch end = new CountDownLatch(1);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Thread region = new Thread(() -> call(plugin, () -> {
            final Runnable takeAgain = PluginEventGuard.releaseForWait();
            waiting.countDown();
            assertTrue(loaded.await(10, TimeUnit.SECONDS));
            takeAgain.run();
            guardedAgain.countDown();
            assertTrue(end.await(10, TimeUnit.SECONDS));
        }), "region");
        region.setUncaughtExceptionHandler((thread, throwable) -> failure.set(throwable));
        region.start();

        assertTrue(waiting.await(10, TimeUnit.SECONDS));
        call(plugin, () -> {}); // classes loaded
        final long during = millis(() -> call(plugin, () -> {}));
        loaded.countDown();
        assertTrue(guardedAgain.await(10, TimeUnit.SECONDS));
        final long after = millis(() -> call(plugin, () -> {}));
        end.countDown();
        region.join(10_000);

        assertNull(failure.get());
        assertTrue(during < 25, () -> "waited " + during + " ms for a plugin whose handler is itself waiting");
        assertTrue(after >= 45, () -> "only waited " + after + " ms for a handler at work: it does not have its lock again");
        assertTrue(millis(() -> call(plugin, () -> {})) < 25, "the lock is free once the handler is over");
    }

    @Test
    @Timeout(60)
    void twoThreadsTakingTheSameTwoLocksAgainDoNotWaitForEachOther() throws Exception {
        PluginEventGuard.reset();
        final Plugin a = plugin("A");
        final Plugin b = plugin("B");
        final Thread[] threads = new Thread[2];
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        for (int i = 0; i < threads.length; i++) {
            final Plugin outer = i == 0 ? a : b;
            final Plugin inner = i == 0 ? b : a;
            threads[i] = new Thread(() -> {
                for (int round = 0; round < 20_000; round++) {
                    call(outer, () -> call(inner, () -> PluginEventGuard.releaseForWait().run()));
                }
            }, "region " + i);
            threads[i].setUncaughtExceptionHandler((thread, throwable) -> failure.set(throwable));
        }
        final long took = millis(() -> {
            try {
                for (final Thread thread : threads) {
                    thread.start();
                }
                for (final Thread thread : threads) {
                    thread.join(50_000);
                }
            } catch (final InterruptedException e) {
                throw new RuntimeException(e);
            }
        });
        assertNull(failure.get());
        assertTrue(took < 20_000, () -> took + " ms");
        assertTrue(millis(() -> call(a, () -> call(b, () -> {}))) < 25, "no lock left behind");
    }
}
