package dev.jeka.mcp.jvm;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Calls the server through the MCP protocol, as an AI assistant does, to inspect a JVM in trouble. */
class JvmMcpServerTest {

    private static final String JAVA = Path.of(System.getProperty("java.home"), "bin", "java").toString();

    private static final String CLASSPATH = System.getProperty("java.class.path");

    private static Process troubled;

    private static McpSyncClient client;

    @BeforeAll
    static void start() throws IOException {
        troubled = new ProcessBuilder(JAVA, "-Ddb.password=hunter2", "-cp", CLASSPATH, Troubled.class.getName(),
                "--token=hunter2")
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        BufferedReader output = new BufferedReader(new InputStreamReader(troubled.getInputStream()));
        assertEquals("ready", output.readLine());

        ServerParameters server = ServerParameters.builder(JAVA)
                .args("-cp", CLASSPATH, JvmMcpServer.class.getName())
                .build();
        client = McpClient.sync(new StdioClientTransport(server, McpJsonDefaults.getMapper())).build();
        client.initialize();
    }

    @AfterAll
    static void stop() {
        if (client != null) {
            client.closeGracefully();
        }
        troubled.destroy();
    }

    @Test
    void listsTheJvmWithoutItsArguments() {
        String text = text(call("list_jvms", Map.of()));
        assertTrue(text.contains("pid " + troubled.pid() + ": " + Troubled.class.getName()), text);
        assertFalse(text.contains("hunter2"), text);
    }

    @Test
    void overviewReportsTheDeadlockAndHidesSecrets() {
        String text = text(call("jvm_overview", pid()));
        assertTrue(text.contains("Deadlock: YES"), text);
        assertTrue(text.contains("-Ddb.password=***"), text);
        assertFalse(text.contains("hunter2"), text);
    }

    @Test
    void findsTheThreadBurningCpu() {
        String text = text(call("jvm_hot_threads", pid()));
        assertTrue(text.contains("% of a core: \"burner\""), text);
        assertTrue(text.contains("Troubled.burn"), text);
    }

    @Test
    void explainsTheDeadlock() {
        String text = text(call("jvm_threads", Map.of("pid", troubled.pid(), "nameFilter", "locker")));
        assertTrue(text.startsWith("DEADLOCK between 2 threads"), text);
        assertTrue(text.contains("held by \"locker-1\""), text);
        assertTrue(text.contains("Troubled.lockBoth"), text);
    }

    @Test
    void listsTheClassesTakingTheHeap() {
        String text = text(call("jvm_memory", pid()));
        assertTrue(text.contains("java.lang.String"), text);
    }

    @Test
    void findsWhatRetainsTheMemory() throws IOException {
        String text = text(call("jvm_heap_retainers", pid()));
        assertTrue(text.contains("held by the static field " + Troubled.class.getName() + ".LEAK"), text);
        try (Stream<Path> files = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            assertTrue(files.noneMatch(file -> file.getFileName().toString().startsWith("mcp-server-jvm-")),
                    "The heap dump must be deleted");
        }
    }

    @Test
    void refusesToDumpAHeapOverTheLimit() {
        CallToolResult result = call("jvm_heap_retainers", Map.of("pid", troubled.pid(), "maxHeapMb", 1));
        assertTrue(result.isError());
        assertTrue(text(result).contains("over the limit of 1 MB"), text(result));
    }

    @Test
    void anUnknownProcessIsAnErrorForTheModel() {
        CallToolResult result = call("jvm_overview", Map.of("pid", Integer.MAX_VALUE));
        assertTrue(result.isError());
        assertTrue(text(result).startsWith("Cannot attach to process"), text(result));
    }

    private static Map<String, Object> pid() {
        return Map.of("pid", troubled.pid());
    }

    private static CallToolResult call(String tool, Map<String, Object> arguments) {
        return client.callTool(CallToolRequest.builder(tool).arguments(arguments).build());
    }

    private static String text(CallToolResult result) {
        return ((TextContent) result.content().get(0)).text();
    }

}
