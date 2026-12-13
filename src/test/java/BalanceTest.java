import checker.BalanceSnapshot;
import checker.IsolationLevel;
import checker.PolySI.PolySI;
import checker.result.CheckerRunner;
import checker.result.CheckerStatus;
import collector.BalanceCollector;
import config.Config;
import generator.ExecutionPlan;
import generator.smallbank.BalancePlan;
import history.BalanceHistory;
import history.BalanceHistory.Row;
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

import static checker.result.CheckerStatus.*;
import static org.junit.jupiter.api.Assertions.*;

class BalanceTest {
    @TempDir Path temp;
    private static final Path ROOT = Path.of("benchmarks/smallbank-balance");

    private BalanceHistory fixture(String name) throws IOException {
        return BalanceHistory.load(Path.of("benchmarks/regression/balance-" + name + "/history.json"));
    }

    private CheckerStatus check(BalanceHistory h, boolean poly) {
        var config = new Properties();
        config.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        return CheckerRunner.runPredicate(poly ? new PolySI<>(config) : new BalanceSnapshot(config),
                IsolationLevel.SNAPSHOT_ISOLATION, poly ? "SNAPSHOT_ISOLATION" : "BALANCE_SNAPSHOT_ISOLATION",
                h, "fixture", 0, temp).getStatus();
    }

    @Test
    void validatesNamesParticipantsAndHash() throws Exception {
        var file = ROOT.resolve("pair.json");
        var plan = ExecutionPlan.load(file, HistoryFingerprint.sha256(file));
        assertArrayEquals(Files.readAllBytes(file), plan.bytes());
        assertThrows(IOException.class, () -> ExecutionPlan.load(file, "0".repeat(64)));
        String json = Files.readString(file);
        for (String bad : List.of(json.replace("bob", "alice"), json.replace("alice", "unknown"),
                json.replace("pair", "other"), json.replace("alice", "dave"), json + "{}")) {
            assertNotEquals(json, bad);
            assertThrows(IOException.class, () -> BalancePlan.parse(bad.getBytes()));
        }
    }

    @Test
    void amountsAndVersionsHaveSeparateMeaning() throws Exception {
        var split = fixture("split");
        assertEquals(1000L, split.difference().get("balance_cents"));
        assertEquals(1200L, split.difference().get("before_cents"));
        assertEquals(0L, split.difference().get("after_cents"));
        assertEquals(REJECT, check(split, false));
        var h = fixture("pair");
        assertEquals(h.first().totalCents, h.second().totalCents);
        assertEquals(REJECT, check(h, false));
        h.second().rows.set(0, new Row(1, "alice", "savings", 0, 0));
        assertEquals(REJECT, check(h, false));
        assertEquals(SKIPPED, check(h, true));
        h = fixture("stable");
        h.second().totalCents++;
        assertEquals(REJECT, check(h, false));
        assertEquals(SKIPPED, check(h, true));
        h = fixture("pair");
        h.second().rows = h.first().rows = List.of(h.first().rows.get(0));
        h.first().rowCount = h.second().rowCount = 1;
        h.first().totalCents = h.second().totalCents = 1000L;
        assertEquals(REJECT, check(h, false));
        assertEquals(SKIPPED, check(h, true));
    }

    @Test
    void requireConfirmedWriterAndCompleteEvidence() throws Exception {
        for (boolean poly : List.of(false, true)) {
            var h = fixture("stable");
            h.second().complete = false;
            assertEquals(SKIPPED, check(h, poly));
            h = fixture("stable");
            h.writer().affected = 2;
            assertEquals(SKIPPED, check(h, poly));
            h = fixture("stable");
            h.writer().updates.set(2, new Row(2, "bob", "checking", 1599, 1));
            assertEquals(SKIPPED, check(h, poly));
            h = fixture("stable");
            h.events.remove(3);
            assertEquals(SKIPPED, check(h, poly));
            h = fixture("stable");
            h.initial().rows.remove(7);
            assertEquals(SKIPPED, check(h, poly));
        }
        assertFalse(Files.exists(temp.resolve("balance_versions.txt")));
    }

    @Test
    void h2SplitAndJoinedReadsAcrossCommit() throws Exception {
        var config = new Properties();
        try (var in = Files.newInputStream(ROOT.resolve("h2.properties"))) { config.load(in); }
        String url = "jdbc:h2:mem:" + UUID.randomUUID();
        config.setProperty(Config.DB_URL, url);
        try (var anchor = DriverManager.getConnection(url, "sa", ""); var ddl = anchor.createStatement()) {
            for (String name : List.of("split", "pair", "reverse", "outside")) {
                var plan = (BalancePlan) ExecutionPlan.load(ROOT.resolve(name + ".json"), null);
                for (String level : List.of("READ_COMMITTED", "REPEATABLE_READ")) {
                    config.setProperty(Config.DB_ISOLATION, "TRANSACTION_" + level);
                    var root = Files.createDirectory(temp.resolve(name + level));
                    plan.save(root.resolve("plan.json"));
                    var capture = new BalanceCollector().collect(root, config, plan, "plan.json");
                    var path = root.resolve((String) capture.get("history_path"));
                    assertEquals(HistoryFingerprint.sha256(path), capture.get("history_sha256"));
                    var h = BalanceHistory.load(path);
                    assertNull(h.incompleteReason());
                    boolean split = name.equals("split");
                    boolean changed = split || (level.equals("READ_COMMITTED") && !name.equals("outside"));
                    assertEquals(h.expected(false, false), h.first().rows);
                    assertEquals(h.expected(true, changed), h.second().rows);
                    if (split) assertEquals(1000L, h.difference().get("balance_cents"));
                    else assertEquals(3600L, h.second().totalCents);
                    assertEquals(changed ? REJECT : ACCEPT, check(h, false));
                    var file = path.resolveSibling("capture.json");
                    var summary = BalanceHistory.JSON.readTree(file.toFile());
                    assertEquals(12000, summary.get("final_cents").asLong());
                    assertEquals(8, summary.get("final_balances").size());
                }
            }
            try (var rs = ddl.executeQuery("SELECT table_name FROM information_schema.tables WHERE table_schema='DBTEST'")) {
                assertFalse(rs.next());
            }
        }
    }
}
