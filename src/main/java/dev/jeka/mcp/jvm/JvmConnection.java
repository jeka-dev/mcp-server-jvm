package dev.jeka.mcp.jvm;

import com.sun.tools.attach.AttachNotSupportedException;
import com.sun.tools.attach.VirtualMachine;
import com.sun.tools.attach.VirtualMachineDescriptor;

import javax.management.MBeanServerConnection;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.PlatformManagedObject;
import java.util.Comparator;
import java.util.List;

/**
 * A JMX connection to a JVM running on this machine, under the same user. The JVM needs no particular option: its local
 * management agent is started on demand, as JConsole does. It listens to local connections only.
 */
final class JvmConnection implements AutoCloseable {

    /** A running JVM, with its main class or JAR. */
    record Jvm(long pid, String mainClass) {
    }

    private final JMXConnector connector;

    private final MBeanServerConnection server;

    private JvmConnection(JMXConnector connector) throws IOException {
        this.connector = connector;
        this.server = connector.getMBeanServerConnection();
    }

    /** Lists the running JVMs, except this one. */
    static List<Jvm> list() {
        String self = Long.toString(ProcessHandle.current().pid());
        return VirtualMachine.list().stream()
                .filter(vm -> !vm.id().equals(self))
                .map(vm -> new Jvm(Long.parseLong(vm.id()), mainClass(vm)))
                .sorted(Comparator.comparingLong(Jvm::pid))
                .toList();
    }

    static JvmConnection open(long pid) throws IOException {
        if (pid == ProcessHandle.current().pid()) {
            throw new IOException("Process " + pid + " is this MCP server itself.");
        }
        String address;
        try {
            VirtualMachine vm = VirtualMachine.attach(Long.toString(pid));
            try {
                address = vm.startLocalManagementAgent();
            } finally {
                vm.detach();
            }
        } catch (AttachNotSupportedException | IOException e) {
            throw new IOException("Cannot attach to process " + pid + ": " + e.getMessage()
                    + ". It must be a running JVM, started by the same user.", e);
        }
        return new JvmConnection(JMXConnectorFactory.connect(new JMXServiceURL(address)));
    }

    <T extends PlatformManagedObject> T bean(Class<T> type) throws IOException {
        return ManagementFactory.getPlatformMXBean(server, type);
    }

    <T extends PlatformManagedObject> List<T> beans(Class<T> type) throws IOException {
        return ManagementFactory.getPlatformMXBeans(server, type);
    }

    MBeanServerConnection server() {
        return server;
    }

    @Override
    public void close() throws IOException {
        connector.close();
    }

    // The display name also holds the program arguments, which may contain secrets: only the first word is kept
    private static String mainClass(VirtualMachineDescriptor vm) {
        String name = vm.displayName().strip();
        return name.isEmpty() ? "(unknown)" : name.split("\\s+", 2)[0];
    }

}
