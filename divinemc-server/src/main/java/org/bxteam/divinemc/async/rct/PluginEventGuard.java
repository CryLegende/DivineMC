package org.bxteam.divinemc.async.rct;

import ca.spottedleaf.moonrise.common.util.TickThread;
import io.papermc.paper.plugin.provider.classloader.ConfiguredPluginClassLoader;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import net.minecraft.server.MinecraftServer;
import org.bukkit.event.Event;
import org.bukkit.event.EventException;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredListener;
import org.bxteam.divinemc.config.DivineConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * SkyHand - plugin guard.
 *
 * <p>With parallel world ticking and regionized chunk ticking, synchronous events fire on world and region threads, several
 * at a time. A plugin written for a single tick thread keeps its state in plain maps and counters and breaks silently when
 * two of its handlers run at once. This guard gives every such plugin what it was written for: its handlers called from
 * those threads run one at a time (one lock per plugin), while Minecraft's own work and the handlers of thread-safe plugins
 * stay parallel.</p>
 *
 * <p>A plugin runs unguarded when its plugin.yml or paper-plugin.yml says {@code folia-supported: true} (built for region
 * threads) or when it is listed in {@code plugin-guard.parallel-plugins}. The main thread never takes a lock: it does not
 * run while the worlds tick. A handler that cannot get its plugin's lock within {@code plugin-guard.timeout-ms} (two plugins
 * waiting on locks outside the guard) runs without it, so the guard can never freeze the server; that case is logged. A
 * handler reached from inside another guarded handler never waits (no hold-and-wait, so two plugins calling each other from
 * two threads cannot deadlock): if its plugin is busy elsewhere, that nested call runs unguarded.</p>
 */
public final class PluginEventGuard {
    private static final Logger LOGGER = LoggerFactory.getLogger("DivineMC Plugin Guard");
    private static final Pattern FOLIA_SUPPORTED = Pattern.compile("(?m)^folia-supported:\\s*['\"]?true['\"]?\\s*$");
    private static final Map<Plugin, Entry> ENTRIES = new ConcurrentHashMap<>();
    // SkyHand start - plugin guard fast lookup
    /**
     * The entries of ENTRIES already asked for, by plugin identity, read without any lock on every handler call (see entry()).
     * Never modified once published: a new plugin publishes a new table. Only holds entries still in ENTRIES (FAST_LOCK).
     */
    private static volatile FastEntries FAST = FastEntries.EMPTY;
    private static final Object FAST_LOCK = new Object();
    // SkyHand end - plugin guard fast lookup
    /** LevelTicks subclasses seen, with the decision last logged for each (see levelTicksMayRunPerRegion). */
    private static final Map<Class<?>, Boolean> LEVEL_TICKS_DECISIONS = new ConcurrentHashMap<>();
    private static final AtomicLong NEXT_REPORT = new AtomicLong();
    private static final java.util.concurrent.atomic.AtomicInteger NEXT_ORDER = new java.util.concurrent.atomic.AtomicInteger(); // SkyHand - a region worker waiting for a chunk lets go of the guard locks
    private static final long WARN_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
    /** Guard locks this thread holds right now (handlers of guarded plugins on the stack). */
    private static final ThreadLocal<int[]> HELD = ThreadLocal.withInitial(() -> new int[1]);

    private PluginEventGuard() {
    }

    public static final class Entry {
        private final String name;
        private final boolean parallel;
        private final String reason;
        private final ReentrantLock lock = new ReentrantLock();
        private final int order = NEXT_ORDER.getAndIncrement(); // SkyHand - a region worker waiting for a chunk lets go of the guard locks
        /** When a wait for this lock last ended in vain (see call). */
        private volatile long lastTimeout = System.nanoTime() - TimeUnit.HOURS.toNanos(1);
        private final LongAdder calls = new LongAdder();
        private final LongAdder contended = new LongAdder();
        private final LongAdder waitNanos = new LongAdder();
        private final LongAdder timeouts = new LongAdder();
        private final LongAdder nestedUnguarded = new LongAdder();
        private final AtomicLong nextWarn = new AtomicLong();
        /** Per event class, per listener class (plugin-guard.report-handlers). */
        private final ConcurrentHashMap<Class<?>, ConcurrentHashMap<Class<?>, Handler>> handlers = new ConcurrentHashMap<>();

        private Entry(final String name, final boolean parallel, final String reason) {
            this.name = name;
            this.parallel = parallel;
            this.reason = reason;
        }
    }

