# MCP server to inspect running JVMs

Ask your AI assistant *"why is my app slow?"* and let it look inside the JVM: CPU, threads, deadlocks, memory, GC. The
application needs no agent, no option and no restart.

It is written in Java, and you run it straight from this Git repository with [JeKa](https://jeka.dev), as `npx` or `uvx`
do for the servers written in JavaScript or Python. Nothing is published: no JAR on Maven Central, no Docker image.

## Use it

[Install JeKa](https://jeka-dev.github.io/jeka/installation/), then declare the server in your MCP client.

**Claude Code**

```shell
claude mcp add jvm -- jeka -r https://github.com/jeka-dev/mcp-server-jvm -p
```

**Claude Desktop, Cursor, and others**

```json
{
  "mcpServers": {
    "jvm": {
      "command": "jeka",
      "args": ["-r", "https://github.com/jeka-dev/mcp-server-jvm", "-p"]
    }
  }
}
```

The first start clones the repository, downloads a JDK if needed and builds the server, which may exceed the timeout of
your client. To do it beforehand, run the command once in a terminal, and stop it with Ctrl+C when it waits for input:

```shell
jeka -r https://github.com/jeka-dev/mcp-server-jvm -p
```

If a desktop client doesn't find `jeka`, give its full path as `command`: `which jeka` prints it.

To get the latest version later, run the same command with `-u`: `jeka -u -r https://github.com/jeka-dev/mcp-server-jvm -p`.

## Tools

| Tool | What it tells |
|---|---|
| `list_jvms` | The running JVMs: process id and main class. |
| `jvm_overview` | Version, uptime, CPU, heap, GC, threads, deadlock, JVM options. |
| `jvm_hot_threads` | The threads using the most CPU during a sampling period, with their stack trace. |
| `jvm_threads` | The deadlocks, then the threads grouped by identical stack trace. |
| `jvm_memory` | Heap, memory pools, GC, and the classes taking the most heap. |

For example, `jvm_threads` on an application that hangs:

```
DEADLOCK between 2 threads

"lock-a" id=19 BLOCKED
    waiting on java.lang.Object@7b1e2685 held by "lock-b"
    at Victim.lambda$main$0(Victim.java:4)
    ...
```

## Good to know

- It sees the JVMs of your machine started by the same user, not those in containers.
- It changes nothing in your application, except that it starts the JVM's local management agent, as JConsole does. This
  agent accepts local connections only, and stays on until the application stops.
- `jvm_memory` pauses the application while the JVM counts its objects: be careful with a large heap in production.
- What the tools return goes to your AI assistant: class, method and thread names, JVM options. The program arguments are
  left out, and the values of the `-D` options that look like a password, a token or a key are masked. A secret in an
  option with another name isn't.
- Virtual threads are not listed.

## Work on it

```shell
./jeka project: test pack
```

`./jeka` needs neither JeKa nor a JDK installed. The whole build is in [jeka.properties](jeka.properties) and
[jeka.project.deps](jeka.project.deps).

To try your changes, rebuild and run the server with `./jeka -c -p`.

## License

[Apache License 2.0](LICENSE)
