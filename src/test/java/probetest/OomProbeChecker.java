package probetest;

import checker.Checker;
import history.History;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

/**
 * Standalone probe for OOM/timeout evidence tests. Kept outside package "checker" so it is
 * never registered in the catalog (used via direct IsolatedCheckerRunner calls).
 */
public class OomProbeChecker implements Checker<Long, Long> {
    private final Properties config;

    public OomProbeChecker(Properties config) {
        this.config = (Properties) config.clone();
        // Simulate constructor failure only inside the dedicated worker JVM, not in the parent caller.
        if ("ctor_oom".equals(this.config.getProperty("probe.oomMode"))
                && Boolean.getBoolean("isovista.checker.dedicatedJvm")) {
            throw new OutOfMemoryError("simulated checker constructor heap exhaustion");
        }
    }

    @Override
    public boolean verify(History<Long, Long> history) {
        String mode = config.getProperty("probe.oomMode", "reject");
        switch (mode) {
            case "ctor_oom":
            case "reject":
                return false;
            case "accept":
                return true;
            case "hang_with_oom_log": {
                System.err.println("java.lang.OutOfMemoryError: Java heap space (probe simulated)");
                System.err.flush();
                sleepForever();
                return false;
            }
            case "oom_log_then_halt137": {
                System.err.println("java.lang.OutOfMemoryError: Java heap space (before halt 137)");
                System.err.flush();
                Runtime.getRuntime().halt(137);
                return false;
            }
            case "heap_exhaustion": {
                // Real bounded heap allocation under worker -Xmx, freeing blocks after OOM so reporting is reliable.
                java.util.List<byte[]> chunks = new java.util.ArrayList<>();
                try {
                    while (true) {
                        chunks.add(new byte[4 * 1024 * 1024]);
                    }
                } catch (OutOfMemoryError e) {
                    chunks.clear();
                    throw new OutOfMemoryError("Java heap space");
                }
            }
            default:
                throw new IllegalArgumentException("unknown probe.oomMode " + mode);
        }
    }

    private static void sleepForever() {
        long end = System.currentTimeMillis() + 120_000L;
        while (System.currentTimeMillis() < end) {
            try {
                Thread.sleep(200L);
            } catch (InterruptedException ignored) {
                // Simulate uninterruptible native solver.
            }
        }
    }

    @Override
    public void outputDotFile(String path) {
        try {
            Files.writeString(Path.of(path), "digraph oom_probe { a -> b [color=red]; }\n");
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Override
    public Map<String, Long> getProfileInfo() {
        return Map.of("oom_probe_profile_ms", 7L);
    }
}