    /** One listener class's handlers of one event, for the report. */
    private static final class Handler {
        private final String name;
        private final LongAdder calls = new LongAdder();
        private final LongAdder contended = new LongAdder();
        private final LongAdder waitNanos = new LongAdder();
        private final LongAdder nested = new LongAdder();
        private final LongAdder runNanos = new LongAdder();
        private long lastCalls;
        private long lastContended;
        private long lastWait;
        private long lastNested;
        private long lastRun;

        private Handler(final String name) {
            this.name = name;
        }

        private void drain() {
            this.lastCalls = this.calls.sumThenReset();
            this.lastContended = this.contended.sumThenReset();
            this.lastWait = this.waitNanos.sumThenReset();
            this.lastNested = this.nested.sumThenReset();
            this.lastRun = this.runNanos.sumThenReset();
        }
    }

    private static Handler handler(final Entry entry, final RegisteredListener registration, final Event event) {
        final ConcurrentHashMap<Class<?>, Handler> byListener = entry.handlers.computeIfAbsent(event.getClass(), k -> new ConcurrentHashMap<>());
        final Class<?> listener = registration.getListener().getClass();
        final Handler handler = byListener.get(listener);
        return handler != null ? handler : byListener.computeIfAbsent(listener, l -> new Handler(l.getSimpleName() + " " + event.getEventName()));
    }

    /**
     * The guard entry to call this plugin's handler under, or {@code null} when the handler runs as it always did: guard off,
     * main thread, a thread that is not a tick thread, or a plugin that runs in parallel.
     */
    public static Entry entryForCurrentThread(final Plugin plugin) {
        if (!DivineConfig.AsyncCategory.pluginGuardEnabled) {
            return null;
        }
        final Thread thread = Thread.currentThread();
        if (!(thread instanceof TickThread)) {
            return null;
        }
        final MinecraftServer server = MinecraftServer.getServer();
        if (server == null || thread == server.getRunningThread()) {
            return null;
        }
        final Entry entry = DivineConfig.AsyncCategory.pluginGuardFastLookup ? entry(plugin) : ENTRIES.computeIfAbsent(plugin, PluginEventGuard::create); // SkyHand - plugin guard fast lookup
        return entry.parallel ? null : entry;
    }

    // SkyHand start - plugin guard fast lookup
    /**
     * Same entry as {@code ENTRIES.computeIfAbsent(plugin, create)}, found without a lock once known. ENTRIES.computeIfAbsent
     * locks the map's bin whenever the plugin is not first in it, on every handler call from every region thread.
     */
    static Entry entry(final Plugin plugin) {
        final Entry known = FAST.get(plugin);
        if (known != null) {
            return known;
        }
        final Entry entry = ENTRIES.computeIfAbsent(plugin, PluginEventGuard::create);
        synchronized (FAST_LOCK) {
            // a reset or forget in between dropped this entry: use it for this call only, as computeIfAbsent alone would
            if (ENTRIES.get(plugin) == entry) {
                FAST = FAST.with(plugin, entry);
            }
        }
        return entry;
    }

    /** Open addressing table keyed by identity, read-only once published. */
    private static final class FastEntries {
        private static final FastEntries EMPTY = new FastEntries(new Object[16], new Entry[16], 0);

        private final Object[] keys;
        private final Entry[] values;
        private final int size;

        private FastEntries(final Object[] keys, final Entry[] values, final int size) {
            this.keys = keys;
            this.values = values;
            this.size = size;
        }

        private static int slot(final Object key, final int mask) {
            final int hash = System.identityHashCode(key);
            return (hash ^ (hash >>> 16)) & mask;
        }

        private Entry get(final Plugin plugin) {
            final Object[] keys = this.keys;
            final int mask = keys.length - 1;
            for (int i = slot(plugin, mask); ; i = (i + 1) & mask) {
                final Object key = keys[i];
                if (key == plugin) {
                    return this.values[i];
                }
                if (key == null) {
                    return null;
                }
            }
        }

        private FastEntries with(final Plugin plugin, final Entry entry) {
            int capacity = this.keys.length;
            while ((this.size + 1) * 2 > capacity) {
                capacity <<= 1;
            }
            final Object[] keys = new Object[capacity];
            final Entry[] values = new Entry[capacity];
            int size = 0;
            for (int i = 0; i < this.keys.length; i++) {
                if (this.keys[i] != null && this.keys[i] != plugin) {
                    put(keys, values, this.keys[i], this.values[i]);
                    size++;
                }
            }
            put(keys, values, plugin, entry);
            return new FastEntries(keys, values, size + 1);
        }

