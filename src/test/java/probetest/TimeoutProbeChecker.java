package probetest;

import checker.Checker;
import history.History;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * Standalone probe checker for IsolatedCheckerRunnerTest. Kept outside package "checker" so
 * it is never registered as a catalog checker (used via direct IsolatedCheckerRunner calls).
 */
public class TimeoutProbeChecker implements Checker<Long, Long> {
    private final Properties config;

    public TimeoutProbeChecker(Properties config) {
        this.config = config;
    }

    @Override
    public boolean verify(History<Long, Long> history) {
        String mode = config.getProperty("probe.mode", "hang");
        String marker = config.getProperty("probe.marker", "");
        switch (mode) {
            case "hang": {
                long selfPid = ProcessHandle.current().pid();
                Process child;
                try {
                    child = spawnSleeper();
                } catch (IOException e) {
                    throw new IllegalStateException("failed to spawn grandchild", e);
                }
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
            case "accept":
                sleepQuietly(150L);
                return true;
            case "reject":
                sleepQuietly(150L);
                return false;
            case "error":
                throw new IllegalStateException("probe simulated solver failure");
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
            Files.writeString(Path.of(path), "digraph probe { 1 -> 2 [color=red, label=\"ws\"]; }\n");
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public Map<String, Long> getProfileInfo() {
        return Map.of("probe_profile_ms", 42L);
    }

    public static Process spawnSleeper() throws IOException {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            return new ProcessBuilder("cmd", "/c", "ping -n 121 127.0.0.1 > nul").start();
        }
        return new ProcessBuilder("sh", "-c", "sleep 120").start();
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}