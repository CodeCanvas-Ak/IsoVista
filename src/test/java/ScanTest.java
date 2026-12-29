import checker.IsolationLevel;
import checker.PolySI.PolySI;
import checker.ScanSnapshot;
import checker.result.CheckerRunner;
import checker.result.CheckerStatus;
import collector.ScanCollector;
import config.Config;
import generator.ExecutionPlan;
import generator.ycsb.ScanPlan;
import history.ScanHistory;
import history.ScanHistory.Query;
import history.ScanHistory.Row;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import util.HistoryFingerprint;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static checker.result.CheckerStatus.*;
import static org.junit.jupiter.api.Assertions.*;

class ScanTest {
    @TempDir Path temp;
    private static final Path ROOT = Path.of("benchmarks/ycsb-scan");

    private ScanHistory stable() throws IOException {
        return ScanHistory.load(Path.of("benchmarks/regression/scan-stable/history.json"));
    }

    private CheckerStatus check(ScanHistory h, boolean poly) {
        var config = new Properties();
        config.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        return CheckerRunner.runPredicate(poly ? new PolySI<>(config) : new ScanSnapshot(config),
                IsolationLevel.SNAPSHOT_ISOLATION, poly ? "SNAPSHOT_ISOLATION" : "SCAN_SNAPSHOT_ISOLATION",
                h, "fixture", 0, temp).getStatus();
    }

    @Test
    void validatesKeysOrderLimitAndHash() throws Exception {
        var path = ROOT.resolve("shift.json");
        var plan = ExecutionPlan.load(path, HistoryFingerprint.sha256(path));
        assertArrayEquals(Files.readAllBytes(path), plan.bytes());
        assertThrows(IOException.class, () -> ExecutionPlan.load(path, "0".repeat(64)));
        String json = Files.readString(path);
        for (String bad : List.of(json.replace("user15", "user10"), json.replace("user15", "user-1"),
                json.replace("user20", "user9"), json.replace("key_asc", "desc"),
                json.replace("\"recordCount\": 3", "\"recordCount\": 0"),
                json.replace("\"recordCount\": 3", "\"recordCount\": 1.5"), json + "{}")) {
            assertNotEquals(json, bad);
            assertThrows(IOException.class, () -> ScanPlan.parse(bad.getBytes()));
        }
    }

    @Test
    void lexicalInclusiveStartAndLimitOneEvenWhenStartIsAbsent() throws Exception {
        var h = stable();
        h.first().query = h.second().query = new Query("user15", 1, "key_asc");
        assertEquals(List.of(new Row("user20", 20)), h.snapshot());
        assertEquals(List.of(h.inserted()), h.afterInsert());
        h.first().rows = h.snapshot();
        h.second().rows = h.afterInsert();
        h.first().row_count = h.second().row_count = 1;
        assertEquals(h.first().rows, h.difference().get("displaced"));
        assertEquals(REJECT, check(h, false));
        h.first().query = h.second().query = new Query("user2", 2, "key_asc");
        assertEquals(List.of(new Row("user20", 20), new Row("user30", 30)), h.snapshot());
        h.initial().rows.clear();
        h.initial().row_count = 0;
        h.first().rows = h.second().rows = List.of();
        h.first().row_count = h.second().row_count = 0;
        assertEquals(ACCEPT, check(h, false));
    }

    @Test
    void wrongTailOrderValueOrEqualOmissionsAreNotExplainedByDisplacement() throws Exception {
        for (int i = 0; i < 5; i++) {
            var h = stable();
            if (i == 0) h.second().rows.set(1, h.inserted()); // dropped user20 instead of user30
            if (i == 1) Collections.swap(h.second().rows, 0, 1);
            if (i == 2) h.second().rows.set(0, new Row("user10", 99));
            if (i == 3) {
                h.first().rows.remove(2);
                h.second().rows.remove(2);
                h.first().row_count = h.second().row_count = 2;
            }
            if (i == 4) {
                h.second().rows.add(new Row("user40", 40));
                h.second().row_count++;
            }
            assertEquals(List.of(), h.difference().get("displaced"));
            assertEquals(REJECT, check(h, false));
            assertEquals(SKIPPED, check(h, true));
        }
    }

    @Test
    void missingEvidenceOrChangedQuerySkipsBoth() throws Exception {
        for (boolean poly : List.of(true, false)) {
            var h = stable();
            h.second().complete = false;
            assertEquals(SKIPPED, check(h, poly));
            h = stable();
            h.first().rows.remove(0);
            assertEquals(SKIPPED, check(h, poly));
            h = stable();
            h.second().query = new Query("user10", 2, "key_asc");
            assertEquals(SKIPPED, check(h, poly));
            h = stable();
            h.events.get(2).affected_rows = 0;
            assertEquals(SKIPPED, check(h, poly));
            h = stable();
            h.events.remove(3);
            assertEquals(SKIPPED, check(h, poly));
        }
        assertFalse(Files.exists(temp.resolve("scan_versions.txt")));
    }

