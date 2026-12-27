package dev.jeka.mcp.jvm;

import com.sun.management.HotSpotDiagnosticMXBean;
import org.netbeans.lib.profiler.heap.ArrayItemValue;
import org.netbeans.lib.profiler.heap.FieldValue;
import org.netbeans.lib.profiler.heap.GCRoot;
import org.netbeans.lib.profiler.heap.Heap;
import org.netbeans.lib.profiler.heap.HeapFactory;
import org.netbeans.lib.profiler.heap.Instance;
import org.netbeans.lib.profiler.heap.JavaFrameGCRoot;

import java.io.IOException;
import java.lang.management.MemoryMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Tells which objects keep the memory of a JVM, and what keeps them alive: the question a class histogram leaves open.
 * It reads a heap dump, deleted once read, as it holds all the data of the application.
 */
final class HeapAnalyzer {

    private static final int CANDIDATES = 200;

    private static final int MAX_PATH = 12;

    // An object is skipped for the one it holds when this one takes most of its memory: a class loader for
    // the static collection of one of its classes, a map for its table
    private static final double SAME_MEMORY = 0.8;

    private static final double MIN_SHARE = 0.01;

    private final Heap heap;

    private HeapAnalyzer(Heap heap) {
        this.heap = heap;
    }

    static String retainers(long pid, int top, int maxHeapMb) throws IOException {
        Path dir = Files.createTempDirectory("mcp-server-jvm-");  // readable by its owner only
        try {
            Path dump = dir.resolve("heap.hprof");
            try (JvmConnection jvm = JvmConnection.open(pid)) {
                long used = jvm.bean(MemoryMXBean.class).getHeapMemoryUsage().getUsed();
                if (used > maxHeapMb * 1024L * 1024L) {
                    throw new IOException("The heap uses " + JvmInspector.bytes(used) + ", over the limit of " + maxHeapMb
                            + " MB: dumping it would pause the application. Ask the user before raising maxHeapMb.");
                }
                if (Files.getFileStore(dir).getUsableSpace() < 2 * used) {
                    throw new IOException("Not enough disk space in " + dir.getParent() + " to dump a heap of "
                            + JvmInspector.bytes(used) + ".");
                }
                jvm.bean(HotSpotDiagnosticMXBean.class).dumpHeap(dump.toString(), true);
            }
            return new HeapAnalyzer(HeapFactory.createHeap(dump.toFile())).report(top);
        } finally {
            delete(dir);
        }
    }

    private String report(int top) {
        long total = heap.getSummary().getTotalLiveBytes();
        List<Instance> accumulators = accumulators().stream()
                .filter(instance -> instance.getRetainedSize() >= MIN_SHARE * total)
                .toList();
        if (accumulators.isEmpty()) {
            return "No object retains 1% or more of the " + JvmInspector.bytes(total)
                    + " reachable: the memory is spread over many small objects.";
        }
        StringBuilder result = new StringBuilder("Objects retaining the most memory, of ")
                .append(JvmInspector.bytes(total)).append(" reachable. Each would free its memory if nothing held it.");
        accumulators.stream().limit(top).forEach(instance -> result.append("\n\n")
                .append(JvmInspector.bytes(instance.getRetainedSize()))
                .append(JvmInspector.format(" (%.0f%%): ", 100.0 * instance.getRetainedSize() / Math.max(total, 1)))
                .append(describe(instance))
                .append(path(instance)));
        return result.toString();
    }

    /** The objects where the memory accumulates, without those that hold, or are held by, one already in the list. */
    private List<Instance> accumulators() {
        @SuppressWarnings("unchecked")
        List<Instance> biggest = heap.getBiggestObjectsByRetainedSize(CANDIDATES);
        Map<Long, Instance> candidates = new HashMap<>();
        biggest.forEach(instance -> candidates.put(instance.getInstanceId(), instance));

        Set<Long> skipped = new HashSet<>();
        for (Instance instance : biggest) {
            for (Instance holder : holders(instance)) {
                if (candidates.containsKey(holder.getInstanceId())
                        && instance.getRetainedSize() <= holder.getRetainedSize()
                        && instance.getRetainedSize() >= SAME_MEMORY * holder.getRetainedSize()) {
                    skipped.add(holder.getInstanceId());
                }
            }
        }
        List<Instance> result = new ArrayList<>();
        Set<Long> kept = new HashSet<>();
        for (Instance instance : biggest) {
            if (!skipped.contains(instance.getInstanceId())
                    && holders(instance).stream().noneMatch(holder -> kept.contains(holder.getInstanceId()))) {
                result.add(instance);
                kept.add(instance.getInstanceId());
            }
        }
        return result;
    }

    /** The objects on the shortest path to a GC root, the closest first. */
    private static List<Instance> holders(Instance instance) {
        List<Instance> result = new ArrayList<>();
        Instance current = instance;
        while (!current.isGCRoot()) {
            Instance holder = current.getNearestGCRootPointer();
            if (holder == null || holder.equals(current)) {
                break;
            }
            result.add(holder);
            current = holder;
        }
        return result;
    }

    private String path(Instance instance) {
        StringBuilder result = new StringBuilder();
        Instance held = instance;
        int length = 0;
        for (Instance holder : holders(instance)) {
            if (++length > MAX_PATH) {
                return result.append("\n    ...").toString();
            }
            FieldValue staticField = staticField(held);
            if (staticField != null) {
                return result.append("\n    held by the static field ").append(name(staticField)).toString();
            }
            result.append("\n    held by ").append(link(holder, held));
            held = holder;
        }
        FieldValue staticField = staticField(held);
        return result.append("\n    held by ")
                .append(staticField != null ? "the static field " + name(staticField) : root(held)).toString();
    }

    private static FieldValue staticField(Instance held) {
        for (Object reference : held.getReferences()) {
            if (reference instanceof FieldValue value && value.getField().isStatic()) {
                return value;
            }
        }
        return null;
    }

    private static String link(Instance holder, Instance held) {
        for (Object reference : held.getReferences()) {
            if (reference instanceof FieldValue value && holder.equals(value.getDefiningInstance())) {
                return "the field " + name(value);
            }
            if (reference instanceof ArrayItemValue item && holder.equals(item.getDefiningInstance())) {
                return "an item of " + describe(holder);
            }
        }
        return describe(holder);
    }

    private String root(Instance instance) {
        GCRoot root = heap.getGCRoot(instance);
        if (root instanceof JavaFrameGCRoot frame && frame.getThreadGCRoot() != null) {
            StackTraceElement[] stack = frame.getThreadGCRoot().getStackTrace();
            int number = frame.getFrameNumber();
            if (stack != null && number >= 0 && number < stack.length) {
                return "a local variable of a running method: " + stack[number];
            }
        }
        return root == null ? "an unknown root" : "the JVM (" + root.getKind() + ")";
    }

    private static String name(FieldValue value) {
        return value.getField().getDeclaringClass().getName() + "." + value.getField().getName();
    }

    private static String describe(Instance instance) {
        return instance.getJavaClass().getName();
    }

    // Windows can't delete a file mapped in memory, as the library maps the dump and its index: it is unmapped when the
    // garbage collector finds that nothing uses it any more
    private static void delete(Path dir) throws IOException {
        IOException failure = null;
        for (int attempt = 0; attempt < 20; attempt++) {
            try (Stream<Path> files = Files.walk(dir)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(file);
                }
                return;
            } catch (IOException e) {
                failure = e;
                System.gc();
                try {
                    Thread.sleep(100);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        throw new IOException("Cannot delete " + dir + ". Delete it yourself: it holds a heap dump.", failure);
    }

}
