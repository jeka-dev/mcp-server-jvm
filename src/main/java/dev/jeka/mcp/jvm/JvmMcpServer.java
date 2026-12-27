package dev.jeka.mcp.jvm;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.modelcontextprotocol.spec.McpSchema.ToolAnnotations;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP server, on stdin and stdout, giving an AI assistant a read-only view of the JVMs running on this machine.
 */
public final class JvmMcpServer {

    private static final Map<String, Object> PID = integer("Process id of the JVM, from list_jvms", 1, Integer.MAX_VALUE);

    private JvmMcpServer() {
    }

    public static void main(String[] args) {
        McpServer.sync(new StdioServerTransportProvider(McpJsonDefaults.getMapper()))
                .serverInfo("jvm-inspector", "1.0.0")
                .instructions("""
                        Inspects the JVMs running on the user's machine. Start with list_jvms to find the process id. \
                        For a slow application, call jvm_overview, then jvm_hot_threads if it uses CPU, jvm_threads if \
                        it waits or hangs, or jvm_memory if the heap is full or the GC is busy, \
                        then jvm_heap_retainers to find what keeps the memory.""")
                .toolCall(tool("list_jvms", "Lists the running JVMs: process id and main class or JAR.", Map.of()),
                        (exchange, request) -> call(JvmInspector::list))
                .toolCall(tool("jvm_overview",
                        "Health of a JVM: version, uptime, CPU, heap, GC, threads, deadlock, JVM options.",
                        Map.of("pid", PID)),
                        (exchange, request) -> call(() -> JvmInspector.overview(pid(request))))
                .toolCall(tool("jvm_hot_threads",
                        "The threads using the most CPU during a sampling period, with their stack trace. "
                                + "Tells which code makes an application burn CPU.",
                        Map.of("pid", PID,
                                "sampleMillis", integer("Sampling period in ms, 1000 by default", 100, 10_000),
                                "top", integer("Number of threads, 5 by default", 1, 50))),
                        (exchange, request) -> call(() -> JvmInspector.hotThreads(pid(request),
                                intArg(request, "sampleMillis", 1000), intArg(request, "top", 5))))
                .toolCall(tool("jvm_threads",
                        "Thread dump: deadlocks, then threads grouped by identical state and stack trace. "
                                + "Tells what an application waits for. Virtual threads are not included.",
                        Map.of("pid", PID,
                                "nameFilter", Map.of("type", "string",
                                        "description", "Keeps the threads whose name contains this text"),
                                "maxFrames", integer("Stack frames per thread, 12 by default", 1, 200))),
                        (exchange, request) -> call(() -> JvmInspector.threads(pid(request),
                                (String) request.arguments().getOrDefault("nameFilter", ""),
                                intArg(request, "maxFrames", 12))))
                .toolCall(tool("jvm_memory",
                        "Heap, memory pools, GC activity, and the classes taking the most heap. "
                                + "Pauses the JVM while it counts its objects, longer on a large heap.",
                        Map.of("pid", PID, "top", integer("Number of classes, 20 by default", 1, 200))),
                        (exchange, request) -> call(() -> JvmInspector.memory(pid(request), intArg(request, "top", 20))))
                .toolCall(tool("jvm_heap_retainers",
                        "The objects retaining the most memory, and what keeps each one alive: static field, collection, "
                                + "local variable. Finds the cause of a memory leak. Runs a full GC, then pauses the JVM "
                                + "to dump its heap to a temporary file: call jvm_memory first, and this one if needed.",
                        Map.of("pid", PID,
                                "top", integer("Number of objects, 5 by default", 1, 50),
                                "maxHeapMb", integer("Refuses to dump a heap using more than this, 1024 by default", 1,
                                        Integer.MAX_VALUE))),
                        (exchange, request) -> call(() -> HeapAnalyzer.retainers(pid(request),
                                intArg(request, "top", 5), intArg(request, "maxHeapMb", 1024))))
                .build();
    }

    private static Tool tool(String name, String description, Map<String, Object> properties) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", properties.containsKey("pid") ? List.of("pid") : List.of());
        return Tool.builder(name, schema)
                .description(description)
                .annotations(ToolAnnotations.builder().readOnlyHint(true).openWorldHint(false).build())
                .build();
    }

    private static Map<String, Object> integer(String description, int min, int max) {
        return Map.of("type", "integer", "description", description, "minimum", min, "maximum", max);
    }

    private static long pid(CallToolRequest request) {
        return ((Number) request.arguments().get("pid")).longValue();
    }

    private static int intArg(CallToolRequest request, String name, int defaultValue) {
        return ((Number) request.arguments().getOrDefault(name, defaultValue)).intValue();
    }

    // An error goes to the model as a tool result, so that it can correct itself
    private static CallToolResult call(Report report) {
        try {
            return result(report.get(), false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return result("Interrupted", true);
        } catch (Exception e) {
            return result(e.getMessage() == null ? e.toString() : e.getMessage(), true);
        }
    }

    private static CallToolResult result(String text, boolean error) {
        return CallToolResult.builder(List.of(TextContent.builder(text).build())).isError(error).build();
    }

    @FunctionalInterface
    private interface Report {

        String get() throws Exception;

    }

}
