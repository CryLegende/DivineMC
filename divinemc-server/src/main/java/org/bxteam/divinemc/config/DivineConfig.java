package org.bxteam.divinemc.config;

import com.google.common.base.Throwables;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EntityType;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bxteam.divinemc.async.pathfinding.PathfindTaskRejectPolicy;
import org.bxteam.divinemc.chunk.ChunkSendPacing;
import org.bxteam.divinemc.chunk.ChunkSystemAlgorithm;
import org.bxteam.divinemc.chunk.FarChunkUpdates;
import org.bxteam.divinemc.config.annotations.Experimental;
import org.bxteam.divinemc.region.EnumRegionFileExtension;
import org.bxteam.divinemc.region.Flusher;
import org.bxteam.divinemc.region.buffered.BufferedRegionFileFlusher;
import org.bxteam.divinemc.region.linear.LinearImplementation;
import org.bxteam.divinemc.region.linear.LinearRegionFileFlusher;
import org.bxteam.divinemc.util.IdleGhosts;
import org.bxteam.divinemc.util.InvisibleEquipment;
import org.jetbrains.annotations.Nullable;
import org.simpleyaml.configuration.ConfigurationSection;
import org.simpleyaml.configuration.comments.CommentType;
import org.simpleyaml.configuration.file.YamlFile;
import org.simpleyaml.exceptions.InvalidConfigurationException;
import su.plo.matter.HashingVersion;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Random;

@SuppressWarnings({"SameParameterValue", "DataFlowIssue"})
public class DivineConfig {
    private static final String HEADER = """
        This is the main configuration file for DivineMC.
        If you need help with the configuration or have any questions related to DivineMC,
        join us in our Discord server.
        
        Discord: https://discord.gg/qNyybSSPm5
        Docs: https://bxteam.org/docs/divinemc
        Downloads: https://bxteam.org/downloads/divinemc""";

    public static final Logger LOGGER = LogManager.getLogger(DivineConfig.class.getSimpleName());
    public static final int CONFIG_VERSION = 9;
    public static int configVersion;

    private static final int maxThreads = Runtime.getRuntime().availableProcessors();

    private static File configFile;
    public static final YamlFile config = new YamlFile();

    // SkyHand start - an unreadable config file is never replaced by the defaults
    /** At startup: refuses to start with an unreadable file, as Purpur does, instead of running on the defaults. */
    public static void init(File configFile) {
        if (!reload(configFile)) {
            throw new IllegalStateException("Cannot read " + configFile + ": fix the error above (the file was left untouched)");
        }
    }

    /** @return false, with every current setting and the file kept, when the file cannot be read */
    public static boolean reload(File configFile) {
        if (configFile.exists()) {
            try {
                new YamlFile().load(configFile);
            } catch (IOException | RuntimeException e) { // InvalidConfigurationException is an IOException
                LOGGER.error("{} is not a valid YAML file: {}", configFile, e.getMessage());
                return false;
            }
        }
        load(configFile);
        return true;
    }

    private static void load(File configFile) {
    // SkyHand end - an unreadable config file is never replaced by the defaults
        try {
            long begin = System.nanoTime();
            LOGGER.info("Loading config...");

            DivineConfig.configFile = configFile;
            if (configFile.exists()) {
                try {
                    config.load(configFile);
                } catch (InvalidConfigurationException e) {
                    throw new IOException(e);
                }
            }

            configVersion = config.getInt("version", CONFIG_VERSION);

            getInt("version", CONFIG_VERSION);
            config.options().header(HEADER);

            readConfig(DivineConfig.class, null);
            checkExperimentalFeatures();

            config.set("version", CONFIG_VERSION);
            config.save(configFile);

            LOGGER.info("Config loaded in {}ms", (System.nanoTime() - begin) / 1_000_000);
        } catch (Exception e) {
            LOGGER.error("Failed to load config", e);
        }
    }

    static void readConfig(Class<?> clazz, Object instance) throws IOException {
        for (Method method : clazz.getDeclaredMethods()) {
            if (Modifier.isPrivate(method.getModifiers()) && 
                method.getParameterTypes().length == 0 && 
                method.getReturnType() == Void.TYPE &&
                !method.getName().equals("checkExperimentalFeatures")) {
                try {
                    method.setAccessible(true);
                    method.invoke(instance);
                } catch (InvocationTargetException ex) {
                    throw Throwables.propagate(ex.getCause());
                } catch (Exception ex) {
                    LOGGER.error("Error invoking {}", method, ex);
                }
            }
        }

        Class<?>[] categories = Arrays.stream(clazz.getDeclaredClasses()).sorted(Comparator.comparingInt(c -> {
            try {
                Field category = c.getDeclaredField("category");
                category.setAccessible(true);
                return ((ConfigCategory) category.get(null)).ordinal();
            } catch (NoSuchFieldException | IllegalAccessException e) {
                throw new RuntimeException(e);
            }
        })).toArray(Class<?>[]::new);

        for (Class<?> innerClass : categories) {
            if (Modifier.isStatic(innerClass.getModifiers())) {
                try {
                    Object innerInstance;
                    Method loadMethod;
                    try {
                        loadMethod = innerClass.getDeclaredMethod("load");
                    } catch (NoSuchMethodException ignored) {
                        readConfig(innerClass, null);
                        continue;
                    }

                    boolean shouldLoad = true;
                    try {
                        Method load = innerClass.getDeclaredMethod("shouldLoad");
                        load.setAccessible(true);
                        shouldLoad = (Boolean) load.invoke(null);
                    } catch (NoSuchMethodException _) {
                    }

                    if (loadMethod != null && shouldLoad) {
                        try {
                            innerInstance = innerClass.getDeclaredConstructor().newInstance();
                        } catch (NoSuchMethodException e) {
                            innerInstance = null;
                        }

                        loadMethod.setAccessible(true);
                        loadMethod.invoke(innerInstance);
                    }
                } catch (Exception ex) {
                    LOGGER.error("Error processing inner class {}", innerClass.getName(), ex);
                }
            }
        }

        config.save(configFile);
    }

    private static void setComment(String key, String... comment) {
        if (config.contains(key)) {
            config.setComment(key, String.join("\n", comment), CommentType.BLOCK);
        }
    }

    private static void ensureDefault(String key, Object defaultValue, String... comment) {
        ensureDefault(key, null, defaultValue, comment);
    }

    private static void ensureDefault(String key, @Nullable String oldKey, Object defaultValue, String... comment) {
        if (oldKey != null && config.contains(oldKey)) {
            if (!config.contains(key)) {
                config.set(key, config.get(oldKey));
                LOGGER.info("Migrated config option {} -> {}", oldKey, key);
            } else {
                LOGGER.info("Removed obsolete config option {}", oldKey);
            }
            removeKey(oldKey);
        }
        if (!config.contains(key)) config.set(key, defaultValue);
        if (comment.length > 0) config.setComment(key, String.join("\n", comment), CommentType.BLOCK);
    }

    private static void removeLegacy(String... keys) {
        for (String key : keys) {
            if (config.contains(key)) {
                removeKey(key);
                LOGGER.info("Removed obsolete config option {}", key);
            }
        }
    }

    private static void removeKey(String key) {
        config.set(key, null);

        int idx = key.lastIndexOf('.');
        while (idx > 0) {
            String parent = key.substring(0, idx);
            ConfigurationSection section = config.getConfigurationSection(parent);
            if (section == null || !section.getKeys(false).isEmpty()) break;

            config.set(parent, null);
            key = parent;
            idx = key.lastIndexOf('.');
        }
    }

    private static boolean getBoolean(String key, boolean defaultValue, String... comment) {
        return getBoolean(key, null, defaultValue, comment);
    }

    private static boolean getBoolean(String key, @Nullable String oldKey, boolean defaultValue, String... comment) {
        ensureDefault(key, oldKey, defaultValue, comment);
        return config.getBoolean(key, defaultValue);
    }

    private static int getInt(String key, int defaultValue, String... comment) {
        return getInt(key, null, defaultValue, comment);
    }

    private static int getInt(String key, @Nullable String oldKey, int defaultValue, String... comment) {
        ensureDefault(key, oldKey, defaultValue, comment);
        return config.getInt(key, defaultValue);
    }

    private static double getDouble(String key, double defaultValue, String... comment) {
        return getDouble(key, null, defaultValue, comment);
    }

    private static double getDouble(String key, @Nullable String oldKey, double defaultValue, String... comment) {
        ensureDefault(key, oldKey, defaultValue, comment);
        return config.getDouble(key, defaultValue);
    }

    private static long getLong(String key, long defaultValue, String... comment) {
        return getLong(key, null, defaultValue, comment);
    }

    private static long getLong(String key, @Nullable String oldKey, long defaultValue, String... comment) {
        ensureDefault(key, oldKey, defaultValue, comment);
        return config.getLong(key, defaultValue);
    }

    private static String getString(String key, String defaultValue, String... comment) {
        return getOldString(key, null, defaultValue, comment);
    }

    private static String getOldString(String key, @Nullable String oldKey, String defaultValue, String... comment) {
        ensureDefault(key, oldKey, defaultValue, comment);
        return config.getString(key, defaultValue);
    }

    private static List<String> getStringList(String key, List<String> defaultValue, String... comment) {
        return getStringList(key, null, defaultValue, comment);
    }

    private static List<String> getStringList(String key, @Nullable String oldKey, List<String> defaultValue, String... comment) {
        ensureDefault(key, oldKey, defaultValue, comment);
        return config.getStringList(key);
    }

    private static int[] getIntArray(String key, int[] defaultValue, String... comment) {
        return getIntArray(key, null, defaultValue, comment);
    }

    private static int[] getIntArray(String key, @Nullable String oldKey, int[] defaultValue, String... comment) {
        ensureDefault(key, oldKey, defaultValue, comment);
        return config.getIntegerList(key).stream().mapToInt(Integer::intValue).toArray();
    }

    public static class AsyncCategory {
        private static final ConfigCategory category = ConfigCategory.ASYNC;
        private static boolean enableAutoAllocation = false;
        public static boolean guruMode = false;

        // Parallel world ticking settings
        @Experimental("Parallel World Ticking")
        public static boolean enableParallelWorldTicking = false;
        public static int parallelThreadCount = 4;
        public static boolean logContainerCreationStacktraces = false;
        public static boolean disableHardThrow = false;
        public static boolean usePerWorldTpsBar = true;
        public static boolean showTPSOfServerInsteadOfWorld = true;

        // Regionized chunk ticking
        @Experimental("Regionized Chunk Ticking")
        public static boolean enableRegionizedChunkTicking = false;
        public static int regionizedChunkTickingExecutorThreadCount = 4;
        public static int regionizedChunkTickingExecutorThreadPriority = Thread.NORM_PRIORITY + 2;
        // SkyHand - full regionized ticking
        public static boolean rctPerThreadNeighborUpdates = false;
        public static boolean rctBlockEntities = false;
        public static boolean rctParallelActivationRange = false;
        public static int rctParallelActivationMinPlayers = 16;
        public static boolean rctIncrementalTiles = false;
        public static boolean rctTickLog = false; // SkyHand - tick log only on demand
        public static boolean rctScheduledTicksPerRegion = false;
        public static boolean rctBlockEventsPerRegion = false;
        public static boolean pluginGuardEnabled = true;
        public static boolean pluginGuardTrustFolia = true;
        public static List<String> pluginGuardParallelPlugins = new java.util.ArrayList<>();
        public static int pluginGuardTimeoutMs = 50;
        public static int pluginGuardReportMinutes = 0;
        public static boolean pluginGuardReportHandlers = false;
        public static boolean pluginGuardFastLookup = true; // SkyHand - plugin guard fast lookup

        // SkyHand - CPU placement
        public static boolean cpuPlacementEnabled = false;
        public static List<String> cpuPlacementDedicatedThreads = new java.util.ArrayList<>(List.of("Server thread"));
        public static String cpuPlacementServiceCpus = "";
        public static List<String> cpuPlacementServiceThreads = new java.util.ArrayList<>(List.of(
            "JVMCI", "C1 CompilerThread", "C2 CompilerThread", "ZWorkerOld", "ZDriverMajor", "ZDirector", "ZStat",
            "ZUncommitter", "ZUnmapper", "StringDedupThread", "Native Heap Trimmer", "Monitor Deflation",
            "VM Periodic Task Thread", "Service Thread", "Common-Cleaner"));
        public static int cpuPlacementIntervalMs = 1000;

        // Async pathfinding settings
        public static boolean asyncPathfinding = true;
        public static int asyncPathfindingMaxThreads = 1;
        public static int asyncPathfindingKeepalive = 60;
        public static int asyncPathfindingQueueSize = 0;
        public static PathfindTaskRejectPolicy asyncPathfindingRejectPolicy = PathfindTaskRejectPolicy.CALLER_RUNS;

        // Parallel entity tracker settings
        public static boolean parallelTrackerEnabled = true;
        public static int parallelTrackerThreads = 0;
        public static int parallelTrackerKeepalive = 60;
        public static boolean parallelTrackerPlayerSends = false;
        public static boolean parallelTrackerBalancedPhases = false;
        public static boolean parallelTrackerCheaperScan = false;
        public static int parallelTrackerReportSeconds = 0;

        // Async chunk sending settings
        public static boolean asyncChunkSendingEnabled = false;
        public static int asyncChunkSendingMaxThreads = 1;

        // Async mob spawning settings
        public static boolean enableAsyncSpawning = true;
        public static boolean asyncNaturalSpawn = true;

        // Portal search prefetch settings
        public static boolean portalSearchPrefetchEnabled = true;

        // Parallel sensor phase settings
        @Experimental("Parallel Sensor Phase")
        public static boolean parallelSensorsEnabled = false;
        public static int parallelSensorsMaxThreads = 0;

        public static void load() {
            enableAutoAllocation();
            parallelWorldTicking();
            regionizedChunkTicking();
            asyncPathfinding();
            parallelEntityTracker();
            asyncChunkSending();
            asyncMobSpawning();
            portalSearchPrefetch();
            parallelSensors();
            autoAllocation();
            cpuPlacement();
        }

