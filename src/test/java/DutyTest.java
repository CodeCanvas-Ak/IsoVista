import checker.IsolationLevel;
import checker.PolySI.PolySER;
import checker.result.CheckerRunner;
import checker.result.CheckerStatus;
import collector.DutyCollector;
import config.Config;
import generator.ExecutionPlan;
import generator.literature.DutyPlan;
import history.DutyHistory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import util.HistoryFingerprint;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class DutyTest {
    @TempDir Path temp;
    private static final Path ROOT = Path.of("benchmarks/doctor-duty");

    private DutyHistory fixture(String name) throws IOException {
        return DutyHistory.load(Path.of("benchmarks/regression/duty-" + name + "/history.json"));
    }

    @Test
    void plansBindRosterAndSchedule() throws Exception {
        var source = ROOT.resolve("skew.json");
        var bytes = Files.readAllBytes(source);
        assertArrayEquals(bytes, ExecutionPlan.load(source, HistoryFingerprint.sha256(source)).bytes());
        assertThrows(IOException.class, () -> ExecutionPlan.load(source, "a".repeat(64)));
        String text = Files.readString(source);
        for (String bad : List.of(text.replace("concurrent", "unknown"), text.replace("2", "1"),
                text.replace("2", "2.5"), text + "{}")) {
            assertThrows(IOException.class, () -> DutyPlan.parse(bad.getBytes()));
        }
    }

    @Test
    void spareDoctorPreservesCoverageEvenWithMutualDependencies() throws Exception {
        var two = fixture("skew");
        var three = fixture("spare");
        assertNull(two.incompleteReason());
        assertNull(three.incompleteReason());
        assertEquals(false, two.difference().get("covered"));
        assertEquals(true, three.difference().get("covered"));
        assertEquals(List.of(2, 3), three.difference().get("seen_by_a"));
        assertEquals(List.of(1, 3), three.difference().get("seen_by_b"));
        assertEquals(List.of(3), three.difference().get("final_on_duty"));
    }

    private void skipped(DutyHistory h) {
        var config = new Properties();
        config.setProperty(Config.CHECKER_ISOLATION, "SERIALIZABLE");
        var result = CheckerRunner.runPredicate(new PolySER<>(config), IsolationLevel.SERIALIZABLE,
                "POLYSI_SERIALIZABLE", h, "fixture", 0, temp);
        assertEquals(CheckerStatus.SKIPPED, result.getStatus());
        assertFalse(Files.exists(temp.resolve("duty_versions.txt")));
    }

    @Test
    void unknownEffectsOrCommitCannotReachSolver() throws Exception {
        var h = fixture("skew");
        h.step("a_update").affected = 0;
        skipped(h);
        h = fixture("skew");
        h.step("b_count").count = 0;
        skipped(h);
        h = fixture("skew");
        h.step("b_count").onDuty = List.of(2);
        skipped(h);
        h = fixture("serial");
        h.step("b_end").outcome = "committed";
        skipped(h);
        h = fixture("abort");
        h.step("b_end").sqlState = "08006";
        skipped(h);
        h = fixture("abort");
        h.step("final").reserve = List.of(1, 2);
        skipped(h);
        h = fixture("skew");
        h.events.remove(5);
        skipped(h);
    }

    @Test
    void retriesRequireACompleteFreshAttemptAndConfirmedAbort() throws Exception {
        var h = fixture("retry");
        assertNull(h.incompleteReason());
        assertEquals(List.of(3), h.step("a_count").onDuty);
        assertEquals(2, h.step("a_end").attempt);
        h.events.get(5).sqlState = "40003";
        skipped(h);
        h = fixture("retry");
        h.step("a_count").attempt = 1;
        skipped(h);
        h = fixture("retry");
        h.step("a_count").count = 2;
        h.step("a_count").onDuty = List.of(2, 3);
        skipped(h);
        h = fixture("retry");
        h.events.remove(7);
        skipped(h);
        h = fixture("retry");
        h.events.get(5).outcome = DutyHistory.COMMIT;
        h.events.get(5).sqlState = null;
        skipped(h);
    }

    @Test
    void nativeYdbAbortRequiresAnUnambiguousStatusAndFreshRead() throws Exception {
        var h = fixture("ydb-retry");
        assertNull(h.incompleteReason());
        assertEquals(List.of(), h.difference().get("seen_by_b"));
        assertEquals(List.of(2), h.difference().get("final_on_duty"));
        var failed = h.events.get(6);
        failed.errorCode = 400170;
        skipped(h);
        failed.errorCode = null;
        skipped(h);
        failed.errorCode = 400040;
        failed.sqlState = "40001";
        skipped(h);
        h = fixture("ydb-retry");
        h.step("b_count").onDuty = List.of(1);
        h.step("b_count").count = 1;
        skipped(h);
        h = fixture("ydb-retry");
        var mixed = DutyHistory.Event.end("b_update", DutyHistory.ABORT, "40001");
        mixed.attempt = 2;
        for (var event : h.events) {
            if (Integer.valueOf(2).equals(event.attempt)) event.attempt = 3;
        }
        h.events.add(7, mixed);
        skipped(h);
        mixed.outcome = DutyHistory.YDB_ABORT;
        mixed.sqlState = null;
        mixed.errorCode = 400040;
        assertNull(h.incompleteReason());
    }

    @Test
    void failedYsqlCountIsDistinctFromZeroOnRetry() throws Exception {
        var h = fixture("read-retry");
        assertNull(h.incompleteReason());
        var failed = h.events.get(5);
        assertEquals("b_count", failed.event);
        assertNull(failed.count);
        assertNull(failed.onDuty);
        assertEquals(2, h.step("b_count").attempt);
        assertEquals(0, h.step("b_count").count);
        assertEquals(DutyHistory.ROLLBACK, h.step("b_end").outcome);
        failed.count = 0;
        skipped(h);
    }

    @Test
    void oceanBaseRestrictsSerializableToConcurrentDutyPlans() throws Exception {
        assertTrue(DutyCollector.dutyOnly("OCEANBASE"));
        var config = new Properties();
        config.setProperty(Config.DB_TYPE, "OCEANBASE");
        config.setProperty(Config.DB_ISOLATION, "TRANSACTION_SERIALIZATION");
        var plan = (DutyPlan) ExecutionPlan.load(ROOT.resolve("staggered.json"), null);
        assertThrows(IllegalArgumentException.class,
                () -> new DutyCollector().collect(temp, config, plan, "plan.json"));
        assertFalse(Files.exists(temp.resolve("captures")));
    }

    @Test
    void ysqlRejectsSerializableBeforeConnection() throws Exception {
        assertTrue(DutyCollector.dutyOnly("YUGABYTEDB"));
        var config = new Properties();
        config.setProperty(Config.DB_TYPE, "YUGABYTEDB");
        config.setProperty(Config.DB_ISOLATION, "TRANSACTION_SERIALIZATION");
        var plan = (DutyPlan) ExecutionPlan.load(ROOT.resolve("skew.json"), null);
        assertThrows(IllegalArgumentException.class,
                () -> new DutyCollector().collect(temp, config, plan, "plan.json"));
        assertFalse(Files.exists(temp.resolve("captures")));
    }

    @Test
    void tidbStrategiesRequireRepeatableRead() throws Exception {
        var plan = (DutyPlan) ExecutionPlan.load(ROOT.resolve("skew.json"), null);
        for (String product : List.of("TIDB-OPTIMISTIC", "TIDB-PESSIMISTIC")) {
            var config = new Properties();
            config.setProperty(Config.DB_TYPE, product);
            for (String level : List.of("TRANSACTION_READ_COMMITTED", "TRANSACTION_SERIALIZATION")) {
                config.setProperty(Config.DB_ISOLATION, level);
                assertThrows(IllegalArgumentException.class,
                        () -> new DutyCollector().collect(temp, config, plan, "plan.json"));
            }
        }
    }

    @Test
    void cockroachRejectsUnverifiedIsolationBeforeOpeningAConnection() throws Exception {
        var config = new Properties();
        config.setProperty(Config.DB_TYPE, "COCKROACHDB");
        var plan = (DutyPlan) ExecutionPlan.load(ROOT.resolve("skew.json"), null);
        for (var level : List.of("TRANSACTION_READ_COMMITTED", "TRANSACTION_REPEATABLE_READ")) {
            config.setProperty(Config.DB_ISOLATION, level);
            assertThrows(IllegalArgumentException.class,
                    () -> new DutyCollector().collect(temp, config, plan, "plan.json"));
        }
        assertFalse(Files.exists(temp.resolve("captures")));
    }

    @Test
    void deadlockNeedsVendorEvidenceAndNoFabricatedCount() throws Exception {
        var h = fixture("deadlock");
        assertNull(h.incompleteReason());
        assertNull(h.difference().get("seen_by_b"));
        assertEquals(List.of(2), h.difference().get("final_on_duty"));
        java.util.Collections.swap(h.events, 3, 4);
        assertNull(h.incompleteReason());
        h.step("b_count").count = 0;
        skipped(h);
        h = fixture("deadlock");
        h.step("b_count").errorCode = 1205;
        skipped(h);
        h = fixture("deadlock");
        h.step("b_count").sqlState = "HY000";
        skipped(h);
        h = fixture("deadlock");
        h.step("b_end").outcome = "committed";
        skipped(h);
    }

    @Test
    void supportsEitherDeadlockVictim() throws Exception {
        var h = fixture("deadlock");
        h.events.set(3, DutyHistory.Event.deadlock("a_count"));
        h.events.set(4, DutyHistory.Event.count("b_count", 1, List.of(1)));
        h.events.set(5, DutyHistory.Event.end("a_end", DutyHistory.DEADLOCK, "40001"));
        h.events.set(6, DutyHistory.Event.end("b_end", DutyHistory.COMMIT, null));
        h.events.set(7, DutyHistory.Event.roster("final", h.input(), List.of(1), List.of(2)));
        assertNull(h.incompleteReason());
        assertNull(h.difference().get("seen_by_a"));
        assertEquals(List.of(1), h.difference().get("seen_by_b"));
    }

    @Test
    void jdbcDistinguishesRollbackAndCommitAndCleansUp() throws Exception {
        var config = new Properties();
        try (var in = Files.newInputStream(ROOT.resolve("h2.properties"))) { config.load(in); }
        var url = "jdbc:h2:mem:" + UUID.randomUUID();
        config.setProperty(Config.DB_URL, url);
        try (var anchor = DriverManager.getConnection(url, "sa", ""); var ddl = anchor.createStatement()) {
            for (var name : List.of("skew", "serial", "spare", "staggered", "serial-spare")) {
                var plan = (DutyPlan) ExecutionPlan.load(ROOT.resolve(name + ".json"), null);
                for (String level : List.of("READ_COMMITTED", "REPEATABLE_READ", "SERIALIZATION")) {
                    config.setProperty(Config.DB_ISOLATION, "TRANSACTION_" + level);
                    var root = Files.createDirectory(temp.resolve(name + level));
                    plan.save(root.resolve("plan.json"));
                    var collector = new DutyCollector();
                    if (level.equals("SERIALIZATION") && !plan.input().getSchedule().equals("concurrent")) {
                        assertThrows(IllegalArgumentException.class, () -> collector.collect(root, config, plan, "plan.json"));
                        continue;
                    }
                    var capture = collector.collect(root, config, plan, "plan.json");
                    var path = root.resolve((String) capture.get("history_path"));
                    assertEquals(HistoryFingerprint.sha256(path), capture.get("history_sha256"));
                    var h = DutyHistory.load(path);
                    assertNull(h.incompleteReason());
                    boolean rollback = name.equals("serial") || (name.equals("staggered") && level.equals("READ_COMMITTED"));
                    assertEquals(rollback ? "rolled_back" : "committed", h.step("b_end").outcome);
                    assertEquals(rollback || plan.input().getDoctors() == 3, h.difference().get("covered"));
                    var summary = DutyHistory.JSON.readTree(path.resolveSibling("capture.json").toFile());
                    assertEquals(rollback ? 1 : 2, summary.get("committed").asInt());
                    assertEquals(h.step("b_end").outcome, summary.get("outcomes").get("B").asText());
                }
            }
            try (var rs = ddl.executeQuery("SELECT table_name FROM information_schema.tables WHERE table_schema='DBTEST'")) {
                assertFalse(rs.next());
            }
        }
    }
}