    @Test
    void dualScanRequiresBothCommitsAndTheSameBound() throws Exception {
        var path = Path.of("benchmarks/regression/scan-dual/history.json");
        var plan = Files.readString(ROOT.resolve("dual.json"));
        for (var bad : List.of(plan.replace("user18", "user15"), plan.replace("user18", "user10"),
                plan.replace("scan/v2", "scan/v1"), plan.replace("minField0", "other"))) {
            assertThrows(IOException.class, () -> ScanPlan.parse(bad.getBytes()));
        }
        for (int i = 0; i < 5; i++) {
            var h = ScanHistory.load(path);
            if (i == 0) h.events.remove(5);
            if (i == 1) h.events.get(3).affected_rows = 0;
            if (i == 2) h.second().minField0 = 11L;
            if (i == 3) h.events.get(3).inserted = h.inserted();
            if (i == 4) Collections.swap(h.events, 3, 4);
            assertEquals(SKIPPED, check(h, false));
            assertEquals(SKIPPED, check(h, true));
        }
        var partial = ScanHistory.load(path);
        partial.second().rows.set(2, new Row("user20", 20));
        assertEquals(REJECT, check(partial, false));
        assertEquals(SKIPPED, check(partial, true));
        assertEquals(List.of(), partial.difference().get("displaced"));
    }

    @Test
    void interleavingRequiresEveryNumberedAttemptAndProbe() throws Exception {
        var path = Path.of("benchmarks/regression/scan-interleave-shift/history.json");
        var plan = Files.readString(ROOT.resolve("interleave-late.json"));
        for (var bad : List.of(plan.replace("DBC", "BC"), plan.replace("scan/v5", "scan/v4"),
                plan.replace("user15", "user10"), plan.replace("\"rollbackCount\": 3", "\"rollbackCount\": 9"),
                plan.replace("\"insertAfterRollback\": 3", "\"insertAfterRollback\": 4"))) {
            assertNotEquals(plan, bad);
            assertThrows(IOException.class, () -> ScanPlan.parse(bad.getBytes()));
        }
        var valid = ScanHistory.load(path);
        assertNull(valid.incompleteReason());
        assertEquals(REJECT, check(valid, false));
        for (int i = 0; i < 10; i++) {
            var h = ScanHistory.load(path);
            if (i == 0) h.events.remove(5);
            if (i == 1) h.events.get(8).attempt = 1;
            if (i == 2) h.events.get(7).rows.set(0, h.events.get(2).updated);
            if (i == 3) h.events.get(8).target = h.events.get(2).updated;
            if (i == 4) h.probes().get(1).minField0 = 21L;
            if (i == 5) h.timing = new ScanHistory.Timing(3, 1);
            if (i == 6) h.events.get(3).inserted = h.events.get(2).updated;
            if (i == 7) h.events.get(8).vendor_code = 50200;
            if (i == 8) h.probes().get(0).complete = false;
            if (i == 9) h.events.get(h.events.size() - 3).attempt = 3;
            assertEquals(SKIPPED, check(h, false), "case " + i);
            assertEquals(SKIPPED, check(h, true), "case " + i);
        }
        var early = ScanHistory.load(Path.of("benchmarks/regression/scan-interleave-stable/history.json"));
        early.probes().get(0).rows = early.mutationWindow(false, false);
        assertEquals(REJECT, check(early, false));
        assertEquals(SKIPPED, check(early, true));
    }

    @Test
    void h2ObservesInsertOnlyAfterTheSelectedRollback() throws Exception {
        var config = new Properties();
        try (var stream = Files.newInputStream(ROOT.resolve("h2.properties"))) { config.load(stream); }
        for (String name : List.of("early", "late", "hidden")) {
            var plan = (ScanPlan) ExecutionPlan.load(ROOT.resolve("interleave-" + name + ".json"), null);
            assertEquals(4, plan.sessionCount());
            var root = Files.createDirectory(temp.resolve(name));
            plan.save(root.resolve("plan.json"));
            var capture = new ScanCollector().collect(root, config, plan, "plan.json");
            var h = ScanHistory.load(root.resolve((String) capture.get("history_path")));
            assertNull(h.incompleteReason());
            assertEquals(plan.timing(), h.timing);
            assertEquals(h.timing.getRollbackCount(), h.probes().size());
            for (var probe : h.probes()) {
                var expected = probe.attempt < h.timing.getInsertAfterRollback() ? h.snapshot() : h.mutationWindow(false, false);
                assertEquals(expected, probe.rows);
            }
            assertEquals(true, h.difference().get("matches_committed"));
            assertEquals(name.equals("hidden") ? ACCEPT : REJECT, check(h, false));
        }
    }

