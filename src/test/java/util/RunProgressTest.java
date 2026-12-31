package util;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RunProgressTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void unknownTotalOmitsPercentageAndBoundsStageList(@TempDir Path dir) throws Exception {
        Path target = dir.resolve("progress.json");
        RunProgress progress = new RunProgress(target);
        progress.onStage("History Collection");
        progress.writeForTest();
        JsonNode root = JSON.readTree(Files.readString(target));
        assertEquals("History Collection", root.get("stage").asText());
        assertTrue(root.get("percentage").isNull(), "unknown total must not fabricate a percentage");
        assertFalse(root.get("finished").asBoolean());

        for (int i = 0; i < 120; i++) {
            progress.onStage("Stage-" + i);
        }
        root = JSON.readTree(Files.readString(target));
        assertEquals("Stage-119", root.get("stage").asText());
        assertEquals(RunProgress.MAX_STAGE_ENTRIES, root.get("stages").size());
        assertEquals("Stage-" + (120 - RunProgress.MAX_STAGE_ENTRIES),
                root.get("stages").get(0).get("name").asText());
        assertTrue(Files.notExists(target.resolveSibling("progress.json.tmp")), "no tmp file left behind");
    }

    @Test
    void plannedProgressIsMonotonicAndCompletesAt100(@TempDir Path dir) throws Exception {
        Path target = dir.resolve("progress.json");
        RunProgress progress = new RunProgress(target);
        progress.setProgressPlan(40);
        progress.advanceProgress(10);
        JsonNode root = JSON.readTree(Files.readString(target));
        assertEquals(25.0, root.get("percentage").asDouble(), 1e-9);
        assertEquals(10, root.get("completed_units").asInt());
        assertEquals(40, root.get("total_units").asInt());

        progress.advanceProgress(500);
        root = JSON.readTree(Files.readString(target));
        assertEquals(100.0, root.get("percentage").asDouble(), 1e-9);
        assertFalse(root.get("finished").asBoolean(), "reaching budget is not terminal until completeProgress");
        progress.completeProgress();
        root = JSON.readTree(Files.readString(target));
        assertTrue(root.get("finished").asBoolean());
        assertEquals(40, root.get("completed_units").asInt());
    }

    @Test
    void concurrentReadersNeverObservePartialJson(@TempDir Path dir) throws Exception {
        Path target = dir.resolve("progress.json");
        RunProgress progress = new RunProgress(target);
        progress.setProgressPlan(300);
        progress.writeForTest();
        AtomicBoolean stop = new AtomicBoolean(false);
        List<Throwable> errors = java.util.Collections.synchronizedList(new ArrayList<>());
        Thread reader = new Thread(() -> {
            try {
                while (!stop.get()) {
                    if (!Files.exists(target)) {
                        continue;
                    }
                    JsonNode node = JSON.readTree(Files.readString(target));
                    assertTrue(node.get("stage").isTextual());
                    assertTrue(node.get("completed_units").isInt() || node.get("completed_units").isLong());
                    if (!node.get("percentage").isNull()) {
                        double pct = node.get("percentage").asDouble();
                        assertTrue(pct >= 0.0 && pct <= 100.0);
                    }
                }
            } catch (Throwable t) {
                errors.add(t);
            }
        });
        reader.start();
        try {
            for (int i = 0; i < 300; i++) {
                progress.advanceProgress(1);
            }
            progress.completeProgress();
        } finally {
            stop.set(true);
            reader.join(5000);
        }
        assertTrue(errors.isEmpty(), "reader errors: " + errors);
        assertNull(progress.snapshot().get("nonexistent"));
    }
}
