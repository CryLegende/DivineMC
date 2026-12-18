package org.bxteam.divinemc.async.rct;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bukkit.plugin.Plugin;
import org.bukkit.support.environment.VanillaFeature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * SkyHand: the lock-free lookup of the plugin guard gives each plugin the same entry (so the same lock) as the map it caches,
 * from every thread, and forgets it exactly when the map does (config reload, plugin unload).
 */
@VanillaFeature
class PluginEventGuardLookupTest {
    /** A plugin as Bukkit's PluginBase sees it: equal and hashed by name. */
    private static Plugin plugin(final String name) {
        return (Plugin) Proxy.newProxyInstance(PluginEventGuardLookupTest.class.getClassLoader(), new Class<?>[] {Plugin.class}, (proxy, method, args) -> switch (method.getName()) {
            case "getName" -> name;
            case "hashCode" -> name.hashCode();
            case "equals" -> args[0] instanceof Plugin other && name.equals(other.getName());
            case "toString" -> name;
            default -> throw new UnsupportedOperationException(method.getName());
        });
    }

    @AfterEach
    void clear() {
        PluginEventGuard.reset();
    }

    @Test
    void sameEntryAsTheMap() {
        PluginEventGuard.reset();
        final List<Plugin> plugins = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            plugins.add(plugin("Plugin" + i));
        }
        final List<PluginEventGuard.Entry> first = new ArrayList<>();
        for (final Plugin plugin : plugins) {
            first.add(PluginEventGuard.entry(plugin));
        }
        final Set<PluginEventGuard.Entry> distinct = new HashSet<>(first);
        assertEquals(plugins.size(), distinct.size(), "one entry per plugin");
        for (int round = 0; round < 3; round++) {
            for (int i = 0; i < plugins.size(); i++) {
                assertSame(first.get(i), PluginEventGuard.entry(plugins.get(i)));
            }
        }
    }

    @Test
    void resetAndForgetDropTheCachedEntry() {
        PluginEventGuard.reset();
        final Plugin a = plugin("A");
        final Plugin b = plugin("B");
        final PluginEventGuard.Entry entryA = PluginEventGuard.entry(a);
        final PluginEventGuard.Entry entryB = PluginEventGuard.entry(b);

        PluginEventGuard.forget(a);
        final PluginEventGuard.Entry againA = PluginEventGuard.entry(a);
        assertNotSame(entryA, againA, "forget gives the plugin a new entry");
        assertSame(entryB, PluginEventGuard.entry(b), "forget leaves the other plugins' entries");

        // a new instance of a reloaded plugin with the same name gets the map's entry, as before
        final Plugin reloadedA = plugin("A");
        assertSame(againA, PluginEventGuard.entry(reloadedA));

        PluginEventGuard.reset();
        assertNotSame(againA, PluginEventGuard.entry(a), "a reset gives every plugin a new entry");
        assertNotSame(entryB, PluginEventGuard.entry(b));
    }

    @Test
    void oneEntryPerPluginAcrossThreads() throws InterruptedException {
        PluginEventGuard.reset();
        final List<Plugin> plugins = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            plugins.add(plugin("Threaded" + i));
        }
        final ConcurrentHashMap<Plugin, Set<PluginEventGuard.Entry>> seen = new ConcurrentHashMap<>();
        final AtomicBoolean failed = new AtomicBoolean();
        final int threads = 6;
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int offset = t;
            new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < 20_000; i++) {
                        final Plugin plugin = plugins.get((i * 7 + offset) % plugins.size());
                        seen.computeIfAbsent(plugin, p -> ConcurrentHashMap.newKeySet()).add(PluginEventGuard.entry(plugin));
                    }
                } catch (final Throwable throwable) {
                    failed.set(true);
                } finally {
                    done.countDown();
                }
            }, "test region thread " + t).start();
        }
        start.countDown();
        done.await();
        assertFalse(failed.get());
        for (final Plugin plugin : plugins) {
            assertEquals(1, seen.get(plugin).size(), "every thread got the same entry for " + plugin);
        }
    }

    /**
     * Not a pass/fail check: prints the cost of one lookup from 6 threads at once (the region threads), with as many plugins
     * as Opale. The map side is keyed by name, hashed like Bukkit's PluginBase (cached String hash), as the guard's map was.
     */
    @Test
    void lookupCost() throws InterruptedException {
        PluginEventGuard.reset();
        final List<Plugin> plugins = new ArrayList<>();
        final List<String> names = new ArrayList<>();
        for (int i = 0; i < 220; i++) {
            plugins.add(plugin("Bench" + i));
            names.add("Bench" + i);
        }
        final ConcurrentHashMap<String, Object> map = new ConcurrentHashMap<>();
        for (int i = 0; i < plugins.size(); i++) {
            map.put(names.get(i), PluginEventGuard.entry(plugins.get(i)));
        }
        for (int run = 0; run < 3; run++) {
            final long mapNanos = timeOnThreads(names, name -> map.computeIfAbsent(name, n -> new Object()));
            final long fastNanos = timeOnThreads(plugins, PluginEventGuard::entry);
            System.out.printf("plugin guard lookup, 6 threads: map %.1f ns, fast %.1f ns per call%n", mapNanos / 6e6, fastNanos / 6e6);
        }
    }

    private static <K> long timeOnThreads(final List<K> keys, final java.util.function.Function<K, Object> lookup) throws InterruptedException {
        final int threads = 6;
        final int calls = 1_000_000;
        final long[] nanos = new long[threads];
        final Object[] sink = new Object[threads];
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int index = t;
            new Thread(() -> {
                try {
                    start.await();
                    final long begin = System.nanoTime();
                    Object last = null;
                    for (int i = 0; i < calls; i++) {
                        last = lookup.apply(keys.get((i * 31 + index) % keys.size()));
                    }
                    nanos[index] = System.nanoTime() - begin;
                    sink[index] = last;
                } catch (final InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }).start();
        }
        start.countDown();
        done.await();
        long total = 0;
        for (final long n : nanos) {
            total += n;
        }
        return total;
    }
}
