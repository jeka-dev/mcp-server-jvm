package dev.jeka.mcp.jvm;

import java.util.HashMap;
import java.util.Map;

/** An application with a deadlock, a thread burning CPU and a memory leak, run by the test in its own JVM. */
final class Troubled {

    private static final Object LOCK_A = new Object();

    private static final Object LOCK_B = new Object();

    private static final Map<Integer, byte[]> LEAK = new HashMap<>();

    private static volatile double sink;

    private Troubled() {
    }

    public static void main(String[] args) throws Exception {
        for (int i = 0; i < 3000; i++) {
            LEAK.put(i, new byte[10_000]);
        }
        start("locker-1", () -> lockBoth(LOCK_A, LOCK_B));
        start("locker-2", () -> lockBoth(LOCK_B, LOCK_A));
        start("burner", Troubled::burn);
        Thread.sleep(300);
        System.out.println("ready");
        System.in.transferTo(System.out);  // ends with the test
    }

    private static void start(String name, Runnable code) {
        Thread thread = new Thread(code, name);
        thread.setDaemon(true);
        thread.start();
    }

    private static void burn() {
        while (true) {
            sink = Math.sin(sink + 1);
        }
    }

    private static void lockBoth(Object first, Object second) {
        synchronized (first) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                return;
            }
            synchronized (second) {
                sink++;
            }
        }
    }

}