    @Test
    void retryMustProveRollbackAndFreshReadBeforeCommittedDelete() throws Exception {
        var path = Path.of("benchmarks/regression/scan-retry-transient/history.json");
        var plan = Files.readString(ROOT.resolve("retry-enter.json"));
        for (var bad : List.of(plan.replace("BC", "CB"), plan.replace("scan/v4", "scan/v3"),
                plan.replace("\"field0\": 25", "\"field0\": 10"))) {
            assertThrows(IOException.class, () -> ScanPlan.parse(bad.getBytes()));
        }
        var complete = ScanHistory.load(path);
        assertEquals(complete.first().rows, complete.third().rows);
        assertEquals(REJECT, check(complete, false));
        for (int i = 0; i < 11; i++) {
            var h = ScanHistory.load(path);
            if (i == 0) h.events.remove(4);
            if (i == 1) h.events.get(3).sql_state = "40001";
            if (i == 2) h.events.get(3).vendor_code = 50200;
            if (i == 3) h.events.get(3).affected_rows = 0;
            if (i == 4) h.events.get(7).rows.set(0, h.events.get(3).target);
            if (i == 5) h.events.get(8).affected_rows = 1;
            if (i == 6) h.events.get(8).target = h.events.get(2).updated;
            if (i == 7) h.events.get(9).deleted = h.events.get(3).target;
            if (i == 8) h.events.remove(10);
            if (i == 9) Collections.swap(h.events, 4, 5);
            if (i == 10) h.events.get(7).complete = false;
            assertEquals(SKIPPED, check(h, false));
            assertEquals(SKIPPED, check(h, true));
        }
    }

    @Test
    void h2SameKeyRetryPreservesTransientWindow() throws Exception {
        var config = new Properties();
        try (var stream = Files.newInputStream(ROOT.resolve("h2.properties"))) { config.load(stream); }
        var plan = (ScanPlan) ExecutionPlan.load(ROOT.resolve("retry-enter.json"), null);
        for (String level : List.of("READ_COMMITTED", "REPEATABLE_READ")) {
            config.setProperty(Config.DB_ISOLATION, "TRANSACTION_" + level);
            var root = Files.createDirectory(temp.resolve(level));
            plan.save(root.resolve("plan.json"));
            var capture = new ScanCollector().collect(root, config, plan, "plan.json");
            var h = ScanHistory.load(root.resolve((String) capture.get("history_path")));
            assertNull(h.incompleteReason());
            assertTrue(ScanHistory.lockTimeout(h.events.get(3), false));
            assertEquals(h.first().rows, h.third().rows);
            assertEquals(List.of(new Row("user10", 25)), h.events.get(7).rows);
            assertEquals(level.equals("READ_COMMITTED") ? REJECT : ACCEPT, check(h, false));
        }
    }

    @Test
    void validateMutationScheduleAndMiddleRead() throws Exception {
        var path = Path.of("benchmarks/regression/scan-mutate-cb/history.json");
        var plan = Files.readString(ROOT.resolve("mutate-bc.json"));
        for (var bad : List.of(plan.replace("BC", "BB"), plan.replace("user10", "user30"),
                plan.replace("\"field0\": 25", "\"field0\": 10"),
                plan.replace("scan/v3", "scan/v2"))) {
            assertThrows(IOException.class, () -> ScanPlan.parse(bad.getBytes()));
        }
        for (int i = 0; i < 6; i++) {
            var h = ScanHistory.load(path);
            if (i == 0) h.events.get(6).event = "c_commit";
            if (i == 1) h.events.get(2).affected_rows = 0;
            if (i == 2) h.events.get(3).deleted = new Row("user30", 31);
            if (i == 3) h.third().minField0 = 21L;
            if (i == 4) h.events.remove(5);
            if (i == 5) h.events.get(2).inserted = h.events.get(2).updated;
            assertEquals(SKIPPED, check(h, false));
            assertEquals(SKIPPED, check(h, true));
        }
        var h = ScanHistory.load(path);
        h.second().rows = h.mutationWindow(true, true); // not yet committed
        assertEquals(REJECT, check(h, false));
        assertEquals(SKIPPED, check(h, true));
        h.second().rows = h.intermediate();
        h.second().row_count = h.second().rows.size();
        assertEquals(REJECT, check(h, false)); // first and last still match
    }

