package dev.jeka.mcp.jvm;

import com.sun.management.OperatingSystemMXBean;
import com.sun.management.ThreadMXBean;

import javax.management.JMException;
import javax.management.ObjectName;
import java.io.IOException;
import java.lang.management.ClassLoadingMXBean;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.lang.management.RuntimeMXBean;
import java.lang.management.ThreadInfo;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Reads the state of a running JVM and reports it as a short text, made to be read by a language model.
 */
final class JvmInspector {

    private static final int HOT_THREAD_FRAMES = 15;

    private static final Pattern SECRET_OPTION = Pattern.compile(
            "(?i)(-D[^=]*(?:passw|pwd|secret|token|credential|key)[^=]*=).*");

    private JvmInspector() {
    }

    static String list() {
        List<JvmConnection.Jvm> jvms = JvmConnection.list();
        if (jvms.isEmpty()) {
            return "No other JVM is running under this user.";
        }
        return jvms.stream()
                .map(jvm -> "pid " + jvm.pid() + ": " + jvm.mainClass())
                .collect(Collectors.joining("\n"));
    }

    /** General health: version, uptime, CPU, heap, GC, threads. */
    static String overview(long pid) throws IOException {
        try (JvmConnection jvm = JvmConnection.open(pid)) {
            RuntimeMXBean runtime = jvm.bean(RuntimeMXBean.class);
            ThreadMXBean threads = jvm.bean(ThreadMXBean.class);
            OperatingSystemMXBean os = jvm.bean(OperatingSystemMXBean.class);
            long uptime = runtime.getUptime();
            List<String> lines = new ArrayList<>();
            lines.add("JVM: " + runtime.getVmName() + " " + runtime.getVmVersion() + " (" + runtime.getVmVendor() + ")");
            lines.add("Uptime: " + duration(uptime));
            lines.add("CPU: " + format("%.2f", os.getProcessCpuTime() / 1e6 / Math.max(uptime, 1))
                    + " cores used on average since start, of " + os.getAvailableProcessors() + " available");
            lines.add("Heap: " + usage(jvm.bean(MemoryMXBean.class).getHeapMemoryUsage()));
            lines.addAll(gcLines(jvm, uptime));
            lines.add("Threads: " + threads.getThreadCount() + " live, peak " + threads.getPeakThreadCount()
                    + ", " + threads.getDaemonThreadCount() + " daemon");
            lines.add("Deadlock: " + (deadlockedIds(threads).length == 0 ? "none" : "YES, see jvm_threads"));
            lines.add("Classes loaded: " + jvm.bean(ClassLoadingMXBean.class).getLoadedClassCount());
            lines.add("JVM options: " + runtime.getInputArguments().stream()
                    .map(JvmInspector::maskSecret)
                    .collect(Collectors.joining(" ")));
            return String.join("\n", lines);
        }
    }

    /** The threads using the most CPU over a sampling period, with their stack trace. */
    static String hotThreads(long pid, int sampleMillis, int top) throws IOException, InterruptedException {
        try (JvmConnection jvm = JvmConnection.open(pid)) {
            ThreadMXBean threads = jvm.bean(ThreadMXBean.class);
            Map<Long, Long> before = cpuTimes(threads);
            long start = System.nanoTime();
            Thread.sleep(sampleMillis);
            Map<Long, Long> after = cpuTimes(threads);
            long elapsed = System.nanoTime() - start;

            Map<Long, Long> used = new HashMap<>();
            after.forEach((id, time) -> used.put(id, time - before.getOrDefault(id, 0L)));
            long[] ids = used.keySet().stream().mapToLong(Long::longValue).toArray();
            List<ThreadInfo> hottest = infos(threads, ids, HOT_THREAD_FRAMES).stream()
                    .filter(info -> used.get(info.getThreadId()) > elapsed / 1000)  // 0.1% of a core
                    .sorted(Comparator.comparingLong((ThreadInfo info) -> used.get(info.getThreadId())).reversed())
                    .limit(top)
                    .toList();
            if (hottest.isEmpty()) {
                return "No Java thread used CPU during " + sampleMillis + " ms: the application is idle or waiting.";
            }
            return hottest.stream()
                    .map(info -> format("%.1f%% of a core: ", 100.0 * used.get(info.getThreadId()) / elapsed)
                            + header(info) + stack(info))
                    .collect(Collectors.joining("\n\n", "CPU used during " + sampleMillis + " ms\n\n", ""));
        }
    }

    /** The deadlocks, then the threads grouped by state and stack trace, the largest groups first. */
    static String threads(long pid, String nameFilter, int maxFrames) throws IOException {
        try (JvmConnection jvm = JvmConnection.open(pid)) {
            ThreadMXBean threads = jvm.bean(ThreadMXBean.class);
            StringBuilder result = new StringBuilder();
            long[] deadlocked = deadlockedIds(threads);
            if (deadlocked.length > 0) {
                result.append("DEADLOCK between ").append(deadlocked.length).append(" threads\n\n");
                infos(threads, deadlocked, maxFrames)
                        .forEach(info -> result.append(header(info)).append(stack(info)).append("\n\n"));
            }

            Map<String, List<ThreadInfo>> groups = new LinkedHashMap<>();
            String filter = nameFilter.toLowerCase(Locale.ROOT);
            List<ThreadInfo> all = infos(threads, threads.getAllThreadIds(), maxFrames).stream()
                    .filter(info -> info.getThreadName().toLowerCase(Locale.ROOT).contains(filter))
                    .toList();
            all.forEach(info -> groups.computeIfAbsent(info.getThreadState() + stack(info), k -> new ArrayList<>())
                    .add(info));
            result.append(all.size()).append(" threads, grouped by identical state and stack trace");
            groups.entrySet().stream()
                    .sorted(Comparator.comparingInt(e -> -e.getValue().size()))
                    .forEach(e -> result.append("\n\n").append(e.getValue().size()).append(" x [")
                            .append(names(e.getValue())).append("] ").append(e.getKey()));
            return result.toString();
        }
    }