        // SkyHand - CPU placement
        private static void cpuPlacement() {
            cpuPlacementEnabled = getBoolean(ConfigCategory.ASYNC.key("cpu-placement.enabled"), cpuPlacementEnabled,
                "Linux only. Gives each thread of 'dedicated-threads' a whole physical core (no other thread of the server",
                "may run on it, its SMT sibling included), moves the JVM threads of 'service-threads' to 'service-cpus', and keeps",
                "every other thread on the server's own CPUs minus those cores. Made for dual-CCD Ryzen (X3D): game threads keep",
                "the big L3 cache, the JIT compiler and the old-generation GC run on the other CCD. Off = everything back on the",
                "server's CPUs (/divinemc reload). Ignored when guru mode is on.");
            cpuPlacementDedicatedThreads = getStringList(ConfigCategory.ASYNC.key("cpu-placement.dedicated-threads"), cpuPlacementDedicatedThreads,
                "Thread names (as in a thread dump; only the first 15 characters count) that get a core to themselves, in order.",
                "At least 2 cores always stay shared. Example: 'Server thread', 'world - ServerLevel Tick Worker' (parallel world ticking).");
            cpuPlacementServiceCpus = getString(ConfigCategory.ASYNC.key("cpu-placement.service-cpus"), cpuPlacementServiceCpus,
                "Kernel CPU list for the service threads, e.g. 8-15,24-31. Empty = service threads stay with the others.");
            cpuPlacementServiceThreads = getStringList(ConfigCategory.ASYNC.key("cpu-placement.service-threads"), cpuPlacementServiceThreads,
                "Thread name prefixes moved to 'service-cpus' (JVM compiler, old-generation ZGC, JVM housekeeping).",
                "Young-generation ZGC workers are left with the game threads on purpose: they copy the freshest objects.");
            cpuPlacementIntervalMs = getInt(ConfigCategory.ASYNC.key("cpu-placement.interval-ms"), cpuPlacementIntervalMs,
                "How often new threads are placed (a new thread runs on its creator's CPUs until then).");
            if (cpuPlacementEnabled && guruMode) {
                LOGGER.warn("cpu-placement is ignored while guru mode is on");
            }
            org.bxteam.divinemc.async.CpuPlacement.configure(cpuPlacementEnabled && !guruMode, cpuPlacementDedicatedThreads,
                cpuPlacementServiceCpus, cpuPlacementServiceThreads, cpuPlacementIntervalMs);
        }

        private static void enableAutoAllocation() {
            enableAutoAllocation = getBoolean(ConfigCategory.ASYNC.key("auto-thread-allocation"), enableAutoAllocation,
                "Enables optimal thread allocation for Parallel World Ticking and Regionized Chunk Ticking.",
                "By enabling this, both Parallel World Ticking and Regionized Chunk Ticking will get enabled and",
                "thread count in config will get ignored and automatically allocated based on your system's CPU cores."
            );
            if (enableAutoAllocation) {
                if (maxThreads < 6) {
                    LOGGER.warn("Minimum thread count for auto-thread-allocation is 6, disabling auto-thread-allocation.");
                    enableAutoAllocation = false;
                } else {
                    LOGGER.info("Detected {} CPU threads", maxThreads);
                }
            }

            guruMode = getBoolean(ConfigCategory.ASYNC.key("guru-mode-enable"), guruMode,
                "This mode will allow you to cook with thread affinity only enable this when you know exactly what you are doing.",
                "NO SUPPORT WILL BE GIVEN IF THIS IS ENABLED",
                "To enable this you need also to set system property 'divinemc.async.guru' to true")
                       && Boolean.getBoolean("divinemc.async.guru");
        }

        private static void autoAllocation() {
            if (!enableAutoAllocation) {
                return;
            }

            enableParallelWorldTicking = true;
            enableRegionizedChunkTicking = true;

            assert maxThreads >= 6;
            int max = maxThreads - 1;
            switch (maxThreads) {
                case 6, 7, 8 -> {
                    parallelThreadCount = 2;
                    max -= 2;
                    regionizedChunkTickingExecutorThreadCount = max; // 3 - 5
                }
                case 9, 10, 11 -> {
                    parallelThreadCount = 3;
                    max -= 4;
                    regionizedChunkTickingExecutorThreadCount = max; // 4 - 6
                }
                case 12, 13, 14, 15 -> {
                    parallelThreadCount = 4;
                    max -= 5;
                    regionizedChunkTickingExecutorThreadCount = max; // 6 - 9
                }
                default -> {
                    parallelThreadCount = 5;
                    max -= 5;
                    regionizedChunkTickingExecutorThreadCount = Math.min(max, 16); // 10 - 16
                }
            }

            LOGGER.info("Auto-thread-allocation enabled, using {} threads for parallel world ticking and {} threads for regionized chunk ticking.", parallelThreadCount, regionizedChunkTickingExecutorThreadCount);
        }

        private static void parallelWorldTicking() {
            enableParallelWorldTicking = getBoolean(ConfigCategory.ASYNC.key("parallel-world-ticking.enable"), enableParallelWorldTicking,
                "Enables Parallel World Ticking, which executes each world's tick in a separate thread while ensuring that all worlds complete their tick before the next cycle begins.",
                "",
                "Read more info about this feature at https://bxteam.org/docs/divinemc/features/parallel-world-ticking");
            parallelThreadCount = getInt(ConfigCategory.ASYNC.key("parallel-world-ticking.thread-count"), parallelThreadCount);
            logContainerCreationStacktraces = getBoolean(ConfigCategory.ASYNC.key("parallel-world-ticking.log-container-creation-stacktraces"), logContainerCreationStacktraces);
            disableHardThrow = getBoolean(ConfigCategory.ASYNC.key("parallel-world-ticking.disable-hard-throw"), disableHardThrow,
                "Disables annoying 'not on main thread' throws. But, THIS IS NOT RECOMMENDED because you SHOULD FIX THE ISSUES THEMSELVES instead of RISKING DATA CORRUPTION! If you lose something, take the blame on yourself.");
            usePerWorldTpsBar = getBoolean(ConfigCategory.ASYNC.key("parallel-world-ticking.use-per-world-tps-bar"), usePerWorldTpsBar,
                "Enables per-world TPS bar, which shows the TPS of the world the player is currently in. TPS bar can be turned on/off with /tpsbar command.");
            showTPSOfServerInsteadOfWorld = getBoolean(ConfigCategory.ASYNC.key("parallel-world-ticking.show-tps-of-server-instead-of-world"), showTPSOfServerInsteadOfWorld,
                "Enables showing the TPS of the entire server instead of the world in the TPS bar.");
        }

        private static void regionizedChunkTicking() {
            enableRegionizedChunkTicking = getBoolean(ConfigCategory.ASYNC.key("regionized-chunk-ticking.enable"), enableRegionizedChunkTicking,
                "Enables regionized chunk ticking, similar to like Folia works.",
                "",
                "Read more info about this feature at https://bxteam.org/docs/divinemc/features/regionized-chunk-ticking");

            regionizedChunkTickingExecutorThreadCount = getInt(ConfigCategory.ASYNC.key("regionized-chunk-ticking.executor-thread-count"), regionizedChunkTickingExecutorThreadCount,
                "The amount of threads to allocate to regionized chunk ticking.");
            regionizedChunkTickingExecutorThreadPriority = getInt(ConfigCategory.ASYNC.key("regionized-chunk-ticking.executor-thread-priority"), regionizedChunkTickingExecutorThreadPriority,
                "Configures the thread priority of the executor");

            // SkyHand start - full regionized ticking
            rctPerThreadNeighborUpdates = getBoolean(ConfigCategory.ASYNC.key("regionized-chunk-ticking.per-thread-neighbor-updates"), rctPerThreadNeighborUpdates,
                "Each region thread runs its own chain of neighbor (redstone, block shape) updates instead of waiting",
                "for the chain of another region behind one lock per world. Always on with regionized-chunk-ticking.enable:",
                "a region that waits for a chunk in the middle of a chain would hold that lock.");
            rctPerThreadNeighborUpdates |= enableRegionizedChunkTicking;
            rctBlockEntities = getBoolean(ConfigCategory.ASYNC.key("regionized-chunk-ticking.block-entities"), rctBlockEntities,
                "Tick block entities (hoppers, furnaces, spawners...) inside their region, on the region threads,",
                "once every entity of the world has ticked (vanilla order), instead of one by one on the world thread.");
            rctParallelActivationRange = getBoolean(ConfigCategory.ASYNC.key("regionized-chunk-ticking.parallel-activation-range"), rctParallelActivationRange,
                "Compute entity activation range for the players of a world on the region threads.");
            rctParallelActivationMinPlayers = getInt(ConfigCategory.ASYNC.key("regionized-chunk-ticking.parallel-activation-min-players"), rctParallelActivationMinPlayers,
                "Below this many players in a world the activation range stays on the world thread.");
            rctIncrementalTiles = getBoolean(ConfigCategory.ASYNC.key("regionized-chunk-ticking.incremental-tiles"), rctIncrementalTiles,
                "Rebuild the chunk tiles only when a chunk starts or stops ticking entities, instead of every tick.");
            rctTickLog = getBoolean(ConfigCategory.ASYNC.key("regionized-chunk-ticking.tick-log"), rctTickLog,
                "Every 5 seconds, writes the chunks, entities and tick time of each region and its players to",
                "tracking/<world>/region-tick-<date>.log (one file a day, kept 30 days). For diagnosis, leave off otherwise:",
                "/divinemc ticktimes shows the same times live. Takes effect at once on /divinemc reload.");
            rctScheduledTicksPerRegion = getBoolean(ConfigCategory.ASYNC.key("regionized-chunk-ticking.scheduled-ticks-per-region"), rctScheduledTicksPerRegion,
                "Run the scheduled block and fluid ticks (redstone, repeaters, observers, water, lava...) of each region (group of",
                "ticking chunks, at least 128 blocks from any other) on the region threads, each region in the vanilla order.",
                "A tick with a command block due runs the vanilla way, on the world thread. When a plugin replaced a world's",
                "scheduled ticks, they run per region only if the plugin guard runs that plugin in parallel.");
            rctBlockEventsPerRegion = getBoolean(ConfigCategory.ASYNC.key("regionized-chunk-ticking.block-events-per-region"), rctBlockEventsPerRegion,
                "Run the block events (pistons, note blocks, bells, chests opening...) of each region on the region threads,",
                "each region in the vanilla order.");
            pluginGuardEnabled = getBoolean(ConfigCategory.ASYNC.key("regionized-chunk-ticking.plugin-guard.enabled"), pluginGuardEnabled,
                "Events fired on world and region threads reach a plugin's handlers one at a time, as on a single tick thread,",
                "unless the plugin is listed below or declares folia-supported. Minecraft's own work stays parallel.");
            pluginGuardTrustFolia = getBoolean(ConfigCategory.ASYNC.key("regionized-chunk-ticking.plugin-guard.trust-folia-supported"), pluginGuardTrustFolia,
                "Plugins whose plugin.yml says folia-supported: true are built for region threads: their handlers run in parallel.");
            pluginGuardParallelPlugins = getStringList(ConfigCategory.ASYNC.key("regionized-chunk-ticking.plugin-guard.parallel-plugins"), pluginGuardParallelPlugins,
                "Plugins checked thread-safe: their handlers run in parallel even without folia-supported.");
            pluginGuardTimeoutMs = getInt(ConfigCategory.ASYNC.key("regionized-chunk-ticking.plugin-guard.timeout-ms"), pluginGuardTimeoutMs,
                "A handler waiting longer than this for its plugin's lock runs without it (never freezes the server) and is logged.");
            pluginGuardReportMinutes = getInt(ConfigCategory.ASYNC.key("regionized-chunk-ticking.plugin-guard.report-minutes"), pluginGuardReportMinutes,
                "Every N minutes, log the guarded plugins that waited the most (0 = off).");
            pluginGuardReportHandlers = getBoolean(ConfigCategory.ASYNC.key("regionized-chunk-ticking.plugin-guard.report-handlers"), pluginGuardReportHandlers,
                "With the report, list under each plugin the listeners and events that waited or ran the longest (measures every",
                "guarded call: for diagnosis, leave off otherwise).");
            // SkyHand start - plugin guard fast lookup
            pluginGuardFastLookup = getBoolean(ConfigCategory.ASYNC.key("regionized-chunk-ticking.plugin-guard.fast-lookup"), pluginGuardFastLookup,
                "Find each plugin's guard without taking a lock on every handler call from the world and region threads.",
                "Same decisions and same locks, only the lookup is cheaper.");
            // SkyHand end - plugin guard fast lookup
            org.bxteam.divinemc.async.rct.PluginEventGuard.reset();
            // SkyHand end - full regionized ticking

            if (!enableAutoAllocation && (regionizedChunkTickingExecutorThreadCount <= 1 || regionizedChunkTickingExecutorThreadCount > maxThreads)) {
                LOGGER.warn("Invalid regionized chunk ticking thread count: {}, resetting to default (4)", regionizedChunkTickingExecutorThreadCount);
                regionizedChunkTickingExecutorThreadCount = 4;
            }
        }

        private static void asyncPathfinding() {
            asyncPathfinding = getBoolean(ConfigCategory.ASYNC.key("pathfinding.enable"), asyncPathfinding);
            asyncPathfindingMaxThreads = getInt(ConfigCategory.ASYNC.key("pathfinding.max-threads"), asyncPathfindingMaxThreads);
            asyncPathfindingKeepalive = getInt(ConfigCategory.ASYNC.key("pathfinding.keepalive"), asyncPathfindingKeepalive);
            asyncPathfindingQueueSize = getInt(ConfigCategory.ASYNC.key("pathfinding.queue-size"), asyncPathfindingQueueSize);

            if (asyncPathfindingMaxThreads < 0) {
                asyncPathfindingMaxThreads = Math.max(maxThreads + asyncPathfindingMaxThreads, 1);
            } else if (asyncPathfindingMaxThreads == 0) {
                asyncPathfindingMaxThreads = Math.max(maxThreads / 4, 1);
            }

            if (!asyncPathfinding) {
                asyncPathfindingMaxThreads = 0;
            } else {
                LOGGER.info("Using {} threads for Async Pathfinding", asyncPathfindingMaxThreads);
            }

            if (asyncPathfindingQueueSize <= 0) asyncPathfindingQueueSize = asyncPathfindingMaxThreads * 256;

            try {
                asyncPathfindingRejectPolicy = PathfindTaskRejectPolicy.valueOf(getString(ConfigCategory.ASYNC.key("pathfinding.reject-policy"),
                    maxThreads >= 12 && asyncPathfindingQueueSize < 512
                        ? PathfindTaskRejectPolicy.FLUSH_ALL.toString()
                        : PathfindTaskRejectPolicy.CALLER_RUNS.toString(),
                    "The policy to use when the queue is full and a new task is submitted.",
                    "FLUSH_ALL: All pending tasks will be run on server thread.",
                    "CALLER_RUNS: Newly submitted task will be run on server thread."));
            } catch (IllegalArgumentException ignore) {
                LOGGER.warn("Invalid async pathfinding reject policy, using default CALLER_RUNS");
                asyncPathfindingRejectPolicy = PathfindTaskRejectPolicy.CALLER_RUNS;
            }
        }