        private static void put(final Object[] keys, final Entry[] values, final Object key, final Entry value) {
            final int mask = keys.length - 1;
            int i = slot(key, mask);
            while (keys[i] != null) {
                i = (i + 1) & mask;
            }
            keys[i] = key;
            values[i] = value;
        }
    }
    // SkyHand end - plugin guard fast lookup

    public static void call(final Entry entry, final RegisteredListener registration, final Event event) throws EventException {
        entry.calls.increment();
        final Handler handler = DivineConfig.AsyncCategory.pluginGuardReportHandlers ? handler(entry, registration, event) : null;
        if (handler != null) {
            handler.calls.increment();
        }
        final int[] held = HELD.get();
        boolean locked = entry.lock.tryLock();
        if (!locked) {
            entry.contended.increment();
            if (handler != null) {
                handler.contended.increment();
            }
            if (held[0] > 0) {
                // This thread is already inside a guarded plugin's handler (an event fired from an event). Waiting here
                // while holding that plugin's lock could close a cycle with a thread doing the reverse (plugin A's
                // handler firing an event to B on one thread, B's to A on another): never wait while holding a guard
                // lock, run this nested handler as it would without the guard.
                entry.nestedUnguarded.increment();
                if (handler != null) {
                    handler.nested.increment();
                }
            } else if (System.nanoTime() - entry.lastTimeout < TimeUnit.MILLISECONDS.toNanos(DivineConfig.AsyncCategory.pluginGuardTimeoutMs)) {
                // a wait for this lock has just ended in vain: a series of events (one per loaded chunk) must not add its waits up
                entry.timeouts.increment();
            } else {
                final long start = System.nanoTime();
                try {
                    locked = entry.lock.tryLock(DivineConfig.AsyncCategory.pluginGuardTimeoutMs, TimeUnit.MILLISECONDS);
                } catch (final InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
                entry.waitNanos.add(System.nanoTime() - start);
                if (handler != null) {
                    handler.waitNanos.add(System.nanoTime() - start);
                }
                if (!locked) {
                    entry.lastTimeout = System.nanoTime();
                    entry.timeouts.increment();
                    warnTimeout(entry, event.getEventName());
                }
            }
        }
        if (locked) {
            held[0]++;
        }
        final long runStart = handler != null ? System.nanoTime() : 0L;
        try {
            registration.callEvent(event);
        } finally {
            if (handler != null) {
                handler.runNanos.add(System.nanoTime() - runStart);
            }
            if (locked) {
                held[0]--;
                if (entry.lock.isHeldByCurrentThread()) { // SkyHand - a region worker waiting for a chunk lets go of the guard locks
                    entry.lock.unlock();
                }
            }
        }
        reportIfDue();
    }

    /**
     * Whether a world's scheduled ticks, replaced by an instance of {@code type} (a LevelTicks subclass, whose tick override
     * wraps the ticker), may run per region, its wrapper then running on several region threads at once. A server class
     * may. A plugin's class (loaded by the plugin's class loader or by a loader under it) may when the guard runs that
     * plugin's handlers in parallel: guard off, folia-supported, or listed in parallel-plugins. A class from anywhere else
     * may not. Each decision is logged once.
     */
    public static boolean levelTicksMayRunPerRegion(final Class<?> type) {
        final ClassLoader loaderOfType = type.getClassLoader();
        if (loaderOfType == PluginEventGuard.class.getClassLoader()) {
            return true;
        }
        String owner = null;
        boolean parallel = false;
        String reason = null;
        for (ClassLoader loader = loaderOfType; loader != null; loader = loader.getParent()) {
            if (loader instanceof ConfiguredPluginClassLoader pluginLoader) {
                final Plugin plugin = pluginLoader.getPlugin();
                if (plugin != null) {
                    owner = plugin.getName();
                    if (!DivineConfig.AsyncCategory.pluginGuardEnabled) {
                        parallel = true;
                        reason = "plugin guard off";
                    } else {
                        final Entry entry = ENTRIES.computeIfAbsent(plugin, PluginEventGuard::create);
                        parallel = entry.parallel;
                        reason = entry.reason;
                    }
                }
                break;
            }
        }
        final Boolean logged = LEVEL_TICKS_DECISIONS.get(type);
        if (logged == null || logged != parallel) {
            LEVEL_TICKS_DECISIONS.put(type, parallel);
            if (owner == null) {
                LOGGER.info("{} replaces a world's scheduled ticks and comes from neither the server nor a plugin: they stay on the world thread.", type.getName());
            } else if (parallel) {
                LOGGER.info("{} from {} replaces a world's scheduled ticks: with scheduled-ticks-per-region they run per region, its ticker on the region threads ({}).",
                    type.getName(), owner, reason);
            } else {
                LOGGER.info("{} from {} replaces a world's scheduled ticks: they stay on the world thread while {} is guarded. Once its ticker is checked thread-safe, list {} in async.regionized-chunk-ticking.plugin-guard.parallel-plugins.",
                    type.getName(), owner, owner, owner);
            }
        }
        return parallel;
    }

    /** Forgets every plugin's decision (config reload, plugin reload). */
    public static void reset() {
        // SkyHand start - plugin guard fast lookup
        synchronized (FAST_LOCK) {
            ENTRIES.clear();
            FAST = FastEntries.EMPTY;
        }
        // SkyHand end - plugin guard fast lookup
        LEVEL_TICKS_DECISIONS.clear();
        NEXT_REPORT.set(0L);
    }

    /** Forgets an unloaded plugin: its entry and listener classes would keep the old plugin and its classes in memory. */
    public static void forget(final Plugin plugin) {
        // SkyHand start - plugin guard fast lookup
        synchronized (FAST_LOCK) {
            ENTRIES.remove(plugin);
            FAST = FastEntries.EMPTY;
        }
        // SkyHand end - plugin guard fast lookup
        final ClassLoader loader = plugin.getClass().getClassLoader();
        LEVEL_TICKS_DECISIONS.keySet().removeIf(type -> {
            for (ClassLoader current = type.getClassLoader(); current != null; current = current.getParent()) {
                if (current == loader) {
                    return true;
                }
            }
            return false;
        });
    }

    /** How the guard runs this plugin's handlers off the main thread, or {@code null} when the guard is off. */
    public static String describe(final Plugin plugin) {
        if (!DivineConfig.AsyncCategory.pluginGuardEnabled) {
            return null;
        }
        final Entry entry = ENTRIES.containsKey(plugin) ? ENTRIES.get(plugin) : create(plugin);
        return entry.parallel ? "parallel (" + entry.reason + ")" : "guarded";
    }

    private static Entry create(final Plugin plugin) {
        final String name = plugin.getName();
        for (final String listed : DivineConfig.AsyncCategory.pluginGuardParallelPlugins) {
            if (listed.equalsIgnoreCase(name)) {
                return new Entry(name, true, "listed in plugin-guard.parallel-plugins");
            }
        }
        if (DivineConfig.AsyncCategory.pluginGuardTrustFolia && declaresFoliaSupport(plugin)) {
            return new Entry(name, true, "folia-supported");
        }
        return new Entry(name, false, "guarded");
    }

    private static boolean declaresFoliaSupport(final Plugin plugin) {
        final ClassLoader loader = plugin.getClass().getClassLoader();
        for (final String file : new String[] {"paper-plugin.yml", "plugin.yml"}) {
            final URL url = loader.getResource(file);
            if (url == null) {
                continue;
            }
            try (InputStream in = url.openStream()) {
                if (FOLIA_SUPPORTED.matcher(new String(in.readAllBytes(), StandardCharsets.UTF_8)).find()) {
                    return true;
                }
            } catch (final IOException ignored) {
                // unreadable descriptor: guarded
            }
        }
        return false;
    }

    // SkyHand start - a region worker waiting for a chunk lets go of the guard locks
    private static final Runnable NOTHING_RELEASED = () -> {};

    /**
     * Gives back the guard locks this thread holds while it waits for a chunk ({@link RegionWorkerWait}): the level's thread,
     * which loads that chunk for it, calls ChunkLoadEvent, maybe for the same plugin, and would wait for this one in vain.
     *
     * @return what takes them again. In an order common to all threads, and never longer than any other wait of the guard: a lock
     * still busy by then is left, and the rest of the handler runs without the guard
     */
    static Runnable releaseForWait() {
        if (HELD.get()[0] == 0) {
            return NOTHING_RELEASED;
        }
        final List<Entry> released = new ArrayList<>(2);
        for (final Entry entry : ENTRIES.values()) {
            while (entry.lock.isHeldByCurrentThread()) {
                entry.lock.unlock();
                released.add(entry);
            }
        }
        released.sort(Comparator.comparingInt(entry -> entry.order));
        return () -> {
            Entry left = null;
            for (final Entry entry : released) {
                if (entry != left && !takeAgain(entry)) {
                    left = entry;
                }
            }
        };
    }

    private static boolean takeAgain(final Entry entry) {
        boolean locked = entry.lock.tryLock();
        if (!locked) {
            final long start = System.nanoTime();
            try {
                locked = entry.lock.tryLock(DivineConfig.AsyncCategory.pluginGuardTimeoutMs, TimeUnit.MILLISECONDS);
            } catch (final InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
            entry.waitNanos.add(System.nanoTime() - start);
            if (!locked) {
                entry.timeouts.increment();
                warnTimeout(entry, "a chunk load");
            }
        }
        return locked;
    }
    // SkyHand end - a region worker waiting for a chunk lets go of the guard locks

    private static void warnTimeout(final Entry entry, final String during) {
        final long now = System.nanoTime();
        final long next = entry.nextWarn.get();
        if (now - next >= 0 && entry.nextWarn.compareAndSet(next, now + WARN_INTERVAL_NANOS)) {
            LOGGER.warn("{} waited {} ms for its own handlers on {} during {}: this handler ran without the guard. If {} is thread-safe, add it to async.regionized-chunk-ticking.plugin-guard.parallel-plugins.",
                entry.name, DivineConfig.AsyncCategory.pluginGuardTimeoutMs, Thread.currentThread().getName(), during, entry.name);
        }
    }

    private static void reportIfDue() {
        final int minutes = DivineConfig.AsyncCategory.pluginGuardReportMinutes;
        if (minutes <= 0) {
            return;
        }
        final long now = System.nanoTime();
        final long next = NEXT_REPORT.get();
        if (next == 0L) {
            NEXT_REPORT.compareAndSet(0L, now + TimeUnit.MINUTES.toNanos(minutes));
            return;
        }
        if (now - next < 0 || !NEXT_REPORT.compareAndSet(next, now + TimeUnit.MINUTES.toNanos(minutes))) {
            return;
        }
        final List<Entry> entries = new ArrayList<>(ENTRIES.values());
        entries.sort(Comparator.comparingLong((Entry e) -> e.waitNanos.sum()).reversed().thenComparing(e -> -e.calls.sum()));
        final StringBuilder sb = new StringBuilder("Plugin guard, last ").append(minutes).append(" min (calls off the main thread, contended, waited, nested unguarded, timeouts):");
        int shown = 0;
        for (final Entry entry : entries) {
            final long calls = entry.calls.sumThenReset();
            final long contended = entry.contended.sumThenReset();
            final long waited = entry.waitNanos.sumThenReset();
            final long timeouts = entry.timeouts.sumThenReset();
            final long nested = entry.nestedUnguarded.sumThenReset();
            final List<Handler> handlers = new ArrayList<>();
            for (final ConcurrentHashMap<Class<?>, Handler> byListener : entry.handlers.values()) {
                for (final Handler handler : byListener.values()) {
                    handler.drain();
                    if (handler.lastCalls > 0) {
                        handlers.add(handler);
                    }
                }
            }
            if (entry.parallel || calls == 0 || shown >= 12) {
                continue;
            }
            shown++;
            sb.append("\n  ").append(entry.name).append(": ").append(calls).append(", ").append(contended).append(", ")
                .append(String.format(Locale.ROOT, "%.1f ms", waited / 1e6)).append(", ").append(nested).append(", ").append(timeouts);
            // with plugin-guard.report-handlers: the handlers that held or waited for the lock the longest
            handlers.sort(Comparator.comparingLong((Handler h) -> h.lastWait + h.lastRun).reversed());
            for (int i = 0; i < handlers.size() && i < 8; i++) {
                final Handler h = handlers.get(i);
                sb.append("\n      ").append(h.name).append(": ").append(h.lastCalls).append(", ").append(h.lastContended).append(", ")
                    .append(String.format(Locale.ROOT, "%.1f ms", h.lastWait / 1e6)).append(", ").append(h.lastNested)
                    .append(String.format(Locale.ROOT, ", ran %.1f ms", h.lastRun / 1e6));
            }
        }
        if (shown > 0) {
            LOGGER.info(sb.toString());
        }
        final String regions = RegionTickStats.reportAndReset(minutes);
        if (regions != null) {
            LOGGER.info(regions);
        }
    }
}
