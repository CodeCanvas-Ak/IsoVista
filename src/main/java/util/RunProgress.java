package util;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Small atomic run-progress snapshot for live Web polling.
 * Never replaces metadata.json (the archive terminal marker); unknown totals keep percentage null.
 */
public final class RunProgress {
    static final int MAX_STAGE_ENTRIES = 32;
    private static final Logger LOG = LoggerFactory.getLogger(RunProgress.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path target;
    private final long startedAtMs;
    private long totalUnits;
    private long completedUnits;
    private String stage = "Starting";
    private Double percentage;
    private boolean finished;
    private boolean warnLogged;
    private final List<Map<String, Object>> stages = new ArrayList<>();

    public RunProgress(Path target) {
        this(target, System.currentTimeMillis());
    }

    RunProgress(Path target, long startedAtMs) {
        this.target = target;
        this.startedAtMs = startedAtMs;
    }

    public synchronized void setProgressPlan(long totalUnits) {
        this.totalUnits = Math.max(0L, totalUnits);
        recomputePercentage();
        writeQuietly();
    }

    public synchronized void onStage(String nextStage) {
        if (nextStage == null || nextStage.isEmpty()) {
            return;
        }
        stage = nextStage;
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", nextStage);
        entry.put("timestamp", System.currentTimeMillis());
        stages.add(entry);
        while (stages.size() > MAX_STAGE_ENTRIES) {
            stages.remove(0);
        }
        writeQuietly();
    }

    public synchronized void advanceProgress(long deltaUnits) {
        long delta = Math.max(0L, deltaUnits);
        if (Long.MAX_VALUE - completedUnits < delta) {
            completedUnits = Long.MAX_VALUE;
        } else {
            completedUnits += delta;
        }
        recomputePercentage();
        writeQuietly();
    }

    public synchronized void completeProgress() {
        finished = true;
        if (totalUnits > 0L) {
            completedUnits = totalUnits;
        }
        recomputePercentage();
        writeQuietly();
    }

    private void recomputePercentage() {
        if (totalUnits > 0L) {
            double next = Math.min(100.0, Math.round(completedUnits * 10000.0 / totalUnits) / 100.0);
            percentage = percentage == null ? next : Math.max(percentage, next);
        }
    }

    public synchronized Map<String, Object> snapshot() {
        long now = System.currentTimeMillis();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("version", 1);
        data.put("stage", stage);
        data.put("percentage", percentage);
        data.put("completed_units", completedUnits);
        data.put("total_units", totalUnits);
        data.put("elapsed_ms", Math.max(0L, now - startedAtMs));
        data.put("updated_at", now);
        data.put("finished", finished);
        data.put("stages", new ArrayList<>(stages));
        return data;
    }

    synchronized void writeForTest() {
        writeQuietly();
    }

    private void writeQuietly() {
        Path parent = target.toAbsolutePath().normalize().getParent();
        Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
        try {
            if (parent != null) {
                Files.createDirectories(parent);
            }
            byte[] bytes = JSON.writeValueAsBytes(snapshot());
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            if (!warnLogged) {
                warnLogged = true;
                LOG.warn("Cannot write progress snapshot {}: {}", target, e.toString());
            } else {
                LOG.debug("Cannot write progress snapshot {}: {}", target, e.toString());
            }
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // A leftover tmp file is never referenced by readers.
            }
        }
    }
}
