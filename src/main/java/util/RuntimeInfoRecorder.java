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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Slf4j
public class RuntimeInfoRecorder {
    private static final Set<Long> PIDS = ConcurrentHashMap.newKeySet();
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
        if (writer == null) {
            return;
        }
        long timestamp = System.currentTimeMillis();
        var runtime = Runtime.getRuntime();
        long memory = runtime.totalMemory() - runtime.freeMemory();
        double cpu = OS_BEAN.getProcessCpuLoad() * 100;
        for (long pid : PIDS) {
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
        PIDS.add(pid);
    }

    public static void removePid(long pid) {
        PIDS.remove(pid);
    }

    public static void destroyRegisteredProcesses() {
        for (long pid : PIDS) {
            ProcessHandle.of(pid).ifPresent(RuntimeInfoRecorder::destroyProcessTree);
        }
    }

    public static void destroyProcessTree(ProcessHandle process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }
}
