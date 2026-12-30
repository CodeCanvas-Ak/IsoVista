package util;

import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/** Shared daemon memory sampler for checker subprocesses; always close in finally. */
public final class ProcessMemoryMonitor implements AutoCloseable {
    private static final long INTERVAL_MS = 100L;
    private final Thread worker;
    private volatile boolean closed;

    private ProcessMemoryMonitor(Process process, LongSupplier rssKbSupplier, LongConsumer bytesConsumer, String threadName) {
        this.worker = new Thread(() -> {
            while (!closed && process.isAlive()) {
                try {
                    long rssKb = rssKbSupplier.getAsLong();
                    if (rssKb > 0) {
                        bytesConsumer.accept(rssKb * 1024L);
                    }
                } catch (RuntimeException ignored) {
                    // The child may exit between isAlive() and sampling; keep monitoring until done/closed.
                }
                try {
                    Thread.sleep(INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }, threadName);
        this.worker.setDaemon(true);
        this.worker.start();
    }

    /** Caller must pass the memorySampler() captured on its own Profiler thread (Profiler is ThreadLocal). */
    public static ProcessMemoryMonitor start(Process process, LongConsumer bytesConsumer, String threadName) {
        return new ProcessMemoryMonitor(process, () -> utils.getProcessMemoryUsage(process.pid()), bytesConsumer, threadName);
    }

    static ProcessMemoryMonitor start(Process process, LongSupplier rssKbSupplier, LongConsumer bytesConsumer, String threadName) {
        return new ProcessMemoryMonitor(process, rssKbSupplier, bytesConsumer, threadName);
    }

    @Override
    public void close() {
        closed = true;
        worker.interrupt();
        try {
            worker.join(1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
