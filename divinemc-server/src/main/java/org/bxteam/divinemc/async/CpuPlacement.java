package org.bxteam.divinemc.async;

import java.io.File;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * SkyHand - CPU placement.
 *
 * <p>Keeps the server's hot threads on the cache they need (Linux only):
 * <ul>
 *   <li><b>dedicated threads</b> (main thread, a heavy world's tick thread) each get a whole physical core
 *   (both SMT siblings): no other thread of this process is allowed on it, so the thread never shares its
 *   L1/L2 and execution units;</li>
 *   <li><b>service threads</b> (JIT compiler, old-generation GC, JVM housekeeping) are moved to
 *   {@code service-cpus}, typically the other CCD of a dual-CCD Ryzen, so they stop evicting the game
 *   threads' L3 (3D V-Cache);</li>
 *   <li>every other thread of the process stays on the process's own CPUs minus the dedicated cores.</li>
 * </ul>
 *
 * <p>Threads are found by their kernel name ({@code /proc/self/task/<tid>/comm}, the Java thread name cut
 * to 15 characters) by one daemon thread that rescans every {@code interval-ms}; a new thread inherits its
 * creator's CPUs until the next pass. Nothing is changed for the process when the feature is off, and
 * turning it off (config + {@code /divinemc reload}) puts every thread back on the process's CPUs.
 */
public final class CpuPlacement {
    private static final Logger LOGGER = LogManager.getLogger("DivineMC CPU Placement");
    private static final String WORKER_NAME = "DivineMC CPU Placement";
    private static final int COMM_LEN = 15;
    private static final int MASK_BYTES = 128; // glibc cpu_set_t: 1024 CPUs
    private static final int FULL_RENAME_CHECK_PASSES = 30;
    private static final int MIN_SHARED_CORES = 2;

    private static MethodHandle setAffinity;
    private static MethodHandle getAffinity;
    private static boolean nativeTried;

    private static BitSet processCpus; // CPUs of the process before we touched anything
    private static volatile Settings settings;
    private static Thread worker;

    private record Settings(List<String> dedicatedComms, BitSet serviceCpus, List<String> servicePrefixes, int intervalMs) {}

    private enum Kind { DEDICATED, SERVICE, GENERAL }

    private CpuPlacement() {}

    public static synchronized void configure(boolean enabled, List<String> dedicatedThreads, String serviceCpus,
                                              List<String> serviceThreads, int intervalMs) {
        if (!enabled) {
            if (settings != null) {
                settings = null;
                LOGGER.info("CPU placement turned off: every thread goes back to CPUs {}", format(processCpus));
                if (worker != null) worker.interrupt();
            }
            return;
        }
        if (!System.getProperty("os.name", "").toLowerCase().contains("linux")) {
            LOGGER.warn("CPU placement needs Linux, left off");
            return;
        }
        if (!loadNative()) return;
        if (processCpus == null) {
            processCpus = currentThreadCpus();
            if (processCpus == null || processCpus.isEmpty()) {
                LOGGER.warn("CPU placement: could not read the process CPUs, left off");
                processCpus = null;
                return;
            }
        }

        List<String> dedicated = new ArrayList<>();
        for (String name : dedicatedThreads) {
            if (name == null || name.isBlank()) continue;
            String comm = comm(name.strip());
            if (!dedicated.contains(comm)) dedicated.add(comm);
        }
        BitSet service = parseCpuList(serviceCpus == null ? "" : serviceCpus.strip());
        List<String> prefixes = new ArrayList<>();
        for (String p : serviceThreads) if (p != null && !p.isBlank()) prefixes.add(comm(p.strip()));
        if (service.isEmpty()) prefixes.clear();

        settings = new Settings(List.copyOf(dedicated), service, List.copyOf(prefixes), Math.max(100, intervalMs));
        LOGGER.info("CPU placement on: process CPUs {}, dedicated cores for {}, service CPUs {} for threads {}",
            format(processCpus), dedicated, service.isEmpty() ? "none" : format(service), prefixes);

        if (worker == null || !worker.isAlive()) {
            worker = new Thread(CpuPlacement::run, WORKER_NAME);
            worker.setDaemon(true);
            worker.setPriority(Thread.MIN_PRIORITY);
            worker.start();
        } else {
            worker.interrupt(); // pick the new settings up now
        }
    }

    // ---------------------------------------------------------------- worker

    private static void run() {
        final Map<Integer, Kind> kinds = new HashMap<>();
        final Map<Integer, String> comms = new HashMap<>();
        final Map<Integer, Integer> appliedGeneration = new HashMap<>();
        final Map<Integer, BitSet> dedicatedCoreOf = new LinkedHashMap<>(); // tid -> CPUs of its core
        List<BitSet> freeCores = new ArrayList<>();
        Settings current = null;
        int maxDedicated = 0;
        int generation = 0;
        int pass = 0;

        while (true) {
            Settings wanted = settings;
            if (wanted == null) {
                // Off: give every live thread back to the process CPUs (new ones included), then stop.
                String[] list = new File("/proc/self/task").list();
                if (list != null) {
                    for (String s : list) {
                        try {
                            apply(Integer.parseInt(s), processCpus);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
                kinds.clear();
                comms.clear();
                appliedGeneration.clear();
                dedicatedCoreOf.clear();
                current = null;
                synchronized (CpuPlacement.class) {
                    if (settings == null) {
                        worker = null;
                        return;
                    }
                }
                continue;
            }
            if (wanted != current) {
                current = wanted;
                generation++;
                kinds.clear();
                comms.clear();
                appliedGeneration.clear();
                dedicatedCoreOf.clear();
                BitSet candidates = (BitSet) processCpus.clone();
                candidates.andNot(current.serviceCpus()); // a dedicated core never shares with the service threads
                freeCores = cores(candidates);
                maxDedicated = Math.max(0, freeCores.size() - MIN_SHARED_CORES);
                if (current.dedicatedComms().size() > maxDedicated) {
                    LOGGER.warn("CPU placement: {} dedicated threads asked, only {} cores can be given away", current.dedicatedComms().size(), maxDedicated);
                }
            }

            try {
                String[] list = new File("/proc/self/task").list();
                if (list != null) {
                    Set<Integer> alive = new HashSet<>(list.length * 2);
                    boolean recheckNames = ++pass % FULL_RENAME_CHECK_PASSES == 0;
                    for (String s : list) {
                        int tid;
                        try {
                            tid = Integer.parseInt(s);
                        } catch (NumberFormatException e) {
                            continue;
                        }
                        alive.add(tid);
                        if (!recheckNames && comms.containsKey(tid)) continue;
                        String comm = readComm(tid);
                        if (comm == null) continue;
                        String old = comms.put(tid, comm);
                        if (comm.equals(old)) continue;
                        Kind kind = classify(comm, current);
                        Kind previous = kinds.put(tid, kind);
                        if (previous == Kind.DEDICATED && kind != Kind.DEDICATED) {
                            generation += releaseCore(tid, dedicatedCoreOf, freeCores) ? 1 : 0;
                        }
                        appliedGeneration.remove(tid);
                    }

                    // Forget dead threads, free their cores.
                    for (Iterator<Integer> it = kinds.keySet().iterator(); it.hasNext(); ) {
                        Integer tid = it.next();
                        if (alive.contains(tid)) continue;
                        it.remove();
                        comms.remove(tid);
                        appliedGeneration.remove(tid);
                        if (releaseCore(tid, dedicatedCoreOf, freeCores)) generation++;
                    }

                    // One core per dedicated name; when several threads carry the name, the busiest one owns it.
                    Map<String, Integer> owners = new HashMap<>();
                    Map<String, Long> ownerTime = new HashMap<>();
                    Map<String, Integer> candidates = new HashMap<>();
                    for (Map.Entry<Integer, Kind> e : kinds.entrySet()) {
                        if (e.getValue() == Kind.DEDICATED) candidates.merge(comms.get(e.getKey()), 1, Integer::sum);
                    }
                    for (Map.Entry<Integer, Kind> e : kinds.entrySet()) {
                        if (e.getValue() != Kind.DEDICATED) continue;
                        String comm = comms.get(e.getKey());
                        long time = candidates.get(comm) > 1 ? cpuTime(e.getKey()) : 0L;
                        Long bestTime = ownerTime.get(comm);
                        if (bestTime == null || time > bestTime) {
                            owners.put(comm, e.getKey());
                            ownerTime.put(comm, time);
                        }
                    }
                    // Keep the current holder unless another thread of that name is clearly busier (no flapping).
                    for (Integer holder : dedicatedCoreOf.keySet()) {
                        String comm = comms.get(holder);
                        Integer best = comm == null ? null : owners.get(comm);
                        if (best == null || best.equals(holder) || kinds.get(holder) != Kind.DEDICATED) continue;
                        if (cpuTime(holder) * 2 + 100 >= ownerTime.get(comm)) owners.put(comm, holder);
                    }
                    for (Integer tid : new ArrayList<>(dedicatedCoreOf.keySet())) {
                        if (!owners.containsValue(tid) && releaseCore(tid, dedicatedCoreOf, freeCores)) generation++;
                    }
                    for (String comm : current.dedicatedComms()) {
                        Integer tid = owners.get(comm);
                        if (tid == null || dedicatedCoreOf.containsKey(tid)) continue;
                        if (dedicatedCoreOf.size() >= maxDedicated || freeCores.isEmpty()) continue;
                        BitSet core = freeCores.remove(0);
                        dedicatedCoreOf.put(tid, core);
                        generation++;
                        LOGGER.info("CPU placement: '{}' (tid {}) has CPUs {} to itself", comm, tid, format(core));
                    }

                    BitSet general = (BitSet) processCpus.clone();
                    for (BitSet core : dedicatedCoreOf.values()) general.andNot(core);
                    BitSet withoutService = (BitSet) general.clone();
                    withoutService.andNot(current.serviceCpus());
                    if (!withoutService.isEmpty()) general = withoutService;

                    for (Map.Entry<Integer, Kind> e : kinds.entrySet()) {
                        Integer tid = e.getKey();
                        Integer done = appliedGeneration.get(tid);
                        if (done != null && done == generation) continue;
                        BitSet mask = switch (e.getValue()) {
                            case DEDICATED -> dedicatedCoreOf.getOrDefault(tid, general);
                            case SERVICE -> current.serviceCpus();
                            case GENERAL -> general;
                        };
                        apply(tid, mask);
                        appliedGeneration.put(tid, generation);
                    }
                }
            } catch (Throwable t) {
                LOGGER.error("CPU placement pass failed", t);
            }

            try {
                Thread.sleep(current.intervalMs());
            } catch (InterruptedException ignored) {
                // new settings or turned off
            }
        }
    }

    private static Kind classify(String comm, Settings s) {
        if (s.dedicatedComms().contains(comm)) return Kind.DEDICATED;
        if (!s.serviceCpus().isEmpty()) {
            if (comm.equals(comm(WORKER_NAME))) return Kind.SERVICE;
            for (String prefix : s.servicePrefixes()) if (comm.startsWith(prefix)) return Kind.SERVICE;
        }
        return Kind.GENERAL;
    }

    private static boolean releaseCore(Integer tid, Map<Integer, BitSet> dedicatedCoreOf, List<BitSet> freeCores) {
        BitSet core = dedicatedCoreOf.remove(tid);
        if (core == null) return false;
        freeCores.add(core);
        freeCores.sort((a, b) -> Integer.compare(b.nextSetBit(0), a.nextSetBit(0)));
        LOGGER.info("CPU placement: CPUs {} shared again (tid {} gone or renamed)", format(core), tid);
        return true;
    }

    /** Physical cores fully inside {@code cpus}, highest first (CPU 0 keeps the kernel's housekeeping). */
    private static List<BitSet> cores(BitSet cpus) {
        Map<String, BitSet> byCore = new LinkedHashMap<>();
        for (int cpu = cpus.nextSetBit(0); cpu >= 0; cpu = cpus.nextSetBit(cpu + 1)) {
            BitSet siblings;
            try {
                siblings = parseCpuList(Files.readString(Path.of("/sys/devices/system/cpu/cpu" + cpu + "/topology/thread_siblings_list")).strip());
            } catch (IOException e) {
                siblings = new BitSet();
                siblings.set(cpu);
            }
            BitSet outside = (BitSet) siblings.clone();
            outside.andNot(cpus);
            if (!outside.isEmpty()) continue; // half of this core is not ours
            byCore.putIfAbsent(siblings.toString(), siblings);
        }
        List<BitSet> list = new ArrayList<>(byCore.values());
        list.sort((a, b) -> Integer.compare(b.nextSetBit(0), a.nextSetBit(0)));
        return list;
    }

    // ---------------------------------------------------------------- native

    private static boolean loadNative() {
        if (nativeTried) return setAffinity != null;
        nativeTried = true;
        try {
            Linker linker = Linker.nativeLinker();
            FunctionDescriptor fd = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS);
            setAffinity = linker.downcallHandle(linker.defaultLookup().find("sched_setaffinity").orElseThrow(), fd);
            getAffinity = linker.downcallHandle(linker.defaultLookup().find("sched_getaffinity").orElseThrow(), fd);
            return true;
        } catch (Throwable t) {
            LOGGER.warn("CPU placement: native affinity calls unavailable, left off ({})", t.toString());
            setAffinity = null;
            getAffinity = null;
            return false;
        }
    }

    private static BitSet currentThreadCpus() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment mask = arena.allocate(MASK_BYTES);
            int rc = (int) getAffinity.invokeExact(0, (long) MASK_BYTES, mask);
            if (rc != 0) return null;
            long[] words = new long[MASK_BYTES / 8];
            for (int i = 0; i < words.length; i++) words[i] = mask.getAtIndex(ValueLayout.JAVA_LONG, i);
            return BitSet.valueOf(words);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void apply(int tid, BitSet cpus) {
        if (cpus == null || cpus.isEmpty()) return;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment mask = arena.allocate(MASK_BYTES);
            long[] words = cpus.toLongArray();
            for (int i = 0; i < words.length && i < MASK_BYTES / 8; i++) mask.setAtIndex(ValueLayout.JAVA_LONG, i, words[i]);
            int rc = (int) setAffinity.invokeExact(tid, (long) MASK_BYTES, mask);
            if (rc != 0 && new File("/proc/self/task/" + tid).exists()) {
                LOGGER.warn("CPU placement: could not move tid {} to CPUs {}", tid, format(cpus));
            }
        } catch (Throwable t) {
            LOGGER.warn("CPU placement: could not move tid {} ({})", tid, t.toString());
        }
    }

    // ---------------------------------------------------------------- helpers

    private static String readComm(int tid) {
        try {
            return Files.readString(Path.of("/proc/self/task/" + tid + "/comm")).strip();
        } catch (IOException e) {
            return null; // thread just exited
        }
    }

    /** utime + stime of a thread of this process, in clock ticks (0 if it is gone). */
    private static long cpuTime(int tid) {
        try {
            String stat = Files.readString(Path.of("/proc/self/task/" + tid + "/stat"));
            String[] f = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
            return Long.parseLong(f[11]) + Long.parseLong(f[12]); // fields 14 and 15 of stat
        } catch (IOException | RuntimeException e) {
            return 0L;
        }
    }

    private static String comm(String javaName) {
        return javaName.length() <= COMM_LEN ? javaName : javaName.substring(0, COMM_LEN);
    }

    /** Parses a kernel CPU list such as {@code 8-15,24-31}. */
    static BitSet parseCpuList(String list) {
        BitSet set = new BitSet();
        if (list.isEmpty()) return set;
        for (String part : list.split(",")) {
            part = part.strip();
            if (part.isEmpty()) continue;
            int dash = part.indexOf('-');
            try {
                if (dash < 0) {
                    set.set(Integer.parseInt(part));
                } else {
                    set.set(Integer.parseInt(part.substring(0, dash).strip()), Integer.parseInt(part.substring(dash + 1).strip()) + 1);
                }
            } catch (NumberFormatException | IndexOutOfBoundsException e) {
                LOGGER.warn("CPU placement: ignored '{}' in CPU list '{}'", part, list);
            }
        }
        return set;
    }

    private static String format(BitSet cpus) {
        if (cpus == null) return "?";
        StringBuilder sb = new StringBuilder();
        for (int start = cpus.nextSetBit(0); start >= 0; ) {
            int end = cpus.nextClearBit(start) - 1;
            if (!sb.isEmpty()) sb.append(',');
            sb.append(start);
            if (end > start) sb.append('-').append(end);
            start = cpus.nextSetBit(end + 1);
        }
        return sb.toString();
    }
}
