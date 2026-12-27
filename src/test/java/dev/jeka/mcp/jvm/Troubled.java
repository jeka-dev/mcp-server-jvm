package dev.jeka.mcp.jvm;

/** An application with a deadlock and a thread burning CPU, run by the test in its own JVM. */
final class Troubled {

    private static final Object LOCK_A = new Object();

    private static final Object LOCK_B = new Object();

    private static volatile double sink;

    private Troubled() {
    }

    public static void main(String[] args) throws Exception {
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
