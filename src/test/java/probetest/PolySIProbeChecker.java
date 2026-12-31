package probetest;

import checker.PolySI.PolySI;
import history.DutyHistory;
import history.History;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

/**
 * Probe subclass of PolySI (a JNI/MonoSAT checker class) for testing process isolation without
 * invoking MonoSAT itself. Lives outside package "checker" so CheckerCatalog never registers it.
 */
public class PolySIProbeChecker extends PolySI<Long, Long> {
    public static final String NAME = "PolySIProbe";

    private final Properties probeConfig;
    private long lastAbortedCount = -1L;
    private long lastKeyCount = -1L;
    private long lastWorkerPid = -1L;

    public PolySIProbeChecker(Properties config) {
        super(config);
        this.probeConfig = config;
    }

    @Override
    public boolean verify(History<Long, Long> history) {
        lastWorkerPid = ProcessHandle.current().pid();
        lastAbortedCount = history.getAbortedWrites().size();
        lastKeyCount = history.getKeySet().size();
        return runProbeMode();
    }

    @Override
    public boolean verifyDuty(DutyHistory history, Path archive) {
        lastWorkerPid = ProcessHandle.current().pid();
        String mode = probeConfig.getProperty("probe.mode", "accept");
        if ("archive_touch".equals(mode)) {
            if (archive != null) {
                try {
                    Files.writeString(archive.resolve("probe_versions.txt"), "w(1,1,0,0)\n");
                    Files.writeString(archive.resolve("probe_worker.pid"), Long.toString(ProcessHandle.current().pid()));
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }
            return true;
        }
        return runProbeMode();
    }

    private boolean runProbeMode() {
        String mode = probeConfig.getProperty("probe.mode", "accept");
        switch (mode) {
            case "accept":
                sleepQuietly(100L);
                return true;
            case "reject":
                sleepQuietly(100L);
                return false;
            case "inspect_config": {
                String snapshot = probeConfig.getProperty("probe.snapshot", "");
                if (!snapshot.isEmpty()) {
                    try (var out = Files.newOutputStream(Path.of(snapshot))) {
                        probeConfig.store(out, "PolySIProbe observed config");
                    } catch (java.io.IOException e) {
                        throw new IllegalStateException(e);
                    }
                }
                return Boolean.parseBoolean(probeConfig.getProperty("probe.verdict", "true"));
            }
            case "report_pid": {
                long pid = ProcessHandle.current().pid();
                String marker = probeConfig.getProperty("probe.marker", "");
                if (!marker.isEmpty()) {
                    try {
                        Files.writeString(Path.of(marker), Long.toString(pid));
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                }
                return true;
            }
            case "hang": {
                long selfPid = ProcessHandle.current().pid();
                Process child;
                try {
                    child = TimeoutProbeChecker.spawnSleeper();
                } catch (IOException e) {
                    throw new IllegalStateException("failed to spawn grandchild", e);
                }
                String marker = probeConfig.getProperty("probe.marker", "");
                if (!marker.isEmpty()) {
                    try {
                        Files.writeString(Path.of(marker), selfPid + "\n" + child.pid() + "\n");
                    } catch (IOException ignored) {
                        // best-effort marker write
                    }
                }
                long end = System.currentTimeMillis() + 120_000L;
                while (System.currentTimeMillis() < end) {
                    try {
                        Thread.sleep(200L);
                    } catch (InterruptedException ignored) {
                        // simulate native C++ solver ignoring Java interrupts
                    }
                }
                return true;
            }
            default:
                throw new IllegalArgumentException("unknown probe.mode " + mode);
        }
    }

    @Override
    public void outputDotFile(String path) {
        try {
            Files.writeString(Path.of(path), "digraph probe { 1 -> 2 [color=red, label=\"rw\"]; }\n");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public Map<String, Long> getProfileInfo() {
        return Map.of("probe_profile_ms", 42L, "aborted_count", lastAbortedCount,
                "key_count", lastKeyCount, "worker_pid", lastWorkerPid);
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