        private static void parallelEntityTracker() {
            parallelTrackerEnabled = getBoolean(
                ConfigCategory.ASYNC.key("parallel-entity-tracker.enable"),
                ConfigCategory.ASYNC.key("multithreaded-tracker.enable"),
                parallelTrackerEnabled,
                "Runs the entity tracker across a thread pool: the read-only visibility scan and the",
                "per-entity packet diffs run in parallel, while pairing changes and Bukkit events are",
                "applied on the tick thread between them. Each phase is joined before the tick continues,",
                "so tracking keeps vanilla ordering and works with entity-based NPC plugins (Citizens).");

            parallelTrackerThreads = getInt(
                ConfigCategory.ASYNC.key("parallel-entity-tracker.threads"),
                ConfigCategory.ASYNC.key("multithreaded-tracker.max-threads"),
                parallelTrackerThreads,
                "Worker threads used by the tracker.",
                "0 = a quarter of available cores; negative = all cores minus that many.",
                "At least 1 thread is always used.");

            parallelTrackerKeepalive = getInt(
                ConfigCategory.ASYNC.key("parallel-entity-tracker.keepalive"),
                ConfigCategory.ASYNC.key("multithreaded-tracker.keepalive"),
                parallelTrackerKeepalive,
                "Seconds an idle worker thread is kept alive before being released.");

            parallelTrackerPlayerSends = getBoolean(ConfigCategory.ASYNC.key("parallel-entity-tracker.parallel-player-sends"), parallelTrackerPlayerSends,
                "Sends the movement and data updates of players from the worker threads too, like those of other entities,",
                "instead of one player after another on the world's tick thread: in a crowd, each update of each player goes to",
                "every player around. Same packets to the same players. A player whose velocity is about to be sent",
                "(PlayerVelocityEvent) and item frames (maps) are still sent from the tick thread.");
            parallelTrackerBalancedPhases = getBoolean(ConfigCategory.ASYNC.key("parallel-entity-tracker.balanced-phases"), parallelTrackerBalancedPhases,
                "The tick thread and the workers take small slices of the entity list until none is left, instead of one",
                "fixed share each: the tick thread no longer does alone a share that holds the busiest entities. Same results,",
                "in the same order.");
            parallelTrackerCheaperScan = getBoolean(ConfigCategory.ASYNC.key("parallel-entity-tracker.cheaper-scan"), parallelTrackerCheaperScan,
                "Cheaper visibility scan, same results: an entity's tracking range is worked out once a tick instead of once per",
                "player around it, an idle ghost is ruled out before the chunk and culling lookups, and the search for players",
                "that left the area is skipped when every player seeing the entity is still in it.");
            parallelTrackerReportSeconds = getInt(ConfigCategory.ASYNC.key("parallel-entity-tracker.report-seconds"), parallelTrackerReportSeconds,
                "Every that many seconds, logs per world the time the tracker took a tick on the world's tick thread (visibility",
                "scan, pairing changes, parallel sends, sends left to the tick thread), the entities and entity-player checks",
                "a tick. 0 = off.");

            removeLegacy(
                ConfigCategory.ASYNC.key("multithreaded-tracker.compat-mode"),
                ConfigCategory.ASYNC.key("multithreaded-tracker.queue-size")
            );

            if (parallelTrackerThreads <= 0) {
                parallelTrackerThreads = Math.max(parallelTrackerThreads == 0
                    ? maxThreads / 4
                    : maxThreads + parallelTrackerThreads, 1);
            }

            if (parallelTrackerEnabled) {
                LOGGER.info("Using {} threads for the Parallel Entity Tracker", parallelTrackerThreads);
            }
        }

        private static void asyncChunkSending() {
            asyncChunkSendingEnabled = getBoolean(ConfigCategory.ASYNC.key("chunk-sending.enable"), asyncChunkSendingEnabled,
                "Offloads chunk packet serialization to a thread pool, which can significantly reduce",
                "main thread load when many players are loading chunks. A consistent snapshot of the",
                "chunk is taken on its owning thread, so packets are always internally consistent.",
                "Keep off with parallel world ticking or the parallel entity tracker: several threads then send packets to the same",
                "player, and one of them can overtake a chunk still being prepared (missing chunk, ghost block). Turning it on",
                "needs a restart.");
            asyncChunkSendingMaxThreads = getInt(ConfigCategory.ASYNC.key("chunk-sending.max-threads"), asyncChunkSendingMaxThreads);

            if (asyncChunkSendingMaxThreads < 0) {
                asyncChunkSendingMaxThreads = Math.max(maxThreads + asyncChunkSendingMaxThreads, 1);
            } else if (asyncChunkSendingMaxThreads == 0) {
                asyncChunkSendingMaxThreads = Math.max(maxThreads / 4, 1);
            }
        }

        private static void asyncMobSpawning() {
            enableAsyncSpawning = getBoolean(ConfigCategory.ASYNC.key("mob-spawning.enable"), enableAsyncSpawning,
                "Enables optimization that will offload much of the computational effort involved with spawning new mobs to a different thread.");
            asyncNaturalSpawn = getBoolean(ConfigCategory.ASYNC.key("mob-spawning.async-natural-spawn"), asyncNaturalSpawn,
                "Enables offloading of natural spawning to a different thread");
        }

        private static void portalSearchPrefetch() {
            portalSearchPrefetchEnabled = getBoolean(ConfigCategory.ASYNC.key("portal-search-prefetch.enable"), portalSearchPrefetchEnabled,
                "Async pre-loads the exit portal search area (chunk and POI data) when an entity enters a nether",
                "portal, so the destination search at teleport time hits warm caches instead of reading from disk.");
        }

        private static void parallelSensors() {
            parallelSensorsEnabled = getBoolean(ConfigCategory.ASYNC.key("parallel-sensors.enable"), parallelSensorsEnabled,
                "Runs the read-only part of brain AI (sensors: nearest-entity scans, line-of-sight raycasts)",
                "on a worker thread pool right before the entity ticking phase, instead of on the main thread",
                "during each mob's tick. Sensors are a stable top entry in profiler output on servers with",
                "many villagers/piglins, and they only read world state, which makes them safe to batch.");
            parallelSensorsMaxThreads = getInt(ConfigCategory.ASYNC.key("parallel-sensors.max-threads"), parallelSensorsMaxThreads,
                "The amount of threads to use for the parallel sensor phase.",
                "Values <= 0 mean 1/4 of available cores (at least 1).");

            if (parallelSensorsMaxThreads < 0) {
                parallelSensorsMaxThreads = Math.max(Runtime.getRuntime().availableProcessors() + parallelSensorsMaxThreads, 1);
            } else if (parallelSensorsMaxThreads == 0) {
                parallelSensorsMaxThreads = Math.max(Runtime.getRuntime().availableProcessors() / 4, 1);
            }

            if (parallelSensorsEnabled) {
                LOGGER.info("Using {} threads for Parallel Sensor Phase", parallelSensorsMaxThreads);
            }
        }
    }

    public static class GuruMode {
        private static final ConfigCategory category = ConfigCategory.GURU_MODE;
        public static int[] regionizedChunkTickingAffinity = new int[0];
        public static int[] asyncPathfindingAffinity = new int[0];
        public static int[] parallelSensorsAffinity = new int[0];
        public static int[] parallelEntityTrackerAffinity = new int[0];
        public static int[] asyncChunkSendingAffinity = new int[0];

        public static boolean shouldLoad() {
            return AsyncCategory.guruMode;
        }

        public static void load() {
            regionizedChunkTickingAffinity = getIntArray(ConfigCategory.GURU_MODE.key("regionized-chunk-ticking-affinity"), regionizedChunkTickingAffinity);
            asyncPathfindingAffinity = getIntArray(ConfigCategory.GURU_MODE.key("async-pathfinding-affinity"), asyncPathfindingAffinity);
            parallelSensorsAffinity = getIntArray(ConfigCategory.GURU_MODE.key("parallel-sensors-affinity"), parallelSensorsAffinity);
            parallelEntityTrackerAffinity = getIntArray(ConfigCategory.GURU_MODE.key("parallel-entity-tracker-affinity"), parallelEntityTrackerAffinity);
            asyncChunkSendingAffinity = getIntArray(ConfigCategory.GURU_MODE.key("async-chunk-sending-affinity"), asyncChunkSendingAffinity);
        }
    }

    public static class PerformanceCategory {
        private static final ConfigCategory category = ConfigCategory.PERFORMANCE;
        // Chunk settings
        public static boolean nativeAccelerationEnabled = false;
        public static boolean allowAVX512 = false;
        public static int isaTargetLevelOverride = -1;
        public static long chunkDataCacheSoftLimit = 8192L;
        public static long chunkDataCacheLimit = 32678L;
        public static int maxViewDistance = 32;
        public static int playerNearChunkDetectionRange = 128;
        public static ChunkSystemAlgorithm chunkWorkerAlgorithm = ChunkSystemAlgorithm.MOONRISE;
        public static boolean endBiomeCacheEnabled = false;
        public static int endBiomeCacheCapacity = 1024;
        public static boolean smoothBedrockLayer = false;
        public static boolean enableStructureLayoutOptimizer = true;
        public static boolean deduplicateShuffledTemplatePoolElementList = false;

        // General optimizations
        public static boolean disableMethodProfiler = true;
        public static boolean skipUselessSecondaryPoiSensor = true;
        public static boolean clumpOrbs = false;
        public static boolean enableSuffocationOptimization = true;
        public static boolean useCompactBitStorage = false;
        public static boolean commandBlockParseResultsCaching = true;
        public static boolean sheepOptimization = true;
        public static boolean reduceChuckLoadAndLookup = true;
        public static boolean createSnapshotOnRetrievingBlockState = true;
        public static boolean sleepingBlockEntity = false;
        public static boolean equipmentTracking = false;
        public static boolean hopperThrottleWhenFull = false;
        public static int hopperThrottleSkipTicks = 0;
        public static boolean idleMinecartEnabled = true;
        public static int idleMinecartRecheckInterval = 20;
        public static boolean hiddenBlockUpdatesEnabled = true;
        public static boolean stillVehicleSyncEnabled = true;
        public static boolean stillEntitySyncEnabled = true;
        public static boolean stillEntitySyncLiving = true; // SkyHand - still mobs and players
        public static boolean stillEntitySyncSkipFullSync = true; // SkyHand - still entities: no periodic full sync
        public static boolean stillCollisionShulkers = true; // SkyHand - Skip the ticks of a still collision shulker
        public static boolean closeCollisionShulkers = true; // SkyHand - Skip the ticks of a still collision shulker
        public static boolean hiddenEquipmentChanges = true; // SkyHand - Hidden equipment changes
        public static boolean playerScoreToSelf = true; // SkyHand - Hidden equipment changes
        public static boolean asyncPlayerDataWrites = true;
        public static boolean leanPlayerSaves = true; // SkyHand - lean player saves
        public static boolean inventoryCriteriaIndex = true; // SkyHand - inventory change criteria indexed by item
        public static boolean linearStatsDecode = true; // SkyHand - linear stats decode
        public static boolean cheapBlockEntityCount = true; // SkyHand - cheap block entity count
        public static boolean gradualChunkClosing = true; // SkyHand - Chunks closed a few at a time
        public static long gradualChunkClosingNanos = 1_000_000L; // SkyHand - Chunks closed a few at a time
        public static boolean spreadWorldSaves = true; // SkyHand - World saves spread out
        public static boolean spreadPluginTasks = true; // SkyHand - Plugin tasks spread out
        public static boolean clockSpeedSync = true;
        public static int clockSpeedSyncOldClientResyncTicks = 4;

        // DAB settings
        public static boolean dabEnabled = false;
        public static int dabStartDistance = 12;
        public static int dabStartDistanceSquared;
        public static int dabMaximumActivationFrequency = 20;
        public static int dabActivationDistanceMod = 8;
        public static boolean dabDontEnableIfInWater = false;
        public static List<String> dabBlackedEntities = new ArrayList<>(Arrays.asList(
            "villager",
            "axolotl",
            "hoglin",
            "zombified_piglin",
            "goat"
        ));

        // Virtual threads
        public static boolean virtualThreadsEnabled = true;
        public static boolean virtualBukkitScheduler = true;
        public static boolean virtualChatScheduler = true;
        public static boolean virtualTabCompleteScheduler = true;
        public static boolean virtualAsyncExecutor = true;
        public static boolean virtualCommandBuilderScheduler = true;
        public static boolean virtualServerTextFilterPool = true;

        public static void load() {
            chunkSettings();
            optimizationSettings();
            dab();
            virtualThreads();
        }