    @Test
    void h2MutationCommitOrderChangesOnlyTheIntermediateWindow() throws Exception {
        var config = new Properties();
        try (var stream = Files.newInputStream(ROOT.resolve("h2.properties"))) { config.load(stream); }
        for (String name : List.of("bc", "cb", "out", "hidden")) {
            var plan = (ScanPlan) ExecutionPlan.load(ROOT.resolve("mutate-" + name + ".json"), null);
            for (String level : List.of("READ_COMMITTED", "REPEATABLE_READ")) {
                config.setProperty(Config.DB_ISOLATION, "TRANSACTION_" + level);
                var root = Files.createDirectory(temp.resolve(name + level));
                plan.save(root.resolve("plan.json"));
                var capture = new ScanCollector().collect(root, config, plan, "plan.json");
                var h = ScanHistory.load(root.resolve((String) capture.get("history_path")));
                assertNull(h.incompleteReason());
                assertEquals(!name.equals("cb"), h.updateFirst());
                boolean rc = level.equals("READ_COMMITTED");
                assertEquals(h.snapshot(), h.first().rows);
                assertEquals(rc ? h.intermediate() : h.snapshot(), h.second().rows);
                assertEquals(rc ? h.mutationWindow(true, true) : h.snapshot(), h.third().rows);
                assertEquals(rc && !name.equals("hidden") ? REJECT : ACCEPT, check(h, false));
                if (rc && name.equals("cb")) assertEquals(List.of(new Row("user20", 20), new Row("user40", 40)), h.second().rows);
            }
        }
    }

    @Test
    void h2FullAndShortWindowsAcrossCommits() throws Exception {
        var config = new Properties();
        try (var stream = Files.newInputStream(ROOT.resolve("h2.properties"))) { config.load(stream); }
        String url = "jdbc:h2:mem:" + UUID.randomUUID();
        config.setProperty(Config.DB_URL, url);
        try (var anchor = DriverManager.getConnection(url, "sa", ""); var ddl = anchor.createStatement()) {
            for (String name : List.of("shift", "start", "below", "beyond", "grow", "dual", "filtered", "hidden")) {
                var plan = (ScanPlan) ExecutionPlan.load(ROOT.resolve(name + ".json"), null);
                for (String level : List.of("READ_COMMITTED", "REPEATABLE_READ")) {
                    config.setProperty(Config.DB_ISOLATION, "TRANSACTION_" + level);
                    var root = Files.createDirectory(temp.resolve(name + level));
                    plan.save(root.resolve("plan.json"));
                    var capture = new ScanCollector().collect(root, config, plan, "plan.json");
                    var path = root.resolve((String) capture.get("history_path"));
                    assertEquals(HistoryFingerprint.sha256(path), capture.get("history_sha256"));
                    var h = ScanHistory.load(path);
                    assertNull(h.incompleteReason());
                    boolean rc = level.equals("READ_COMMITTED");
                    boolean changed = rc && List.of("shift", "start", "grow", "dual", "filtered").contains(name);
                    assertEquals(plan.sessionCount() == 3, h.dual());
                    if (h.dual()) {
                        assertEquals(plan.secondInsert(), h.secondInsert());
                        assertEquals(plan.minField0(), h.first().minField0);
                        assertEquals(3, ScanHistory.JSON.readTree(path.resolveSibling("capture.json").toFile()).get("committed").asInt());
                    }
                    if (name.equals("start")) {
                        assertEquals("user20", h.first().rows.get(0).getKey());
                        assertEquals(rc ? "user2" : "user20", h.second().rows.get(0).getKey());
                    }
                    assertEquals(h.snapshot(), h.first().rows);
                    assertEquals(rc ? h.afterInsert() : h.snapshot(), h.second().rows);
                    var added = name.equals("dual") ? List.of(plan.insert(), plan.secondInsert())
                            : List.of(name.equals("filtered") ? plan.secondInsert() : plan.insert());
                    assertEquals(changed ? added : List.of(), h.difference().get("added"));
                    var displaced = rc && name.equals("shift") ? List.of(new Row("user30", 30))
                            : rc && List.of("start", "filtered").contains(name) ? List.of(new Row("user40", 40))
                            : rc && name.equals("dual") ? List.of(new Row("user20", 20), new Row("user30", 30)) : List.of();
                    assertEquals(displaced, h.difference().get("displaced"));
                    assertEquals(changed ? REJECT : ACCEPT, check(h, false));
                }
            }
            try (var rs = ddl.executeQuery("SELECT table_name FROM information_schema.tables WHERE table_schema='DBTEST'")) {
                assertFalse(rs.next());
            }
        }
    }
}
