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
 * invoking MonoSAT itself. Registered as an explicit test module via ProbeCheckerExtensions.
 */
public class PolySIProbeChecker extends PolySI<Long, Long> {
    public static final String NAME = "PolySIProbe";

    private final Properties probeConfig;
    private long lastAbortedCount = -1L;
    private long lastKeyCount = -1L;
    private long lastWorkerPid = -1L;
    private History<?, ?> observedHistory;

    public PolySIProbeChecker(Properties config) {
        super(config);
        this.probeConfig = config;
    }

    @Override
    public boolean verify(History<Long, Long> history) {
        lastWorkerPid = ProcessHandle.current().pid();
        lastAbortedCount = history.getAbortedWrites().size();
        lastKeyCount = history.getKeySet().size();
        observedHistory = history;
        return runProbeMode();
    }

    /** Canonical structural description of an Elle history for cross-JVM worker observation parity checks. */
    public static String describeElle(History<?, ?> h) {
        StringBuilder sb = new StringBuilder();
        sb.append("sessionsKeyOrder=").append(joinInts(h.getSessions().keySet())).append('\n');
        for (var se : h.getSessions().entrySet()) {
            sb.append("S|").append(se.getKey()).append('|').append(se.getValue().getId()).append('\n');
            for (var t : se.getValue().getTransactions()) {
                sb.append("T|").append(t.getId()).append('|').append(t.isSuccess()).append('|')
                        .append(t.getSession() == se.getValue()).append('\n');
                for (var op : t.getOps()) {
                    sb.append("O|").append(op.getId()).append('|').append(op.getType()).append('|')
                            .append(op.getKey()).append('|').append(op.getTransaction() == t).append('|')
                            .append(valueDesc(op.getValue())).append('\n');
                }
            }
        }
        sb.append("transactionsMapEntryOrder=");
        var entries = new java.util.ArrayList<String>();
        for (var e : h.getTransactions().entrySet()) {
            boolean inSessionList = false;
            for (var t : e.getValue().getSession().getTransactions()) {
                if (t == e.getValue()) {
                    inSessionList = true;
                    break;
                }
            }
            entries.add(e.getKey() + "=" + e.getValue().getId() + "(linked=" + inSessionList + ")");
        }
        sb.append(String.join(",", entries)).append('\n');

        var aborted = h.getAbortedWrites().stream().map(item -> {
            var p = (javafx.util.Pair<?, ?>) item;
            return p.getKey() + "=" + valueDesc(p.getValue());
        }).sorted().collect(java.util.stream.Collectors.toList());
        sb.append("aborted(").append(h.getAbortedWrites().size()).append(")=")
                .append(String.join(",", aborted)).append('\n');
        sb.append("keySetSize=").append(h.getKeySet().size()).append('\n');
        sb.append("keySetOrder=").append(joinInts(h.getKeySet())).append('\n');
        sb.append("keySetSorted=").append(h.getKeySet().stream()
                .map(String::valueOf).sorted().collect(java.util.stream.Collectors.joining(",", "[", "]"))).append('\n');
        return sb.toString();
    }

    private static String joinInts(Iterable<?> items) {
        var sb = new StringBuilder("[");
        boolean first = true;
        for (Object item : items) {
            if (!first) sb.append(',');
            sb.append(item);
            first = false;
        }
        return sb.append(']').toString();
    }

    private static String valueDesc(Object v) {
        if (v instanceof history.loader.ElleHistoryLoader.ElleValue) {
            var ev = (history.loader.ElleHistoryLoader.ElleValue) v;
            return "last=" + ev.getLastElement() + ";list="
                    + (ev.getList() == null ? "NULL" : ev.getList().toString());
        }
        return "other:" + v;
    }

    /** Typed duty probe entry point invoked by PolySIProbe's doctor-duty adapter. */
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
            case "inspect_elle": {
                String snapshot = probeConfig.getProperty("probe.snapshot", "");
                if (snapshot.isEmpty() || observedHistory == null) {
                    throw new IllegalArgumentException("inspect_elle requires probe.snapshot and non-null history");
                }
                try {
                    String historyFile = probeConfig.getProperty(config.Config.HISTORY_PATH, "");
                    String inputSha = historyFile.isEmpty() ? "none"
                            : util.HistoryFingerprint.sha256(Path.of(historyFile));
                    Files.writeString(Path.of(snapshot),
                            ProcessHandle.current().pid() + "\n" + inputSha + "\n" + describeElle(observedHistory),
                            java.nio.charset.StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new IllegalStateException("failed to write inspect_elle snapshot", e);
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