        private static void chunkSettings() {
            nativeAccelerationEnabled = getBoolean(ConfigCategory.PERFORMANCE.key("chunks.native-acceleration.enabled"), nativeAccelerationEnabled,
                "Enables native (C2ME) acceleration of world generation math.",
                "",
                "WARNING: native floating-point math may not be bit-identical to Java's, so worlds",
                "generated with this enabled can differ block-by-block from vanilla generation and",
                "between machines with different CPU ISA levels. Seed-parity is NOT guaranteed.");

            allowAVX512 = getBoolean(ConfigCategory.PERFORMANCE.key("chunks.native-acceleration.allow-avx512"), allowAVX512,
                "Enables AVX512 support for natives-math optimizations",
                "",
                "Read more about AVX512: https://en.wikipedia.org/wiki/AVX-512");
            isaTargetLevelOverride = getInt(ConfigCategory.PERFORMANCE.key("chunks.native-acceleration.isa-target-level-override"), isaTargetLevelOverride,
                "Overrides the ISA target located by the native loader, which allows forcing AVX512 (x86_64: 8-10 for AVX512, 12-13 for AVX10.2).",
                "Value must be between 0-13, and -1 to disable override");

            if (isaTargetLevelOverride < -1 || isaTargetLevelOverride > 13) {
                LOGGER.warn("Invalid ISA target level override: {}, resetting to -1", isaTargetLevelOverride);
                isaTargetLevelOverride = -1;
            }

            if (nativeAccelerationEnabled) {
                try {
                    if (org.bxteam.divinemc.math.NativeLoader.currentMachineTarget == null) {
                        nativeAccelerationEnabled = false;
                    }
                } catch (Throwable t) {
                    LOGGER.error("Failed to initialize native math acceleration, continuing without it", t);
                    nativeAccelerationEnabled = false;
                }
            }

            chunkDataCacheSoftLimit = getLong(ConfigCategory.PERFORMANCE.key("chunks.chunk-data-cache-soft-limit"), chunkDataCacheSoftLimit);
            chunkDataCacheLimit = getLong(ConfigCategory.PERFORMANCE.key("chunks.chunk-data-cache-limit"), chunkDataCacheLimit);
            maxViewDistance = getInt(ConfigCategory.PERFORMANCE.key("chunks.max-view-distance"), maxViewDistance,
                "Changes the maximum view distance for the server, allowing clients to have render distances higher than 32");
            playerNearChunkDetectionRange = getInt(ConfigCategory.PERFORMANCE.key("chunks.player-near-chunk-detection-range"), playerNearChunkDetectionRange,
                "In certain checks, like if a player is near a chunk(primarily used for spawning), it checks if the player is within a certain",
                "circular range of the chunk. This configuration allows configurability of the distance(in blocks) the player must be to pass the check.",
                "",
                "This value is used in the calculation 'range/16' to get the distance in chunks any player must be to allow the check to pass.",
                "By default, this range is computed to 8, meaning a player must be within an 8 chunk radius of a chunk position to pass.",
                "Keep in mind the result is rounded to the nearest whole number.");
            chunkWorkerAlgorithm = ChunkSystemAlgorithm.valueOf(getString(ConfigCategory.PERFORMANCE.key("chunks.chunk-worker-algorithm"), chunkWorkerAlgorithm.name(),
                "Algorithm used to determine the number of worker threads for chunk loading and generation.",
                "",
                "Available algorithms:",
                " - MOONRISE: Paper's default algorithm. Conservative approach, uses fewer threads (CPU cores / 2).",
                " - C2ME: More aggressive thread allocation than MOONRISE. Considers both CPU cores and available memory. May use more threads on high-end systems.",
                " - C2ME_NEW: Modern C2ME algorithm. Balanced approach between MOONRISE and C2ME. Optimized for current hardware, slightly less aggressive than old C2ME."));

            endBiomeCacheEnabled = getBoolean(ConfigCategory.PERFORMANCE.key("chunks.end-biome-cache-enabled"), endBiomeCacheEnabled,
                "Enables the end biome cache, which can accelerate The End worldgen.");
            endBiomeCacheCapacity = getInt(ConfigCategory.PERFORMANCE.key("chunks.end-biome-cache-capacity"), endBiomeCacheCapacity,
                "The cache capacity for the end biome cache. Only used if end-biome-cache-enabled is true.");

            smoothBedrockLayer = getBoolean(ConfigCategory.PERFORMANCE.key("chunks.smooth-bedrock-layer"), smoothBedrockLayer,
                "Smoothens the bedrock layer at the bottom of overworld, and on the top of nether during the world generation.");

            enableStructureLayoutOptimizer = getBoolean(ConfigCategory.PERFORMANCE.key("chunks.experimental.enable-structure-layout-optimizer"), enableStructureLayoutOptimizer,
                "Enables a port of the mod StructureLayoutOptimizer, which optimizes general Jigsaw structure generation");
            deduplicateShuffledTemplatePoolElementList = getBoolean(ConfigCategory.PERFORMANCE.key("chunks.experimental.deduplicate-shuffled-template-pool-element-list"), deduplicateShuffledTemplatePoolElementList,
                "Whether to use an alternative strategy to make structure layouts generate slightly even faster than",
                "the default optimization this mod has for template pool weights. This alternative strategy works by",
                "changing the list of pieces that structures collect from the template pool to not have duplicate entries.",
                "",
                "This will not break the structure generation, but it will make the structure layout different than",
                "if this config was off (breaking vanilla seed parity). The cost of speed may be worth it in large",
                "modpacks where many structure mods are using very high weight values in their template pools.");

            if (playerNearChunkDetectionRange < 0) {
                LOGGER.warn("Invalid player near chunk detection range: {}, resetting to default (128)", playerNearChunkDetectionRange);
                playerNearChunkDetectionRange = 128;
            }
        }

