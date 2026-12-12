import checker.IsolationLevel;
import checker.PolySI.PolySI;
import checker.StockSnapshot;
import checker.result.CheckerRunner;
import checker.result.CheckerStatus;
import collector.StockLevelCollector;
import config.Config;
import generator.ExecutionPlan;
import generator.tpcc.StockLevelPlan;
import history.StockLevelHistory;
import history.StockLevelHistory.Stock;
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

class StockLevelTest {
    @TempDir Path temp;
    private static final Path ROOT = Path.of("benchmarks/stock-level");

    private StockLevelHistory stable() throws IOException {
        return StockLevelHistory.load(Path.of("benchmarks/regression/stock-stable/history.json"));
    }

    private CheckerStatus check(StockLevelHistory history, boolean poly) {
        var config = new Properties();
        config.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        return CheckerRunner.runPredicate(poly ? new PolySI<>(config) : new StockSnapshot(config),
                IsolationLevel.SNAPSHOT_ISOLATION, poly ? "SNAPSHOT_ISOLATION" : "STOCK_SNAPSHOT_ISOLATION",
                history, "fixture", 0, temp).getStatus();
    }

    @Test
    void supportsOnlyValidReproducibleInputs() throws Exception {
        var path = ROOT.resolve("swap.json");
        var plan = ExecutionPlan.load(path, HistoryFingerprint.sha256(path));
        assertArrayEquals(Files.readAllBytes(path), plan.bytes());
        assertThrows(IOException.class, () -> ExecutionPlan.load(path, "0".repeat(64)));
        String json = Files.readString(path);
        for (String bad : List.of(json.replace("\"threshold\": 15", "\"threshold\": 21"),
                json.replace("\"item\": 12", "\"item\": 11"), json.replace("\"version\": 1", "\"version\": 0"),
                json.replace("\"district\": 2", "\"district\": 2.2"), json.replace("\"item\": 12", "\"item\": 19"),
                json.replace("\"quantity\": 15", "\"quantity\": null"), json + "{}")) {
            assertNotEquals(json, bad);
            assertThrows(IOException.class, () -> StockLevelPlan.parse(bad.getBytes()));
        }
    }

    @Test
    void completeDisagreementsCannotBeHiddenByEqualCountsOrEqualReads() throws Exception {
        var h = stable();
        assertEquals(List.of(11, 21), h.expected().lowItems);
        assertEquals(100, h.expected().lines.size());
        assertEquals(7, h.expected().stocks.size());
        h.first().lowItems = h.second().lowItems = List.of(12, 21);
        assertEquals(REJECT, check(h, false));
        assertEquals(SKIPPED, check(h, true));
        h = stable();
        h.second().stocks.set(0, new Stock(1, 11, 14, 1));
        assertEquals(REJECT, check(h, false));
        assertEquals(SKIPPED, check(h, true));
        h = stable();
        h.second().lines.remove(0);
        h.second().lineCount--;
        assertEquals(REJECT, check(h, false));
        assertEquals(SKIPPED, check(h, true));
    }

    @Test
    void missingEvidenceAndUnconfirmedCommitSkipWithoutProjection() throws Exception {
        for (boolean poly : List.of(true, false)) {
            var h = stable();
            h.second().complete = false;
            assertEquals(SKIPPED, check(h, poly));
            h = stable();
            h.events.get(2).affected = 1;
            assertEquals(SKIPPED, check(h, poly));
            h = stable();
            h.initial().stocks.remove(0);
            h.initial().stockCount--;
            assertEquals(SKIPPED, check(h, poly));
            h = stable();
            h.events.remove(3);
            assertEquals(SKIPPED, check(h, poly));
        }
        assertFalse(Files.exists(temp.resolve("stock_versions.txt")));
    }

    @Test
    void h2SwapChangesIdentitiesOnlyAtRcAndOutsideUpdateHasNoEffect() throws Exception {
        var config = new Properties();
        try (var stream = Files.newInputStream(ROOT.resolve("h2.properties"))) { config.load(stream); }
        String url = "jdbc:h2:mem:" + UUID.randomUUID();
        config.setProperty(Config.DB_URL, url);
        try (var anchor = DriverManager.getConnection(url, "sa", ""); var ddl = anchor.createStatement()) {
            ddl.execute("CREATE SCHEMA dbtest");
            ddl.execute("CREATE TABLE dbtest.kept(id INT)");
            for (String name : List.of("swap", "outside")) {
                var plan = (StockLevelPlan) ExecutionPlan.load(ROOT.resolve(name + ".json"), null);
                for (String level : List.of("READ_COMMITTED", "REPEATABLE_READ")) {
                    config.setProperty(Config.DB_ISOLATION, "TRANSACTION_" + level);
                    var root = Files.createDirectory(temp.resolve(name + level));
                    plan.save(root.resolve("plan.json"));
                    var capture = new StockLevelCollector().collect(root, config, plan, "plan.json");
                    var path = root.resolve((String) capture.get("history_path"));
                    assertEquals(HistoryFingerprint.sha256(path), capture.get("history_sha256"));
                    var h = StockLevelHistory.load(path);
                    assertNull(h.incompleteReason());
                    boolean changed = name.equals("swap") && level.equals("READ_COMMITTED");
                    assertEquals(2, h.first().lowStock);
                    assertEquals(2, h.second().lowStock);
                    assertEquals(List.of(11, 21), h.first().lowItems);
                    assertEquals(changed ? List.of(12, 21) : List.of(11, 21), h.second().lowItems);
                    assertEquals(changed ? List.of(11) : List.of(), h.difference().get("removed"));
                    assertEquals(changed ? REJECT : ACCEPT, check(h, false));
                }
            }
            try (var rs = ddl.executeQuery("SELECT table_name FROM information_schema.tables WHERE table_schema='DBTEST'")) {
                assertTrue(rs.next());
                assertEquals("KEPT", rs.getString(1));
                assertFalse(rs.next());
            }
        }
    }
}