    /** The memory pools, the GC activity, and the classes taking the most heap. */
    static String memory(long pid, int top) throws IOException, JMException {
        try (JvmConnection jvm = JvmConnection.open(pid)) {
            List<String> lines = new ArrayList<>();
            lines.add("Heap: " + usage(jvm.bean(MemoryMXBean.class).getHeapMemoryUsage()));
            lines.addAll(gcLines(jvm, jvm.bean(RuntimeMXBean.class).getUptime()));
            lines.add("");
            lines.add("Memory pools");
            for (MemoryPoolMXBean pool : jvm.beans(MemoryPoolMXBean.class)) {
                MemoryUsage afterGc = pool.getCollectionUsage();
                lines.add("- " + pool.getName() + ": " + usage(pool.getUsage())
                        + (afterGc == null ? "" : ", " + bytes(afterGc.getUsed()) + " after its last collection"));
            }
            lines.add("");
            lines.add("Classes taking the most heap, unreachable objects included");
            lines.add(histogram(jvm, top));
            return String.join("\n", lines);
        }
    }

    static String maskSecret(String jvmOption) {
        return SECRET_OPTION.matcher(jvmOption).replaceFirst("$1***");
    }

    // '-all' counts the unreachable objects too: without it, the JVM runs a full GC first
    private static String histogram(JvmConnection jvm, int top) throws IOException, JMException {
        String histogram = (String) jvm.server().invoke(
                new ObjectName("com.sun.management:type=DiagnosticCommand"), "gcClassHistogram",
                new Object[] {new String[] {"-all"}}, new String[] {String[].class.getName()});
        List<String> lines = histogram.lines().filter(line -> !line.isBlank()).toList();
        int headerSize = 2;
        List<String> result = new ArrayList<>(lines.subList(0, Math.min(headerSize + top, lines.size())));
        if (lines.size() > result.size()) {
            result.add(lines.get(lines.size() - 1));  // the total
        }
        return String.join("\n", result);
    }

    private static List<String> gcLines(JvmConnection jvm, long uptime) throws IOException {
        List<String> lines = new ArrayList<>();
        for (GarbageCollectorMXBean gc : jvm.beans(GarbageCollectorMXBean.class)) {
            lines.add("GC " + gc.getName() + ": " + gc.getCollectionCount() + " collections, "
                    + gc.getCollectionTime() + " ms in total, "
                    + format("%.2f%%", 100.0 * gc.getCollectionTime() / Math.max(uptime, 1)) + " of the uptime");
        }
        return lines;
    }

    private static Map<Long, Long> cpuTimes(ThreadMXBean threads) {
        long[] ids = threads.getAllThreadIds();
        long[] times = threads.getThreadCpuTime(ids);
        Map<Long, Long> result = new HashMap<>();
        for (int i = 0; i < ids.length; i++) {
            if (times[i] >= 0) {  // -1 for a thread that ended
                result.put(ids[i], times[i]);
            }
        }
        return result;
    }

    private static long[] deadlockedIds(ThreadMXBean threads) {
        long[] ids = threads.findDeadlockedThreads();
        return ids == null ? new long[0] : ids;
    }

    // Without the threads that ended, nor those serving this inspection
    private static List<ThreadInfo> infos(ThreadMXBean threads, long[] ids, int maxFrames) {
        return Arrays.stream(threads.getThreadInfo(ids, maxFrames))
                .filter(info -> info != null
                        && !info.getThreadName().startsWith("RMI ")
                        && !info.getThreadName().startsWith("JMX "))
                .toList();
    }

    private static String header(ThreadInfo info) {
        return "\"" + info.getThreadName() + "\" id=" + info.getThreadId() + " " + info.getThreadState();
    }

    private static String stack(ThreadInfo info) {
        StringBuilder result = new StringBuilder();
        if (info.getLockName() != null) {
            result.append("\n    waiting on ").append(info.getLockName());
            if (info.getLockOwnerName() != null) {
                result.append(" held by \"").append(info.getLockOwnerName()).append('"');
            }
        }
        for (StackTraceElement frame : info.getStackTrace()) {
            result.append("\n    at ").append(frame);
        }
        return result.toString();
    }

    private static String names(List<ThreadInfo> infos) {
        int max = 5;
        String names = infos.stream().limit(max).map(ThreadInfo::getThreadName).collect(Collectors.joining(", "));
        return infos.size() > max ? names + ", ..." : names;
    }

    private static String usage(MemoryUsage usage) {
        String result = bytes(usage.getUsed()) + " used, " + bytes(usage.getCommitted()) + " committed";
        return usage.getMax() < 0 ? result : result + ", " + bytes(usage.getMax()) + " max ("
                + format("%.0f%%", 100.0 * usage.getUsed() / Math.max(usage.getMax(), 1)) + " used)";
    }

    private static String bytes(long bytes) {
        return format("%.1f MB", bytes / 1024.0 / 1024.0);
    }

    private static String duration(long millis) {
        Duration duration = Duration.ofMillis(millis);
        return duration.toDays() + "d " + duration.toHoursPart() + "h " + duration.toMinutesPart() + "m "
                + duration.toSecondsPart() + "s";
    }

    private static String format(String format, Object... args) {
        return String.format(Locale.ROOT, format, args);
    }

}