        private static void optimizationSettings() {
            disableMethodProfiler = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.disable-method-profiler"), disableMethodProfiler,
                "Disables the method profiler to save some performance. Mainly used for debugging purposes.");
            skipUselessSecondaryPoiSensor = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.skip-useless-secondary-poi-sensor"), skipUselessSecondaryPoiSensor);
            clumpOrbs = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.clump-orbs"), clumpOrbs,
                "Clumps experience orbs together to reduce entity count");
            enableSuffocationOptimization = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.enable-suffocation-optimization"), enableSuffocationOptimization,
                "Optimizes the suffocation check by selectively skipping the check in a way that still appears vanilla.",
                "This option should be left enabled on most servers, but is provided as a configuration option if the vanilla deviation is undesirable.");
            useCompactBitStorage = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.use-compact-bit-storage"), useCompactBitStorage,
                "Fixes memory waste caused by sending empty chunks as if they contain blocks. Can significantly reduce memory usage.");
            commandBlockParseResultsCaching = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.command-block-parse-results-caching"), commandBlockParseResultsCaching,
                "Caches the parse results of command blocks, can significantly reduce performance impact.");
            sheepOptimization = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.sheep-optimization"), sheepOptimization,
                "Enables optimization from Carpet Fixes mod, using a prebaked list of all the possible colors and combinations for sheep.");
            reduceChuckLoadAndLookup = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.reduce-chunk-load-and-lookup"), reduceChuckLoadAndLookup,
                "If enabled, optimizes chunk loading and block state lookups by reducing the number of chunk accesses required during operations such as Enderman teleportation.");
            createSnapshotOnRetrievingBlockState = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.create-snapshot-on-retrieving-block-state"), createSnapshotOnRetrievingBlockState,
                "Whether to create a snapshot (copy) of BlockState data when plugins retrieve them.",
                "If false, plugins get direct BlockState access for better performance but risk data corruption from poor plugin design.");
            sleepingBlockEntity = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.sleeping-block-entity"), sleepingBlockEntity,
                "When enabled, block entities will enter a sleep state when they are inactive.");
            equipmentTracking = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.equipment-tracking"), equipmentTracking,
                "When enabled, skips repeated checks whether the equipment of an entity changed.",
                "Keep off unless sleeping-block-entity is on: items changed in place (wear, count) are only noticed with it, so",
                "players would not see the equipment of a mob get damaged or break.");

            hopperThrottleWhenFull = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.hopper-throttle-when-full.enabled"), hopperThrottleWhenFull,
                "When enabled, hoppers will throttle if target container is full.");
            hopperThrottleSkipTicks = getInt(ConfigCategory.PERFORMANCE.key("optimizations.hopper-throttle-when-full.skip-ticks"), hopperThrottleSkipTicks,
                "The amount of ticks to skip when the hopper is throttled.");

            idleMinecartEnabled = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.idle-minecart.enabled"), idleMinecartEnabled,
                "When enabled, a minecart resting on a rail without passenger skips its rail physics until it is pushed, moved,",
                "ridden or hit, or its rail changes (removed, reshaped, powered or unpowered). Hopper minecarts keep picking up items.");
            idleMinecartRecheckInterval = getInt(ConfigCategory.PERFORMANCE.key("optimizations.idle-minecart.recheck-interval"), idleMinecartRecheckInterval,
                "An idle minecart still runs a full tick every this many ticks, for changes nothing reports (a block removed next to it).");
            if (idleMinecartRecheckInterval < 1) {
                LOGGER.warn("Invalid idle minecart recheck interval: {}, resetting to default (20)", idleMinecartRecheckInterval);
                idleMinecartRecheckInterval = 20;
            }

            hiddenBlockUpdatesEnabled = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.hidden-block-updates.enabled"), hiddenBlockUpdatesEnabled,
                "When enabled, block changes that look the same on screen are not sent to players (tripwire powered or disarmed,",
                "hopper enabled, dispenser and dropper triggered, note block powered, leaves distance, beehive honey below 5),",
                "nor a cactus grown where it breaks on the next tick (cactus farms): players still get its break and item.");

            stillVehicleSyncEnabled = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.still-vehicle-sync.enabled"), stillVehicleSyncEnabled,
                "When enabled, a boat, minecart, shulker or happy ghast that has not moved since its last position packet is not sent",
                "again every 3 ticks. It is still sent in full precision as soon as it moves, turns or lands, when a player starts",
                "tracking it, and once a minute.");

            stillEntitySyncEnabled = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.still-entity-sync.enabled"), stillEntitySyncEnabled,
                "When enabled, a display, an interaction or a marker or no-gravity armor stand that has not moved since its last",
                "position packet is not sent again every 3 seconds: clients never move these entities themselves. It is still sent",
                "as soon as it moves or turns, when a player starts tracking it, and every 400 updates (20 s for displays, 1 min",
                "otherwise). Entities carrying a player keep the vanilla resend.");
            stillEntitySyncLiving = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.still-entity-sync.living-entities"), stillEntitySyncLiving,
                "Same for mobs, armor stands and players standing still: clients only move them when the server says so (a mob or",
                "another player is never simulated by the client unless the player rides it). Items, experience orbs, falling",
                "blocks, TNT and projectiles, which clients move themselves, keep the resend every 3 seconds.");
            stillEntitySyncSkipFullSync = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.still-entity-sync.skip-unchanged-full-sync"), stillEntitySyncSkipFullSync,
                "These still entities also skip the full position sync every 400 updates when nothing was sent since the last one:",
                "every viewer already has their exact position and rotation from it (or from the sync sent when it started tracking).");

            hiddenEquipmentChanges = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.hidden-equipment-changes.enabled"), hiddenEquipmentChanges,
                "When enabled, a held or worn item that changes in a way other players cannot see (wear, stack size, lore, plugin data,",
                "repair cost of the same item, with the same damaged and broken look) is not sent again to the players around, and its",
                "attribute modifiers are not removed and added back. Body armor (wolf armor cracks) keeps the vanilla behaviour. The",
                "holder's own inventory and attributes are unchanged and plugins still get the equipment change events.");
            playerScoreToSelf = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.player-score-to-self.enabled"), playerScoreToSelf,
                "When enabled, a player's score (raised by every experience point picked up, shown on their own death screen) is only",
                "sent to that player instead of every player around.");

            asyncPlayerDataWrites = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.async-player-data-writes.enabled"), asyncPlayerDataWrites,
                "When enabled, player files (.dat, advancements, stats) are compressed and written to disk on a background thread.",
                "The data itself is still taken on the main thread at the same moment. A read of a player file waits for its",
                "pending write, and the server writes everything still queued before it stops.");

            leanPlayerSaves = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.lean-player-saves.enabled"), leanPlayerSaves,
                "When enabled, a player's advancements file is only written again when their progress changed since it was last",
                "written (the first save after joining always writes it), and the statistics are copied on the main thread and",
                "turned into JSON on the background writer instead (needs async-player-data-writes). Same files on disk.");

            inventoryCriteriaIndex = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.inventory-criteria-index.enabled"), inventoryCriteriaIndex,
                "When enabled, a change in a player's inventory (pickup, click, a menu opening) only tests the advancement criteria",
                "that can match the changed item (inventory_changed criteria naming it, or looking at the whole inventory), instead",
                "of every unfinished one, such as the hundreds of recipe unlocks. Same advancements and recipes are granted.");

            // SkyHand start - linear stats decode
            linearStatsDecode = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.linear-stats-decode.enabled"), linearStatsDecode,
                "When enabled, a player's statistics file is read in linear time when they join: the game compares each statistic",
                "read with all the ones before it (a veteran's file holds hundreds per type: several ms on the main thread at login).",
                "Same statistics, same errors for unknown entries.");
            // SkyHand end - linear stats decode

            // SkyHand start - cheap block entity count
            stillCollisionShulkers = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.still-collision-shulkers.enabled"), stillCollisionShulkers,
                "When enabled, a shulker without AI that is silent and invulnerable, or rides an interaction or a display (the invisible",
                "walls display models use for their collisions), runs a full tick once a second instead of every tick, as long as it is",
                "not hurt, burning, moved, opened, ridden or under an effect that runs out. It still blocks players and mobs, can be hit,",
                "and reacts on the next tick.");
            closeCollisionShulkers = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.still-collision-shulkers.close-open-ones"), closeCollisionShulkers,
                "Closes the silent, invulnerable ones found open: before build 204, mobs without AI ran their goals when no player was",
                "near, so many of these walls were saved open (0.2 or 1 block too high). Turn off to give such a shulker its own Peek.");
            cheapBlockEntityCount = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.cheap-block-entity-count.enabled"), cheapBlockEntityCount,
                "When enabled, World#getTileEntityCount (asked every minute by the bundled spark for its world statistics) adds up",
                "the block entities of the world's ticking chunks directly, instead of copying the list of every chunk holder of the",
                "world (ticking or not) first. Same count.");
            // SkyHand end - cheap block entity count

            // SkyHand start - Chunks closed a few at a time
            gradualChunkClosing = getBoolean(ConfigCategory.PERFORMANCE.key("spikes.gradual-chunk-closing.enabled"), gradualChunkClosing,
                "A player who leaves or teleports lets go of a few hundred chunks at once. When enabled, they stop ticking at once but are",
                "closed a few per tick, instead of all in the same tick with what every plugin does for each of them. Takes effect at once",
                "on /divinemc reload.");
            gradualChunkClosingNanos = (long) (Math.clamp(getDouble(ConfigCategory.PERFORMANCE.key("spikes.gradual-chunk-closing.max-milliseconds"), gradualChunkClosingNanos / 1_000_000D,
                "Time given to it in each tick, per world. A share of the chunks waiting is closed in any case: none waits more than a few seconds."), 0.1D, 50D) * 1_000_000D);
            // SkyHand end - Chunks closed a few at a time
            // SkyHand start - World saves spread out
            spreadWorldSaves = getBoolean(ConfigCategory.PERFORMANCE.key("spikes.spread-world-saves"), spreadWorldSaves,
                "When enabled, each world writes its data at its own moment of the auto-save interval, instead of all of them in the same tick.");
            // SkyHand end - World saves spread out
            // SkyHand start - Plugin tasks spread out
            spreadPluginTasks = getBoolean(ConfigCategory.PERFORMANCE.key("spikes.spread-plugin-tasks"), spreadPluginTasks,
                "Plugins all start their repeating tasks in the same tick, when the server starts: those that run every second then all run",
                "in the same tick, for good. When enabled, each plugin gets its own tick within the period. Only the tasks registered before the",
                "first tick are concerned: their first run is on time, and the second one comes up to one period (at most 10 seconds) later.");
            // SkyHand end - Plugin tasks spread out

            clockSpeedSync = getBoolean(ConfigCategory.PERFORMANCE.key("optimizations.clock-speed-sync.enabled"), clockSpeedSync,
                "When enabled, players get the speed of the world clocks (purpur daylight-cycle-ticks) and their client runs them,",
                "instead of one packet per clock and per player every tick in each world where time advances. The clocks are sent",
                "again when day turns to night and back, when a command or a plugin changes them, and when a player joins the world.");
            clockSpeedSyncOldClientResyncTicks = getInt(ConfigCategory.PERFORMANCE.key("optimizations.clock-speed-sync.old-client-resync-ticks"), clockSpeedSyncOldClientResyncTicks,
                "While a clock runs faster or slower than normal (purpur daylight-cycle-ticks other than 12000), the clock of the sky",
                "is sent again every this many ticks: clients older than 26.1 (ViaBackwards) ignore the speed. 0 = never.");
        }

        private static void dab() {
            dabEnabled = getBoolean(ConfigCategory.PERFORMANCE.key("dab.enabled"), dabEnabled,
                "Enables DAB feature");
            dabStartDistance = getInt(ConfigCategory.PERFORMANCE.key("dab.start-distance"), dabStartDistance,
                "This value determines how far away an entity has to be");
            dabStartDistanceSquared = dabStartDistance * dabStartDistance;
            dabMaximumActivationFrequency = getInt(ConfigCategory.PERFORMANCE.key("dab.maximum-activation-frequency"), dabMaximumActivationFrequency,
                "How often in ticks, the furthest entity will get their pathfinders and behaviors ticked.");
            dabActivationDistanceMod = getInt(ConfigCategory.PERFORMANCE.key("dab.activation-distance-mod"), dabActivationDistanceMod,
                "Modifies an entity's tick frequency.",
                "The exact calculation to obtain the tick frequency for an entity is: freq = (distanceToPlayer^2) / (2^value), where value is this configuration setting.",
                "Large servers may want to reduce the value to 7, but this value should never be reduced below 6. If you want further away entities to tick more often, set the value to 9");
            dabDontEnableIfInWater = getBoolean(ConfigCategory.PERFORMANCE.key("dab.dont-enable-if-in-water"), dabDontEnableIfInWater,
                "When this is enabled, non-aquatic entities in the water will not be affected by DAB.");
            dabBlackedEntities = getStringList(ConfigCategory.PERFORMANCE.key("dab.blacked-entities"), dabBlackedEntities,
                "Use this configuration option to specify that certain entities should not be impacted by DAB.");

            setComment(ConfigCategory.PERFORMANCE.key("dab"),
                "DAB is an optimization that reduces the frequency of brain ticks. Brain ticks are very intensive, which is why they",
                "are limited. DAB can be tuned to meet your preferred performance-experience tradeoff. The farther away entities",
                "are from players, the less frequently their brains will be ticked. While DAB does impact the AI goal selector",
                "behavior of all entities, the only entities who's brain ticks are limited are: Villager, Axolotl, Hoglin, Zombified Piglin and Goat");

            for (EntityType<?> entityType : BuiltInRegistries.ENTITY_TYPE) {
                entityType.dabEnabled = true;
            }

            final String DEFAULT_PREFIX = Identifier.DEFAULT_NAMESPACE + Identifier.NAMESPACE_SEPARATOR;
            for (String name : dabBlackedEntities) {
                String lowerName = name.toLowerCase(Locale.ROOT);
                String typeId = lowerName.startsWith(DEFAULT_PREFIX) ? lowerName : DEFAULT_PREFIX + lowerName;

                EntityType.byString(typeId).ifPresentOrElse(entityType -> entityType.dabEnabled = false, () -> LOGGER.warn("Unknown entity {}, in {}", name, ConfigCategory.PERFORMANCE.key("dab.blacked-entities")));
            }
        }

        private static void virtualThreads() {
            virtualThreadsEnabled = getBoolean(ConfigCategory.PERFORMANCE.key("virtual-threads.enabled"), virtualThreadsEnabled,
                "Enables use of virtual threads that was added in Java 21");

            virtualBukkitScheduler = getBoolean(ConfigCategory.PERFORMANCE.key("virtual-threads.bukkit-scheduler"), virtualBukkitScheduler,
                "Uses virtual threads for the Bukkit scheduler.");
            virtualChatScheduler = getBoolean(ConfigCategory.PERFORMANCE.key("virtual-threads.chat-scheduler"), virtualChatScheduler,
                "Uses virtual threads for the Chat scheduler.");
            virtualTabCompleteScheduler = getBoolean(ConfigCategory.PERFORMANCE.key("virtual-threads.tab-complete-scheduler"), virtualTabCompleteScheduler,
                "Uses virtual threads for the Tab Complete scheduler.");
            virtualAsyncExecutor = getBoolean(ConfigCategory.PERFORMANCE.key("virtual-threads.async-executor"), virtualAsyncExecutor,
                "Uses virtual threads for the MCUtil async executor.");
            virtualCommandBuilderScheduler = getBoolean(ConfigCategory.PERFORMANCE.key("virtual-threads.command-builder-scheduler"), virtualCommandBuilderScheduler,
                "Uses virtual threads for the Async Command Builder Thread Pool.");
            virtualServerTextFilterPool = getBoolean(ConfigCategory.PERFORMANCE.key("virtual-threads.server-text-filter-pool"), virtualServerTextFilterPool,
                "Uses virtual threads for the server text filter pool.");
        }
    }

    public static class FixesCategory {
        private static final ConfigCategory category = ConfigCategory.FIXES;
        // Gameplay fixes
        public static boolean fixIncorrectBounceLogic = false;
        public static boolean updateSuppressionCrashFix = true;
        public static boolean ignoreMovedTooQuicklyWhenLagging = true;
        public static boolean alwaysAllowWeirdMovement = true;
        public static boolean acceptMissingTickEnd = true; // SkyHand - Accept a missing client tick end
        public static boolean ignoreClickOnOneself = true; // SkyHand - Ignore a click on oneself
        public static boolean mineDuringLag = true; // SkyHand - Mining time counted from the player's packets

        // Miscellaneous fixes
        public static boolean forceMinecraftCommand = false;
        public static boolean disableLeafDecay = false;
        public static boolean trimCommandTrailingSpaces = true;
        public static boolean unknownCommandSpigotMessage = true;
        public static net.kyori.adventure.text.@Nullable Component unknownCommandMessage;

        // MC Bug fixes
        public static boolean fixMc258859 = false;
        public static boolean fixMc200418 = false;
        public static boolean fixMc2025 = false;
        public static boolean fixMc94054 = false;
        public static boolean fixMc183990 = false;
        public static boolean fixMc118740 = false;
        public static boolean fixMc28289 = false;
        public static boolean fixMc73719 = false;

        public static void load() {
            gameplayFixes();
            miscFixes();
            bugFixes();
        }

        private static void gameplayFixes() {
            fixIncorrectBounceLogic = getBoolean(ConfigCategory.FIXES.key("gameplay.fix-incorrect-bounce-logic"), fixIncorrectBounceLogic,
                "Fixes incorrect bounce logic in SlimeBlock.");
            updateSuppressionCrashFix = getBoolean(ConfigCategory.FIXES.key("gameplay.update-suppression-crash-fix"), updateSuppressionCrashFix);
            ignoreMovedTooQuicklyWhenLagging = getBoolean(ConfigCategory.FIXES.key("gameplay.ignore-moved-too-quickly-when-lagging"), ignoreMovedTooQuicklyWhenLagging,
                "Improves general gameplay experience of the player when the server is lagging, as they won't get lagged back (message 'moved too quickly')");
            alwaysAllowWeirdMovement = getBoolean(ConfigCategory.FIXES.key("gameplay.always-allow-weird-movement"), alwaysAllowWeirdMovement,
                "Means ignoring messages like 'moved too quickly' and 'moved wrongly'");
            // SkyHand start - Accept a missing client tick end
            acceptMissingTickEnd = getBoolean(ConfigCategory.FIXES.key("gameplay.accept-missing-tick-end"), acceptMissingTickEnd,
                "The game kicks, without a word in the console, a player who sends two positions without telling the end of its tick in between.",
                "1.21.2 and 1.21.3 clients translated by ViaBackwards do so when they join. The second position ends the tick instead.");
            // SkyHand end - Accept a missing client tick end
            // SkyHand start - Ignore a click on oneself
            ignoreClickOnOneself = getBoolean(ConfigCategory.FIXES.key("gameplay.ignore-click-on-oneself"), ignoreClickOnOneself,
                "The game disconnects a player who clicks on himself. An ordinary client does it as soon as a plugin puts its camera on another entity:",
                "the crosshair then starts inside the player's own character. The click is ignored instead.");
            // SkyHand end - Ignore a click on oneself
            // SkyHand start - Mining time counted from the player's packets
            mineDuringLag = getBoolean(ConfigCategory.FIXES.key("gameplay.mine-during-lag"), mineDuringLag,
                "Blocks a player mines while the server is stuck stay broken, instead of coming back once it recovers.",
                "The server then counts the time between the two packets of the player rather than its own ticks. Takes effect at once on /divinemc reload.");
            // SkyHand end - Mining time counted from the player's packets
        }

        private static void miscFixes() {
            forceMinecraftCommand = getBoolean(ConfigCategory.FIXES.key("misc.force-minecraft-command"), forceMinecraftCommand,
                "Whether to force the use of vanilla commands over plugin commands.");
            disableLeafDecay = getBoolean(ConfigCategory.FIXES.key("misc.disable-leaf-decay"), disableLeafDecay,
                "Disables leaf block decay.");
            trimCommandTrailingSpaces = getBoolean(ConfigCategory.FIXES.key("misc.trim-command-trailing-spaces"), trimCommandTrailingSpaces,
                "Removes the spaces at the end of a player command before it is parsed.",
                "Brigadier reads them as the start of an argument that does not exist: '/list ' is refused with 'Incorrect argument for command' while '/list' works.");
            unknownCommandSpigotMessage = getBoolean(ConfigCategory.FIXES.key("misc.unknown-command-spigot-message"), unknownCommandSpigotMessage,
                "Answers a command refused at parsing (unknown command, incorrect argument) with misc.unknown-command-message, as Spigot did with",
                "messages.unknown-command of spigot.yml, instead of the vanilla message with its '<--[HERE]' context. An empty text sends nothing,",
                "messages.send-command-parse-failure-message: false in paper-global.yml still sends nothing, and an UnknownCommandEvent listener can change the message.");
            final String unknownCommandKey = ConfigCategory.FIXES.key("misc.unknown-command-message");
            final String unknownCommandText = getString(unknownCommandKey, config.contains(unknownCommandKey) ? DEFAULT_UNKNOWN_COMMAND_MESSAGE : legacySpigotUnknownCommandMessage(),
                "Text of misc.unknown-command-spigot-message, with & color codes. Taken from spigot.yml when Paper moved that file to its legacy-backup folder.");
            unknownCommandMessage = unknownCommandText.isEmpty()
                ? null
                : net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer.legacySection().deserialize(org.bukkit.ChatColor.translateAlternateColorCodes('&', unknownCommandText).replace("\\n", "\n"));
        }

        private static final String DEFAULT_UNKNOWN_COMMAND_MESSAGE = "Unknown command. Type \"/help\" for help.";

        private static String legacySpigotUnknownCommandMessage() {
            // Paper 26.4 keeps only a boolean of spigot.yml's messages.unknown-command: the text survives in the backup of the old file.
            try {
                final File paperDirectory = (File) net.minecraft.server.MinecraftServer.getServer().options.valueOf("paper-settings-directory");
                final File backup = new File(paperDirectory, "legacy-backup/spigot.yml.old");
                if (backup.isFile()) {
                    final String text = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(backup).getString("messages.unknown-command");
                    if (text != null) {
                        LOGGER.info("Migrated messages.unknown-command of {} -> {}", backup, ConfigCategory.FIXES.key("misc.unknown-command-message"));
                        return text;
                    }
                }
            } catch (RuntimeException e) {
                LOGGER.warn("Could not read the unknown command message of the old spigot.yml", e);
            }
            return DEFAULT_UNKNOWN_COMMAND_MESSAGE;
        }

        private static void bugFixes() {
            fixMc258859 = getBoolean(ConfigCategory.FIXES.key("bug.fix-mc-258859"), fixMc258859,
                "Fixes MC-258859: https://bugs.mojang.com/browse/MC-258859",
                "Fixes slopes visual bug in biomes like Snowy Slopes, Frozen Peaks, Jagged Peaks, and including Terralith.");
            fixMc200418 = getBoolean(ConfigCategory.FIXES.key("bug.fix-mc-200418"), fixMc200418,
                "Fixes MC-200418: https://bugs.mojang.com/browse/MC-200418",
                "Baby zombie villagers stay as jockey variant.");
            fixMc2025 = getBoolean(ConfigCategory.FIXES.key("bug.fix-mc-2025"), fixMc2025,
                "Fixes MC-2025: https://bugs.mojang.com/browse/MC-2025",
                "Mobs going out of fenced areas/suffocate in blocks when loading chunks.");
            fixMc94054 = getBoolean(ConfigCategory.FIXES.key("bug.fix-mc-94054"), fixMc94054,
                "Fixes MC-94054: https://bugs.mojang.com/browse/MC-94054",
                "Cave spiders spin around when walking.");
            fixMc183990 = getBoolean(ConfigCategory.FIXES.key("bug.fix-mc-183990"), fixMc183990,
                "Fixes MC-183990: https://bugs.mojang.com/browse/MC-183990",
                "AI of some mobs breaks when their target dies.");
            fixMc118740 = getBoolean(ConfigCategory.FIXES.key("bug.fix-mc-118740"), fixMc118740,
                "Fixes MC-118740: https://bugs.mojang.com/browse/MC-118740",
                "Any right click resets attack cooldown.");
            fixMc28289 = getBoolean(ConfigCategory.FIXES.key("bug.fix-mc-28289"), fixMc28289,
                "Fixes MC-28289: https://bugs.mojang.com/browse/MC-28289",
                "Switching items at the same time as attacking carries over the attributes and enchantments of the previously held item.");
            fixMc73719 = getBoolean(ConfigCategory.FIXES.key("bug.fix-mc-73719"), fixMc73719,
                "Fixes MC-73719: https://bugs.mojang.com/browse/MC-73719",
                "Ender dragons with NoAI don't visually move on the client and keep their hitboxes at the old position.");
        }
    }

    public static class MiscCategory {
        private static final ConfigCategory category = ConfigCategory.MISC;
        // Secure seed
        public static boolean enableSecureSeed = false;
        public static HashingVersion secureSeedHashingVersion = HashingVersion.BLAKE2B;

        // Lag compensation
        public static boolean lagCompensationEnabled = false; // SkyHand - off: see the config comment
        public static boolean blockEntityAcceleration = false;
        public static boolean blockBreakingAcceleration = true;
        public static boolean eatingAcceleration = true;
        public static boolean potionEffectAcceleration = true;
        public static boolean fluidAcceleration = true;
        public static boolean pickupAcceleration = true;
        public static boolean portalAcceleration = true;
        public static boolean randomTickSpeedAcceleration = true;

        // Sentry
        public static String sentryDsn = "";
        public static String logLevel = "WARN";
        public static boolean onlyLogThrown = true;

        // Old features
        public static boolean copperBulb1gt = false;
        public static boolean crafter1gt = false;

        // SkyHand: action bar courtesy
        public static boolean actionBarCourtesy = true;
        public static int actionBarCourtesyHoldMs = 3000;
        public static int actionBarCourtesyRepeatWindowMs = 4000;
        public static boolean actionBarCourtesyDebug = false;

        // SkyHand: keep long tooltip lines
        public static boolean keepLongTooltipLines = true;

        public static void load() {
            secureSeed();
            lagCompensation();
            sentrySettings();
            oldFeatures();
            actionBarCourtesy();
            keepLongTooltipLines();
        }

        private static void keepLongTooltipLines() {
            keepLongTooltipLines = getBoolean(ConfigCategory.MISC.key("keep-long-tooltip-lines"), keepLongTooltipLines,
                "Since 26.4 the client wraps every tooltip line wider than 170 pixels.",
                "Items with a custom name, an item name or a lore are shown to players with split_lines false,",
                "in inventories, chat hovers and dialogs, so names and lores keep the layout they were written with.",
                "Only what is sent to players changes: saved items are untouched.");
        }

        private static void actionBarCourtesy() {
            actionBarCourtesy = getBoolean(ConfigCategory.MISC.key("action-bar-courtesy.enabled"), actionBarCourtesy,
                "Keeps a one-off action bar message readable when a plugin refreshes its own bar in a loop (vanish, combat timer...).",
                "A plugin refreshes a loop from its third message in a row, each less than repeat-window-ms after the previous one.",
                "Any other message is shown and holds the bar for hold-ms: meanwhile, refreshes and empty messages from other plugins are dropped.");
            actionBarCourtesyHoldMs = getInt(ConfigCategory.MISC.key("action-bar-courtesy.hold-ms"), actionBarCourtesyHoldMs,
                "How long a message holds the bar. The client shows an action bar for 3 seconds (2 s, then a 1 s fade).");
            actionBarCourtesyRepeatWindowMs = getInt(ConfigCategory.MISC.key("action-bar-courtesy.repeat-window-ms"), actionBarCourtesyRepeatWindowMs,
                "Longest gap between two messages of the same plugin that still continues its loop.");
            actionBarCourtesyDebug = getBoolean(ConfigCategory.MISC.key("action-bar-courtesy.debug"), actionBarCourtesyDebug,
                "Logs every action bar with the plugin that sent it, and the ones dropped.");
        }

        private static void secureSeed() {
            enableSecureSeed = getBoolean(ConfigCategory.MISC.key("secure-seed.enable"), enableSecureSeed,
                "This feature is based on Secure Seed mod by Earthcomputer.",
                "",
                "Terrain and biome generation remains the same, but all the ores and structures are generated with 1024-bit seed, instead of the usual 64-bit seed.",
                "This seed is almost impossible to crack, and there are no weird links between structures.");

            try {
                secureSeedHashingVersion = HashingVersion.valueOf(getString(ConfigCategory.MISC.key("secure-seed.hashing-version"), secureSeedHashingVersion.toString(),
                    "Type of hashing algorithm to use for secure seed.",
                    "Valid values:",
                    " - BLAKE2B: Cryptographically secure, well-tested, and reliable (default)",
                    " - BLAKE3: Faster than BLAKE2b with better security guarantees. Requires jdk.incubator.vector module"));
            } catch (IllegalArgumentException ignore) {
                LOGGER.warn("Invalid secure seed hashing version: {}, resetting to default (BLAKE2B)", getString(ConfigCategory.MISC.key("secure-seed.hashing-version"), secureSeedHashingVersion.toString()));
                secureSeedHashingVersion = HashingVersion.BLAKE2B;
            }
        }

        private static void lagCompensation() {
            lagCompensationEnabled = getBoolean(ConfigCategory.MISC.key("lag-compensation.enabled"), lagCompensationEnabled,
                "Gives extra ticks to eating, effects, pickup delays, fluids... for every tick that lasted more than 50 ms.",
                "Keep off: the usual jitter of a healthy server adds up to an extra tick every few seconds, so effects run out",
                "early, and an item no one may pick up (pickup delay 32767) starts counting down and can be taken 27 minutes later.");
            blockEntityAcceleration = getBoolean(ConfigCategory.MISC.key("lag-compensation.block-entity-acceleration"), blockEntityAcceleration);
            blockBreakingAcceleration = getBoolean(ConfigCategory.MISC.key("lag-compensation.block-breaking-acceleration"), blockBreakingAcceleration);
            eatingAcceleration = getBoolean(ConfigCategory.MISC.key("lag-compensation.eating-acceleration"), eatingAcceleration);
            potionEffectAcceleration = getBoolean(ConfigCategory.MISC.key("lag-compensation.potion-effect-acceleration"), potionEffectAcceleration);
            fluidAcceleration = getBoolean(ConfigCategory.MISC.key("lag-compensation.fluid-acceleration"), fluidAcceleration);
            pickupAcceleration = getBoolean(ConfigCategory.MISC.key("lag-compensation.pickup-acceleration"), pickupAcceleration);
            portalAcceleration = getBoolean(ConfigCategory.MISC.key("lag-compensation.portal-acceleration"), portalAcceleration);
            randomTickSpeedAcceleration = getBoolean(ConfigCategory.MISC.key("lag-compensation.random-tick-speed-acceleration"), randomTickSpeedAcceleration);
        }

        private static void sentrySettings() {
            sentryDsn = getString(ConfigCategory.MISC.key("sentry.dsn"), sentryDsn,
                "The DSN for Sentry, a service that provides real-time crash reporting that helps you monitor and fix crashes in real time. Leave blank to disable. Obtain link at https://sentry.io");
            logLevel = getString(ConfigCategory.MISC.key("sentry.log-level"), logLevel,
                "Logs with a level higher than or equal to this level will be recorded.");
            onlyLogThrown = getBoolean(ConfigCategory.MISC.key("sentry.only-log-thrown"), onlyLogThrown,
                "Only log Throwable exceptions to Sentry.");

            if (sentryDsn != null && !sentryDsn.isBlank())
                gg.pufferfish.pufferfish.sentry.SentryManager.init(Level.getLevel(logLevel));
        }

        private static void oldFeatures() {
            copperBulb1gt = getBoolean(ConfigCategory.MISC.key("old-features.copper-bulb-1gt"), copperBulb1gt,
                "Whether to delay the copper lamp by 1 tick when the redstone signal changes.");
            crafter1gt = getBoolean(ConfigCategory.MISC.key("old-features.crafter-1gt"), crafter1gt,
                "Whether to reduce the frequency of the crafter outputting items to 1 tick.");
        }
    }

    public static class NetworkCategory {
        private static final ConfigCategory category = ConfigCategory.NETWORK;
        // General network settings
        public static boolean optimizeNonFlushPacketSending = false;
        public static boolean lazyNettyWakeups = false;
        public static boolean disableDisconnectSpam = false;
        public static boolean dontRespondPingBeforeStart = true;
        public static boolean sendSpectatorChangePacket = true;
        public static boolean playerProfileResultCachingEnabled = false;
        public static int playerProfileResultCachingTimeout = 1440;
        public static int itemTrackingRange = -1;
        public static int loadingTimeoutSeconds = 30; // SkyHand - Time for a slow client to finish loading

        // Client-paced chunk sending
        public static boolean chunkPacingEnabled = true;
        public static int chunkPacingTargetDelayMs = 120;
        public static int chunkPacingStallTimeoutMs = 3000;
        public static int chunkPacingMinWindow = 2;
        public static int chunkPacingMaxWindow = 64;
        public static boolean chunkPacingDebug = false;

        // SkyHand start - steady connections
        public static boolean leaveOutOversizedPackets = true;
        public static boolean stallKeepAlive = true;
        public static boolean blockBreakEffectsEnabled = true;
        public static int blockBreakEffectsBurst = 24;
        public static int blockBreakEffectsPerSecond = 80;
        // SkyHand end - steady connections

        // Idle ghosts
        public static boolean idleGhostsEnabled = false;
        public static int idleGhostsIdleSeconds = 60;
        public static long idleGhostsIdleMillis = 60_000L;
        public static List<String> idleGhostsZones = new ArrayList<>();

        // Hide the equipment of invisible players
        public static boolean invisibleEquipmentEnabled = false;
        public static List<String> invisibleEquipmentSlots = new ArrayList<>(Arrays.asList("head", "chest", "legs", "feet", "mainhand", "offhand"));

        // Movement level of detail
        public static boolean movementLodEnabled = false;
        public static int movementLodDistance = 32;
        public static double movementLodDistanceSquared = 32.0D * 32.0D;
        public static int movementLodFactor = 3;

        // Chunk update level of detail
        public static boolean farChunkUpdatesEnabled = true;
        public static int farChunkUpdatesDistance = FarChunkUpdates.MIN_BLOCK_DISTANCE;
        public static double farChunkUpdatesDistanceSquared = (double) FarChunkUpdates.MIN_BLOCK_DISTANCE * FarChunkUpdates.MIN_BLOCK_DISTANCE;
        public static int farChunkUpdatesInterval = 5;
        public static int farChunkUpdatesBorderInterval = 20;
        public static int growthUpdatesInterval = 40; // SkyHand - Crop growth sent in groups

        // No chat reports
        public static boolean noChatReportsEnabled = false;
        public static boolean noChatReportsAddQueryData = true;
        public static boolean noChatReportsConvertToGameMessage = true;
        public static boolean noChatReportsDebugLog = false;
        public static boolean noChatReportsDemandOnClient = false;
        public static String noChatReportsDisconnectDemandOnClientMessage = "You do not have No Chat Reports, and this server is configured to require it on client!";

        // Protocols
        public static boolean protocolsStrictMode = false;
        public static boolean protocolsAppleSkinEnabled = false;
        public static int protocolsAppleSkinSyncTickInterval = 20;
        public static boolean protocolsJadeEnabled = false;
        public static boolean protocolsMapsXaeroMapEnabled = false;
        public static int protocolsMapsXaeroMapServerId = new Random().nextInt();
        public static boolean protocolsSyncMaticaEnabled = false;
        public static boolean protocolsSyncMaticaQuota = false;
        public static int protocolsSyncMaticaQuotaLimit = 40000000;

        // Raytrace entity culling
        @Experimental("Raytrace Entity Culling")
        public static boolean raytraceCullingEnabled = false;
        public static int raytraceCullingThreads = 0;
        public static int raytraceCullingCheckIntervalMs = 50;
        public static int raytraceCullingMaxTraceDistance = 64;
        public static double raytraceCullingForceVisibleRadius = 4.0D;
        public static long raytraceCullingVisibilityTimeoutMs = 1000L;
        public static double raytraceCullingAabbExpansion = 0.5D;
        public static boolean raytraceCullingFollowPing = true; // SkyHand - Look through walls
        public static boolean raytraceCullingThirdPerson = true; // SkyHand - Look through walls
        public static boolean raytraceCullingCullNamed = true; // SkyHand - Look through walls
        public static int raytraceCullingBoundingBoxLimit = 20;
        public static boolean raytraceCullingCullPlayers = true;
        public static boolean raytraceCullingSkipMarkerArmorStands = true;
        public static List<String> raytraceCullingSkippedEntityTypes = new ArrayList<>();

        public static void load() {
            networkSettings();
            chunkSendPacing();
            steadyConnections(); // SkyHand - steady connections
            idleGhosts();
            invisiblePlayerEquipment();
            movementLevelOfDetail();
            chunkUpdateLevelOfDetail();
            noChatReports();
            protocols();
            raytraceCulling();
        }

        private static void networkSettings() {
            optimizeNonFlushPacketSending = getBoolean(ConfigCategory.NETWORK.key("general.optimize-non-flush-packet-sending"), optimizeNonFlushPacketSending,
                "Optimizes non-flush packet sending by using Netty's lazyExecute method to avoid expensive thread wakeup calls when scheduling packet operations.",
                "",
                "NOTE: This option is NOT compatible with ProtocolLib and may cause issues with other plugins that modify packet handling!");
            lazyNettyWakeups = getBoolean(ConfigCategory.NETWORK.key("general.lazy-netty-wakeups"), lazyNettyWakeups,
                "A packet written without a flush (every packet a tick thread sends during a tick: flushing waits for the end",
                "of the tick) no longer wakes its Netty thread with a system call; the thread writes it when it wakes for anything",
                "else, at the latest for the flush at the end of the tick, which sends it as before. Unlike",
                "optimize-non-flush-packet-sending, the packet still goes through the channel's event loop, so ProtocolLib and",
                "other event loop proxies see every packet as before.");
            disableDisconnectSpam = getBoolean(ConfigCategory.NETWORK.key("general.disable-disconnect-spam"), disableDisconnectSpam,
                "Prevents players being disconnected by 'disconnect.spam' when sending too many chat packets");
            dontRespondPingBeforeStart = getBoolean(ConfigCategory.NETWORK.key("general.dont-respond-ping-before-start"), dontRespondPingBeforeStart,
                "Prevents the server from responding to pings before the server is fully booted.");
            sendSpectatorChangePacket = getBoolean(ConfigCategory.NETWORK.key("general.send-spectator-change-packet"), sendSpectatorChangePacket,
                "When disabled, tab list will not show that the player have entered the spectator mode. Otherwise, it will act as normal spectator change packet.");

            playerProfileResultCachingEnabled = getBoolean(ConfigCategory.NETWORK.key("player-profile-result-caching.enabled"), playerProfileResultCachingEnabled,
                "Enables caching of player profile results on first join.",
                "WARNING: When enabled, a cached premium profile can allow an offline (cracked) player",
                "to bypass online-mode authentication by joining with the same username after the",
                "premium player has logged in. Disable this if you run an online-mode server without",
                "a proxy or login plugin. Default: false is recommended for online-mode servers.");
            playerProfileResultCachingTimeout = getInt(ConfigCategory.NETWORK.key("player-profile-result-caching.timeout"), playerProfileResultCachingTimeout,
                "The amount of time in minutes to cache player profile results.");
            itemTrackingRange = getInt(ConfigCategory.NETWORK.key("general.item-tracking-range"), itemTrackingRange,
                "Distance in blocks up to which dropped items are sent to players. -1 keeps entities.tracking-range.misc of the Paper world config,",
                "shared with item frames, paintings and experience orbs. A client at 100 % entity distance draws items up to 16 blocks.");
            // SkyHand start - Time for a slow client to finish loading
            loadingTimeoutSeconds = Math.max(15, getInt(ConfigCategory.NETWORK.key("general.loading-timeout-seconds"), loadingTimeoutSeconds,
                "Seconds a client has to answer once everything it needs to enter was sent (registries, tags). The game says 15 and disconnects it with",
                "\"Timed out\": a slow computer needs more on its first join. Above 30, the read timeout of the server and of the proxy cuts it first."));
            // SkyHand end - Time for a slow client to finish loading
        }

        private static void chunkSendPacing() {
            chunkPacingEnabled = getBoolean(ConfigCategory.NETWORK.key("chunk-send-pacing.enabled"), chunkPacingEnabled,
                "Wraps the chunks sent to a player in vanilla chunk batches and lets the client's acknowledgements set the pace:",
                "the chunks in flight are kept to what the player's connection delivers within target-delay-ms, so a slow line",
                "no longer queues seconds of chunks in front of every other packet after a teleport. A client that never",
                "acknowledges, and any line that keeps up, gets its chunks as before (player-max-chunk-send-rate stays the limit).",
                "Takes effect at once on /divinemc reload.");
            chunkPacingTargetDelayMs = Math.max(10, getInt(ConfigCategory.NETWORK.key("chunk-send-pacing.target-delay-ms"), chunkPacingTargetDelayMs,
                "Queueing delay the chunks may add in front of the player's other packets, on top of the lowest round trip measured."));
            chunkPacingStallTimeoutMs = Math.max(500, getInt(ConfigCategory.NETWORK.key("chunk-send-pacing.stall-timeout-ms"), chunkPacingStallTimeoutMs,
                "A client that acknowledges nothing for this long while chunks are in flight gets them at the normal rate again",
                "until it has acknowledged everything (logged)."));
            chunkPacingMinWindow = Math.clamp(getInt(ConfigCategory.NETWORK.key("chunk-send-pacing.min-window"), chunkPacingMinWindow,
                "Chunks that may always be in flight, however slow the line."), 1, ChunkSendPacing.CAPACITY);
            chunkPacingMaxWindow = Math.clamp(getInt(ConfigCategory.NETWORK.key("chunk-send-pacing.max-window"), chunkPacingMaxWindow,
                "Chunks that may never be in flight at once for a paced player, however fast the line (at most 64)."), chunkPacingMinWindow, ChunkSendPacing.CAPACITY);
            chunkPacingDebug = getBoolean(ConfigCategory.NETWORK.key("chunk-send-pacing.debug"), chunkPacingDebug,
                "Logs each paced player's window, chunks in flight and round trip once per second while chunks are in flight.");
        }

        // SkyHand start - steady connections
        private static void steadyConnections() {
            leaveOutOversizedPackets = getBoolean(ConfigCategory.NETWORK.key("general.leave-out-oversized-packets"), leaveOutOversizedPackets,
                "A packet over the size a client accepts (2 MB: a chest or a shelf full of large books) is left out and logged with the",
                "player's name, instead of disconnecting them every time it is sent. Takes effect at once on /divinemc reload.");
            stallKeepAlive = getBoolean(ConfigCategory.NETWORK.key("general.stall-keep-alive"), stallKeepAlive,
                "While the server thread is stuck, the watchdog sends every player an empty message every 8 seconds, which clients ignore.",
                "Without it the client and the proxy both give up after 30 seconds, even if the server recovers right after.");
            blockBreakEffectsEnabled = getBoolean(ConfigCategory.NETWORK.key("block-break-effects.enabled"), blockBreakEffectsEnabled,
                "Caps the \"block broke\" effects (64 particles and a sound each) a player receives when a farm or an explosion breaks",
                "hundreds of blocks at once, which makes small computers stutter. The blocks and their drops are not affected.",
                "Effects nearby are kept first. Takes effect at once on /divinemc reload.");
            blockBreakEffectsBurst = Math.max(2, getInt(ConfigCategory.NETWORK.key("block-break-effects.burst"), blockBreakEffectsBurst,
                "Effects a player may receive at once."));
            blockBreakEffectsPerSecond = Math.max(1, getInt(ConfigCategory.NETWORK.key("block-break-effects.per-second"), blockBreakEffectsPerSecond,
                "Effects a player may receive per second when blocks keep breaking."));
        }
        // SkyHand end - steady connections

        private static void idleGhosts() {
            idleGhostsEnabled = getBoolean(ConfigCategory.NETWORK.key("idle-ghosts.enabled"), idleGhostsEnabled,
                "When enabled, a player standing in one of the zones below whose own input (movement keys, rotation, clicks, chat,",
                "commands, inventory) has been idle for idle-seconds is no longer sent to the other players: their client despawns",
                "him (no moves, data, equipment or effects), the sounds he makes are not sent to them, and he neither pushes nor",
                "gets pushed. He stays in the tab list. Players with the permission " + IdleGhosts.SEE_PERMISSION + " still see him.",
                "Any input or leaving the zones shows him again on the next tick; being pushed or teleported is not input.",
                "Takes effect at once on /divinemc reload.");
            idleGhostsIdleSeconds = Math.max(1, getInt(ConfigCategory.NETWORK.key("idle-ghosts.idle-seconds"), idleGhostsIdleSeconds,
                "Seconds without input before a player in a zone stops being sent to the others."));
            idleGhostsIdleMillis = idleGhostsIdleSeconds * 1000L;
            idleGhostsZones = getStringList(ConfigCategory.NETWORK.key("idle-ghosts.zones"), idleGhostsZones,
                "Zones, one per line: \"<world> <x1> <y1> <z1> <x2> <y2> <z2>\", block coordinates with both corners included",
                "(like a WorldGuard region), e.g. \"spawn -4 62 -2 2 69 2\". Nothing happens outside them.");

            final List<IdleGhosts.Zone> zones = new ArrayList<>();
            for (String line : idleGhostsZones) {
                final String[] parts = line.trim().split("\\s+");
                try {
                    if (parts.length != 7) {
                        throw new NumberFormatException();
                    }
                    zones.add(IdleGhosts.Zone.of(parts[0], Integer.parseInt(parts[1]), Integer.parseInt(parts[2]), Integer.parseInt(parts[3]),
                        Integer.parseInt(parts[4]), Integer.parseInt(parts[5]), Integer.parseInt(parts[6])));
                } catch (NumberFormatException e) {
                    LOGGER.warn("Invalid zone \"{}\" in {}: expected \"<world> <x1> <y1> <z1> <x2> <y2> <z2>\"", line, ConfigCategory.NETWORK.key("idle-ghosts.zones"));
                }
            }
            IdleGhosts.setZones(zones);
        }

        private static void invisiblePlayerEquipment() {
            invisibleEquipmentEnabled = getBoolean(ConfigCategory.NETWORK.key("invisible-player-equipment.enabled"), invisibleEquipmentEnabled,
                "When enabled, other players see the slots below of an invisible player (potion effect or plugin) as empty: they",
                "are left out of his spawn data, sent empty once when he turns invisible, not sent while he stays invisible, and",
                "his real items are sent once when he becomes visible again. Nothing is sent again periodically. His own inventory,",
                "mobs and armor stands are unchanged. Takes effect at once on /divinemc reload.");
            invisibleEquipmentSlots = getStringList(ConfigCategory.NETWORK.key("invisible-player-equipment.slots"), invisibleEquipmentSlots,
                "Slots shown empty: head, chest, legs, feet, mainhand, offhand.");
            for (String unknown : InvisibleEquipment.setSlots(invisibleEquipmentSlots)) {
                LOGGER.warn("Unknown equipment slot \"{}\" in {}", unknown, ConfigCategory.NETWORK.key("invisible-player-equipment.slots"));
            }
        }

        private static void movementLevelOfDetail() {
            movementLodEnabled = getBoolean(ConfigCategory.NETWORK.key("movement-lod.enabled"), movementLodEnabled,
                "When enabled, players farther than distance from a mob get one of its movement updates (moves, rotations, head",
                "rotation, velocity) out of factor, as one move carrying the path walked since their last one: their client follows",
                "the same path and nothing drifts. A player coming near, or a mob that stops, gets its exact position at once.",
                "Nearer players get every update as before. Players, mobs ridden by or carrying anything, mobs leashed to a player,",
                "items, experience orbs, falling blocks, TNT, projectiles, armor stands and displays are never affected.",
                "Takes effect at once on /divinemc reload.");
            movementLodDistance = Math.max(0, getInt(ConfigCategory.NETWORK.key("movement-lod.distance"), movementLodDistance,
                "Blocks from the mob beyond which a player gets fewer of its movement updates."));
            movementLodDistanceSquared = (double) movementLodDistance * movementLodDistance;
            movementLodFactor = Math.clamp(getInt(ConfigCategory.NETWORK.key("movement-lod.factor"), movementLodFactor,
                "A far player gets one movement update out of this many (1 = every update, at most 16)."), 1, 16);
        }

        private static void chunkUpdateLevelOfDetail() {
            farChunkUpdatesEnabled = getBoolean(ConfigCategory.NETWORK.key("chunk-update-lod.enabled"), farChunkUpdatesEnabled,
                "When enabled, the block and light changes of a chunk a player sees from far away, or was sent but does not draw,",
                "leave together every few ticks instead of one packet per tick (a machine running next to a farm): his client",
                "rebuilds the mesh of a section and of its neighbours for each of these packets. The first change of a calm chunk",
                "still leaves at once, a block always arrives with its latest state, and a player who comes near gets everything on",
                "the same tick. Nearer players get every change as before. Takes effect at once on /divinemc reload.");
            farChunkUpdatesDistance = Math.max(FarChunkUpdates.MIN_BLOCK_DISTANCE, getInt(ConfigCategory.NETWORK.key("chunk-update-lod.distance"), farChunkUpdatesDistance,
                "Horizontal blocks between the player and the chunk from which its block changes are grouped (at least 80: clients",
                "play the pistons up to 64 blocks away themselves and need every block change around them on time)."));
            farChunkUpdatesDistanceSquared = (double) farChunkUpdatesDistance * farChunkUpdatesDistance;
            farChunkUpdatesInterval = Math.clamp(getInt(ConfigCategory.NETWORK.key("chunk-update-lod.interval"), farChunkUpdatesInterval,
                "Ticks between two updates of a far chunk that keeps changing (1 = every tick, at most 40)."), 1, 40);
            farChunkUpdatesBorderInterval = Math.clamp(getInt(ConfigCategory.NETWORK.key("chunk-update-lod.border-interval"), farChunkUpdatesBorderInterval,
                "Same for the outermost ring of chunks each player was sent, which clients never draw: its light at any distance,",
                "its blocks beyond the distance above (1 = every tick, at most 100)."), 1, 100);
            // SkyHand start - Crop growth sent in groups
            growthUpdatesInterval = Math.clamp(getInt(ConfigCategory.NETWORK.key("growth-updates.interval"), growthUpdatesInterval,
                "Ticks the new look of a crop that grew by itself (wheat, carrots, potatoes, beetroots, nether wart, stems, berries,",
                "sugar cane) may wait for the others of its chunk, so they leave in one packet. In a field the client otherwise",
                "rebuilds the mesh of each section several times per second. Bone meal, harvest and planting still show at once, and",
                "the crop itself grows on time (1 = every tick, at most 100). Takes effect at once on /divinemc reload."), 1, 100);
            // SkyHand end - Crop growth sent in groups
        }

        private static void noChatReports() {
            noChatReportsEnabled = getBoolean(ConfigCategory.NETWORK.key("no-chat-reports.enabled"), noChatReportsEnabled,
                "Enables or disables the No Chat Reports feature");
            noChatReportsAddQueryData = getBoolean(ConfigCategory.NETWORK.key("no-chat-reports.add-query-data"), noChatReportsAddQueryData,
                "Should server include extra query data to help clients know that your server is secure");
            noChatReportsConvertToGameMessage = getBoolean(ConfigCategory.NETWORK.key("no-chat-reports.convert-to-game-message"), noChatReportsConvertToGameMessage,
                "Should the server convert all player messages to system messages");
            noChatReportsDebugLog = getBoolean(ConfigCategory.NETWORK.key("no-chat-reports.debug-log"), noChatReportsDebugLog);
            noChatReportsDemandOnClient = getBoolean(ConfigCategory.NETWORK.key("no-chat-reports.demand-on-client"), noChatReportsDemandOnClient,
                "Should the server require No Chat Reports on the client side");
            noChatReportsDisconnectDemandOnClientMessage = getString(ConfigCategory.NETWORK.key("no-chat-reports.disconnect-demand-on-client-message"), noChatReportsDisconnectDemandOnClientMessage,
                "Message to send to the client when they are disconnected for not having No Chat Reports");
        }

        private static void protocols() {
            protocolsStrictMode = getBoolean(ConfigCategory.NETWORK.key("protocols.strict-mode"), protocolsStrictMode);

            // AppleSkin
            protocolsAppleSkinEnabled = getBoolean(ConfigCategory.NETWORK.key("protocols.appleskin.appleskin-enable"), protocolsAppleSkinEnabled,
                "Enables AppleSkin protocol support");
            protocolsAppleSkinSyncTickInterval = getInt(ConfigCategory.NETWORK.key("protocols.appleskin.sync-tick-interval"), protocolsAppleSkinSyncTickInterval,
                "Sync tick interval for AppleSkin protocol");

            // Jade
            protocolsJadeEnabled = getBoolean(ConfigCategory.NETWORK.key("protocols.jade.jade-enable"), protocolsJadeEnabled,
                "Enables Jade protocol support");

            // Xaero's Map
            protocolsMapsXaeroMapEnabled = getBoolean(ConfigCategory.NETWORK.key("protocols.xaeromap.xaeromap-enable"), protocolsMapsXaeroMapEnabled,
                "Enables Xaero's Map protocol support");
            protocolsMapsXaeroMapServerId = getInt(ConfigCategory.NETWORK.key("protocols.xaeromap.xaero-map-server-id"), protocolsMapsXaeroMapServerId,
                "Server ID for Xaero's Map protocol");

            // Syncmatica
            protocolsSyncMaticaEnabled = getBoolean(ConfigCategory.NETWORK.key("protocols.syncmatica.syncmatica-enable"), protocolsSyncMaticaEnabled,
                "Enables SyncMatica protocol support");
            protocolsSyncMaticaQuota = getBoolean(ConfigCategory.NETWORK.key("protocols.syncmatica.quota"), protocolsSyncMaticaQuota,
                "Enables quota system for SyncMatica");
            protocolsSyncMaticaQuotaLimit = getInt(ConfigCategory.NETWORK.key("protocols.syncmatica.quota-limit"), protocolsSyncMaticaQuotaLimit,
                "Quota limit for SyncMatica protocol");
        }

        private static void raytraceCulling() {
            raytraceCullingEnabled = getBoolean(ConfigCategory.NETWORK.key("raytrace-entity-culling.enabled"), raytraceCullingEnabled,
                "Enables Raytrace Entity Culling, a server-side port of tr7zw's EntityCulling mod.",
                "Entities that a player provably cannot see (fully hidden behind opaque blocks)",
                "are removed from that player's entity tracker. This reduces network bandwidth,",
                "improves client FPS and blinds entity-ESP cheats (e.g. freecam/x-ray style hacks",
                "cannot see mobs, players or items through walls anymore).",
                "",
                "Visibility is checked asynchronously via raytracing; when a hidden entity comes",
                "into view it is re-tracked within one check interval plus one tracker tick.",
                // SkyHand start - Look through walls
                "Plugins can have what they draw in packets (models, texts) looked at too, with",
                "org.bxteam.divinemc.visibility.HiddenBoxes.");
                // SkyHand end - Look through walls
            raytraceCullingThreads = getInt(ConfigCategory.NETWORK.key("raytrace-entity-culling.threads"), raytraceCullingThreads,
                "The number of threads used for visibility raytracing. All players share this pool.",
                "Set to 0 to determine automatically based on CPU core count.");
            raytraceCullingCheckIntervalMs = getInt(ConfigCategory.NETWORK.key("raytrace-entity-culling.check-interval-ms"), raytraceCullingCheckIntervalMs,
                "The interval in milliseconds between visibility passes for each player.",
                "Lower values make hidden entities appear faster when they come into view,",
                "at the cost of more raytracing work.");
            raytraceCullingMaxTraceDistance = getInt(ConfigCategory.NETWORK.key("raytrace-entity-culling.max-trace-distance"), raytraceCullingMaxTraceDistance,
                "The maximum distance in blocks at which entities are raytraced, up to 256.",
                "Entities beyond this distance are always visible (never culled). The tracking range of entities only counts",
                "sideways: those far below a player are sent to him too.");
            raytraceCullingMaxTraceDistance = Math.clamp(raytraceCullingMaxTraceDistance, 16, 256);
            raytraceCullingForceVisibleRadius = getDouble(ConfigCategory.NETWORK.key("raytrace-entity-culling.force-visible-radius"), raytraceCullingForceVisibleRadius,
                "Entities within this radius of the player are always visible, no raytracing done.");
            raytraceCullingVisibilityTimeoutMs = getLong(ConfigCategory.NETWORK.key("raytrace-entity-culling.visibility-timeout-ms"), raytraceCullingVisibilityTimeoutMs,
                "Once an entity is proven visible it stays visible for at least this many",
                "milliseconds before it can be culled again. Prevents track/untrack packet",
                "flicker for entities on the edge of visibility.");
            raytraceCullingAabbExpansion = getDouble(ConfigCategory.NETWORK.key("raytrace-entity-culling.aabb-expansion"), raytraceCullingAabbExpansion,
                "How much the entity bounding box is expanded before raytracing. Larger values",
                "make entities visible slightly earlier around corners (smoother but less strict).");
            // SkyHand start - Look through walls
            raytraceCullingFollowPing = getBoolean(ConfigCategory.NETWORK.key("raytrace-entity-culling.follow-ping"), raytraceCullingFollowPing,
                "Whether a player is also looked from the places he can have reached by the time what he is shown",
                "arrives: all around him, as far as he runs (or flies, at his speed) in the time of his ping and two ticks.",
                "Without it, what is behind the corner of a wall appears after he has turned it, the later the higher his ping.");
            raytraceCullingThirdPerson = getBoolean(ConfigCategory.NETWORK.key("raytrace-entity-culling.third-person"), raytraceCullingThirdPerson,
                "Whether a player is also looked from where his camera is in third person (F5), four blocks behind",
                "him and in front of him: his game does not tell the server when it is used.");
            // SkyHand end - Look through walls
            raytraceCullingBoundingBoxLimit = getInt(ConfigCategory.NETWORK.key("raytrace-entity-culling.bounding-box-limit"), raytraceCullingBoundingBoxLimit,
                "Entities with a bounding box larger than this on any axis are never culled.");
            raytraceCullingCullPlayers = getBoolean(ConfigCategory.NETWORK.key("raytrace-entity-culling.cull-players"), raytraceCullingCullPlayers,
                "Whether player entities may be culled too. This is the main anti-ESP protection,",
                "but on PvP servers with high-ping players it can give a slight disadvantage when",
                "peeking around corners - disable it if that matters more to you.");
            // SkyHand start - Look through walls
            raytraceCullingCullNamed = getBoolean(ConfigCategory.NETWORK.key("raytrace-entity-culling.cull-named-mobs-and-items"), raytraceCullingCullNamed,
                "Whether what has a name that is always shown (stacks of mobs and of dropped items, armor stands...) may be",
                "culled too: its name no longer shows through walls. Players keep theirs. The ender dragon and the wither never are.");
            // SkyHand end - Look through walls
            raytraceCullingSkipMarkerArmorStands = getBoolean(ConfigCategory.NETWORK.key("raytrace-entity-culling.skip-marker-armor-stands"), raytraceCullingSkipMarkerArmorStands,
                "Whether invisible armor stands (often used as plugin markers/holograms) are",
                "always visible and never raytraced.");
            raytraceCullingSkippedEntityTypes = getStringList(ConfigCategory.NETWORK.key("raytrace-entity-culling.skipped-entity-types"), raytraceCullingSkippedEntityTypes,
                "Entity types that are never culled, e.g. [\"minecraft:item_frame\", \"minecraft:villager\"].",
                // SkyHand start - Look through walls
                "What is made to be seen through walls is always skipped regardless of this list: glowing entities, texts",
                "shown through blocks, players whose name is always shown. So are projectiles, fishing bobbers and lightning.",
                "A minecart or a bee behind a wall is not heard either: its sound comes from the game of the player.");
                // SkyHand end - Look through walls

            for (EntityType<?> entityType : BuiltInRegistries.ENTITY_TYPE) {
                entityType.raytraceCullingSkip = false;
            }

            final String DEFAULT_PREFIX = Identifier.DEFAULT_NAMESPACE + Identifier.NAMESPACE_SEPARATOR;
            for (String name : raytraceCullingSkippedEntityTypes) {
                String lowerName = name.toLowerCase(Locale.ROOT);
                String typeId = lowerName.startsWith(DEFAULT_PREFIX) ? lowerName : DEFAULT_PREFIX + lowerName;

                EntityType.byString(typeId).ifPresentOrElse(entityType -> entityType.raytraceCullingSkip = true, () -> LOGGER.warn("Unknown entity {}, in {}", name, ConfigCategory.NETWORK.key("raytrace-entity-culling.skipped-entity-types")));
            }
        }
    }

    public static class RegionSettingsCategory {
        private static final ConfigCategory category = ConfigCategory.REGION;
        // Region Format
        public static EnumRegionFileExtension regionFileType = EnumRegionFileExtension.MCA;
        public static int compressionLevel = 4;
        public static int threadCount = 4;
        public static Flusher<?> flusher = null;

        // Linear region file settings
        public static int linearIoFlushDelayMs = 10000;
        public static LinearImplementation linearImplementation = LinearImplementation.V2;

        // Buffered linear region file settings
        public static int checkIntervalMs = 20;
        public static int flushOfWriteTimeoutMs = 3000;

        public static void load() {
            regionFileExtension();
            linear();
            buffered();
            flusher();
        }

        private static void regionFileExtension() {
            try {
                regionFileType = EnumRegionFileExtension.fromString(getString(ConfigCategory.REGION.key("type"), regionFileType.toString(),
                    "The type of region file format to use for storing chunk data.",
                    "Valid values:",
                    " - MCA: Default Minecraft region file format",
                    " - LINEAR: Linear region file format V2",
                    " - B_LINEAR: Buffered region file format (just uses Zstd)"));
            } catch (IllegalArgumentException ignore) {
                LOGGER.warn("Invalid region file type: {}, resetting to default (MCA)", getString(ConfigCategory.REGION.key("type"), regionFileType.toString()));
                regionFileType = EnumRegionFileExtension.MCA;
            }

            threadCount = getInt(ConfigCategory.REGION.key("thread-count"), threadCount,
                "The number of threads to use for IO operations.");

            if (threadCount < 1) {
                LOGGER.warn("Invalid thread count: {}, resetting to default (4)", threadCount);
                threadCount = 4;
            }

            compressionLevel = getInt(ConfigCategory.REGION.key("compression-level"), compressionLevel,
                "The compression level to use for the either linear or buffered linear region file format.");

            if (compressionLevel > 23 || compressionLevel < 1) {
                LOGGER.warn("Invalid compression level: {}, resetting to default (4)", compressionLevel);
                compressionLevel = 4;
            }
        }

        private static void linear() {
            linearIoFlushDelayMs = getInt(ConfigCategory.REGION.key("linear.io-flush-delay-ms"), linearIoFlushDelayMs,
                "The delay in milliseconds to wait before flushing IO operations.");

            linearImplementation = LinearImplementation.valueOf(getString(ConfigCategory.REGION.key("linear.implementation"), linearImplementation.name(),
                "The implementation of the linear region file format to use.",
                "Valid values:",
                " - V1: Basic and default linear implementation",
                " - V2: Introduces a grid-based compression scheme for better data management and flexibility (default)",
                " - V3: Minor improvements over V2"));
        }

        private static void buffered() {
            checkIntervalMs = getInt(ConfigCategory.REGION.key("b-linear.check-interval-ms"), checkIntervalMs,
                "The interval in milliseconds to check for dirty region files to flush.");
            flushOfWriteTimeoutMs = getInt(ConfigCategory.REGION.key("b-linear.flush-of-write-timeout-ms"), flushOfWriteTimeoutMs,
                "The timeout in milliseconds to wait before forcing a flush of a region file that is being written to.");
        }

        private static void flusher() {
            flusher = switch (regionFileType) {
                case MCA -> null;
                case LINEAR -> new LinearRegionFileFlusher(threadCount, linearIoFlushDelayMs);
                case B_LINEAR -> new BufferedRegionFileFlusher(threadCount, checkIntervalMs, flushOfWriteTimeoutMs);
            };
        }
    }

    private static void checkExperimentalFeatures() {
        List<String> enabledExperimentalFeatures = new ArrayList<>();

        Class<?>[] innerClasses = DivineConfig.class.getDeclaredClasses();
        for (Class<?> innerClass : innerClasses) {
            if (Modifier.isStatic(innerClass.getModifiers())) {
                Field[] fields = innerClass.getDeclaredFields();
                for (Field field : fields) {
                    if (field.isAnnotationPresent(Experimental.class) &&
                        field.getType() == boolean.class &&
                        Modifier.isStatic(field.getModifiers()) &&
                        Modifier.isPublic(field.getModifiers())) {
                        try {
                            field.setAccessible(true);
                            boolean value = field.getBoolean(null);
                            if (value) {
                                Experimental annotation = field.getAnnotation(Experimental.class);
                                String featureName = annotation.value();
                                enabledExperimentalFeatures.add(featureName);
                            }
                        } catch (IllegalAccessException e) {
                            LOGGER.debug("Failed to access field {}", field.getName(), e);
                        }
                    }
                }
            }
        }

        if (!enabledExperimentalFeatures.isEmpty()) {
            LOGGER.warn("You have the following experimental features enabled: [{}]. Please proceed with caution!", String.join(", ", enabledExperimentalFeatures));
        }
    }
}
