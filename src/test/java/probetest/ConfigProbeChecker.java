package probetest;

import checker.Checker;
import history.DutyHistory;
import history.History;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

/**
 * Non-PolySI Checker probe for testing worker configuration transport and credential exclusion.
 * Lives outside package "checker" so CheckerCatalog never registers it.
 */
public class ConfigProbeChecker implements Checker<Long, Long> {
    public static final String NAME = "ConfigProbe";

    private final Properties config;

    public ConfigProbeChecker(Properties config) {
        this.config = new Properties();
        if (config != null) {
            this.config.putAll(config);
        }
    }

    public Properties getConfig() {
        Properties copy = new Properties();
        copy.putAll(config);
        return copy;
    }

    @Override
    public boolean verify(History<Long, Long> history) {
        return runProbe();
    }

    @Override
    public boolean verifyDuty(DutyHistory history, Path archive) {
        return runProbe();
    }

    @Override
    public boolean supportsHistoryType(String historyType) {
        return "text".equalsIgnoreCase(historyType) || "doctor-duty".equalsIgnoreCase(historyType);
    }

    private boolean runProbe() {
        String snapshot = config.getProperty("probe.snapshot", "");
        if (!snapshot.isEmpty()) {
            try {
                Path target = Path.of(snapshot);
                if (target.getParent() != null) {
                    Files.createDirectories(target.getParent());
                }
                try (OutputStream out = Files.newOutputStream(target)) {
                    config.store(out, "observed checker config");
                }
            } catch (IOException e) {
                throw new IllegalStateException("failed to write probe config snapshot", e);
            }
        }

        String mode = config.getProperty("probe.mode", "inspect");
        switch (mode) {
            case "inspect":
                return Boolean.parseBoolean(config.getProperty("probe.verdict", "true"));
            case "wait_signal": {
                String started = config.getProperty("probe.started", "");
                try {
                    Files.writeString(Path.of(started), Long.toString(ProcessHandle.current().pid()));
                    Path release = Path.of(config.getProperty("probe.release", ""));
                    long deadline = System.currentTimeMillis() + 20_000L;
                    while (!Files.exists(release) && System.currentTimeMillis() < deadline) {
                        Thread.sleep(25L);
                    }
                    if (!Files.exists(release)) {
                        throw new IllegalStateException("probe release signal timed out");
                    }
                    return Boolean.parseBoolean(config.getProperty("probe.verdict", "true"));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("probe wait interrupted", e);
                } catch (IOException e) {
                    throw new IllegalStateException("probe signal IO failed", e);
                }
            }
            case "hang": {
                long end = System.currentTimeMillis() + 60_000L;
                while (System.currentTimeMillis() < end) {
                    try {
                        Thread.sleep(100L);
                    } catch (InterruptedException ignored) {
                        // Simulate uninterruptible native solver
                    }
                }
                return true;
            }
            case "error":
                throw new IllegalStateException("probe simulated solver exception");
            case "crash":
                Runtime.getRuntime().halt(137);
                return false;
            default:
                throw new IllegalArgumentException("unknown probe.mode " + mode);
        }
    }

    @Override
    public void outputDotFile(String path) {
        try {
            Files.writeString(Path.of(path), "digraph configprobe { 0 -> 1 [color=red]; }\n");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public Map<String, Long> getProfileInfo() {
        return Map.of("worker_pid", ProcessHandle.current().pid());
    }
}
