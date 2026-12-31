package util;

import com.sun.management.OperatingSystemMXBean;
import config.Config;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Slf4j
public class RuntimeInfoRecorder {
    private static final Map<ProcessHandle, Thread> OWNERS = new ConcurrentHashMap<>();
    private static final Path OUTPUT = Path.of(Config.DEFAULT_CURRENT_PATH, "runtime_info.csv");
    private static final OperatingSystemMXBean OS_BEAN =
            ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
    private static ScheduledExecutorService sampler;
    private static BufferedWriter writer;

    @SneakyThrows
    public static synchronized void start() {
        writer = Files.newBufferedWriter(OUTPUT);
        writer.write("timestamp,cpu(%),memory(byte)\n");
        writer.flush();
        sampler = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "runtime-info");
            thread.setDaemon(true);
            return thread;
        });
        sampler.scheduleWithFixedDelay(RuntimeInfoRecorder::record, 0, 500, TimeUnit.MILLISECONDS);
    }

    @SneakyThrows
    public static synchronized void stop() {
        if (sampler != null) {
            sampler.shutdownNow();
            sampler = null;
        }
        if (writer != null) {
            try {
                writer.close();
            } finally {
                writer = null;
            }
        }
    }

    private static synchronized void record() {
        pruneExitedProcesses();
        if (writer == null) {
            return;
        }
        long timestamp = System.currentTimeMillis();
        var runtime = Runtime.getRuntime();
        long memory = runtime.totalMemory() - runtime.freeMemory();
        double cpu = OS_BEAN.getProcessCpuLoad() * 100;
        for (var handle : OWNERS.keySet()) {
            long pid = handle.pid();
            try {
                cpu += utils.getProcessCPUUsage(pid);
                memory += utils.getProcessMemoryUsage(pid) * 1024;
            } catch (Exception e) {
                log.debug("Cannot sample external process {}", pid, e);
            }
        }
        try {
            writer.write(String.format(Locale.ROOT, "%d,%.2f,%d%n", timestamp, cpu, memory));
            writer.flush();
        } catch (IOException e) {
            log.warn("Cannot write runtime metrics", e);
        }
    }

    public static void addPid(long pid) {
        ProcessHandle.of(pid).ifPresent(handle -> OWNERS.put(handle, Thread.currentThread()));
    }

    public static void removePid(long pid) {
        OWNERS.keySet().removeIf(handle -> handle.pid() == pid);
    }

    static void pruneExitedProcesses() {
        OWNERS.keySet().removeIf(handle -> !handle.isAlive());
    }

    static java.util.Set<Long> trackedPids() {
        java.util.Set<Long> pids = new java.util.HashSet<>();
        for (var handle : OWNERS.keySet()) pids.add(handle.pid());
        return pids;
    }

    public static void destroyRegisteredProcesses(Thread worker) {
        OWNERS.forEach((handle, owner) -> {
            if (owner == worker && OWNERS.remove(handle, worker)) destroyProcessTree(handle);
        });
    }

    public static void destroyProcessTree(ProcessHandle process) {
        if (process == null) {
            return;
        }
        // Materialize the full descendant list before killing anyone; killing a parent first
        // reparents its children and makes a lazy descendants() stream lose them.
        java.util.List<ProcessHandle> descendants;
        try (var stream = process.descendants()) {
            descendants = stream.toList();
        }
        for (ProcessHandle child : descendants) {
            try {
                child.destroyForcibly();
            } catch (RuntimeException ignored) {
                // Child exited concurrently.
            }
        }
        try {
            process.destroyForcibly();
        } catch (RuntimeException ignored) {
            // Root exited concurrently.
        }
        try {
            process.onExit().get(5, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // Best-effort bounded wait; non-child handles are reaped by their owner.
        }
    }
}
