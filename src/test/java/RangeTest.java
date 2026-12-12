import checker.IsolationLevel;
import checker.RangeSnapshot;
import checker.Viper.Viper;
import checker.result.CheckerResult;
import checker.result.CheckerRunner;
import checker.result.CheckerStatus;
import collector.RangeCollector;
import config.Config;
import generator.ExecutionPlan;
import generator.RangePlan;
import history.RangeHistory;
import history.RangeHistory.Row;
import history.serializer.ViperHistorySerializer;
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

class RangeTest {
    @TempDir Path temp;
    private static final Path ROOT = Path.of("benchmarks/range");

    private RangeHistory fixture(String name) throws IOException {
        return RangeHistory.load(Path.of("benchmarks/regression/range-" + name + "/history.json"));
    }

    private CheckerResult verify(RangeHistory history, boolean viper) {
        return CheckerRunner.runRange(viper ? new Viper<>(new Properties()) : new RangeSnapshot(new Properties()),
                IsolationLevel.SNAPSHOT_ISOLATION, viper ? "VIPER_SNAPSHOT_ISOLATION" : "RANGE_SNAPSHOT_ISOLATION",
                history, "test", 5000);
    }

    @Test
    void fixedObservationsDistinguishPredicateAbsenceFromPointReads() throws Exception {
        for (var name : List.of("stable", "outside")) {
            assertEquals(CheckerStatus.ACCEPT, verify(fixture(name), false).getStatus());
        }
        var phantom = fixture("phantom");
        assertEquals(CheckerStatus.REJECT, verify(phantom, false).getStatus());
        assertEquals(List.of(new Row(20, 201)), phantom.difference().get("added"));
        assertEquals(List.of(new Row(10, 101), new Row(30, 301)), phantom.initialMatches());
        var omitted = fixture("omitted");
        assertEquals(omitted.first().rows, omitted.second().rows);
        assertEquals(CheckerStatus.REJECT, verify(omitted, false).getStatus());
        assertEquals(CheckerStatus.SKIPPED, verify(omitted, true).getStatus());
        assertThrows(IOException.class, () -> ViperHistorySerializer.serializeRange(omitted, temp));
    }

    @Test
    void emptyInitialRangeAndInclusiveBoundaryInsertAreCheckable() throws Exception {
        var h = fixture("phantom");
        h.first().lower = h.first().upper = h.second().lower = h.second().upper = 20L;
        h.first().rows = List.of();
        h.first().row_count = 0;
        h.second().rows = List.of(h.insert().inserted);
        h.second().row_count = 1;
        assertNull(h.incompleteReason());
        assertNull(h.viperLimitation());
        assertEquals(CheckerStatus.REJECT, verify(h, false).getStatus());
        h.second().rows = List.of();
        h.second().row_count = 0;
        assertEquals(CheckerStatus.ACCEPT, verify(h, false).getStatus());
    }

    @Test
    void incompleteEvidenceSkipsBothCheckersWithoutLaunchingPython() throws Exception {
        var h = RangeHistory.load(ROOT.resolve("fixtures/incomplete.json"));
        for (boolean viper : List.of(true, false)) {
            var result = verify(h, viper);
            assertEquals(CheckerStatus.SKIPPED, result.getStatus());
            assertTrue(result.getSkippedReason().contains("a_read_2"));
        }
        h.second().complete = true;
        h.second().upper++;
        assertEquals(CheckerStatus.SKIPPED, verify(h, false).getStatus());
        h.second().upper--;
        h.insert().affected_rows = 0;
        assertEquals(CheckerStatus.SKIPPED, verify(h, false).getStatus());
        h.insert().affected_rows = 1;
        h.first().row_count = 0;
        assertEquals(CheckerStatus.SKIPPED, verify(h, true).getStatus());
        h.first().row_count = 2;
        h.events.remove(3);
        assertEquals(CheckerStatus.SKIPPED, verify(h, false).getStatus());
    }

    @Test
    void viperUsesGlobalPreloadTwoRealScansAndFreshWrite() throws Exception {
        ViperHistorySerializer.serializeRange(fixture("phantom"), temp);
        var init = RangeHistory.JSON.readTree(temp.resolve("J0.log").toFile());
        var reads = RangeHistory.JSON.readTree(temp.resolve("J1.log").toFile()).get("value");
        assertTrue(init.get("isInitial").asBoolean());
        assertEquals(4, init.at("/value/0/3").size());
        assertEquals(2, reads.size());
        assertEquals("range", reads.at("/0/0").asText());
        assertEquals(10, reads.at("/0/1").asInt());
        assertEquals(30, reads.at("/0/2").asInt());
        assertEquals(2, reads.at("/0/3").size());
        assertEquals(3, reads.at("/1/3").size());
        assertEquals("[\"w\",20,201,true]", RangeHistory.JSON.readTree(temp.resolve("J2.log").toFile())
                .at("/value/0").toString());
    }

    @Test
    void rejectsMalformedPlansBeforeJdbc() throws Exception {
        Path path = ROOT.resolve("inside.json");
        String json = Files.readString(path);
        for (String bad : List.of(json.replace("\"lower\": 10", "\"lower\": 31"),
                json.replace("\"id\": 20", "\"id\": 30"), json.replace("\"id\": 5", "\"id\": 6.9"),
                json.replace("\"id\": 5", "\"id\": null"), json.replace("\"val\": 51", "\"val\": \"51\""),
                json.replace("\"id\": 5", "\"id\": 9, \"id\": 5"), json + "{}")) {
            assertNotEquals(json, bad);
            assertThrows(IOException.class, () -> RangePlan.parse(bad.getBytes()));
        }
        assertThrows(IOException.class, () -> ExecutionPlan.load(path, "0".repeat(64)));
    }

    @Test
    void incompleteCaptureCannotBeImportedEvenIfHistoryBytesWereWritten() throws Exception {
        Path path = temp.resolve("history.json");
        Files.copy(Path.of("benchmarks/regression/range-stable/history.json"), path);
        Files.createFile(temp.resolve("incomplete"));
        var config = new Properties();
        config.setProperty(Config.HISTORY_TYPE, "range");
        config.setProperty(Config.HISTORY_PATH, path.toString());
        assertThrows(IOException.class, () -> Main.snapshotHistory(config, temp));
        assertFalse(Files.exists(temp.resolve("history_source.json")));
    }

    @Test
    void h2CapturesConfirmedInterleavingAndDropsOnlyItsOwnTable() throws Exception {
        var config = new Properties();
        config.setProperty(Config.DB_TYPE, "H2");
        config.setProperty(Config.DB_URL, "jdbc:h2:mem:" + UUID.randomUUID());
        config.setProperty(Config.DB_USERNAME, "sa");
        config.setProperty(Config.DB_PASSWORD, "");
        config.setProperty(Config.DB_ISOLATION, "TRANSACTION_READ_COMMITTED");
        try (var anchor = DriverManager.getConnection(config.getProperty(Config.DB_URL), "sa", "");
             var statement = anchor.createStatement()) {
            statement.execute("CREATE SCHEMA dbtest");
            statement.execute("CREATE TABLE dbtest.kept (id BIGINT)");
            for (String name : List.of("inside", "outside")) {
                var path = ROOT.resolve(name + ".json");
                var plan = (RangePlan) ExecutionPlan.load(path, HistoryFingerprint.sha256(path));
                var directory = Files.createDirectory(temp.resolve(name));
                plan.save(directory.resolve("plan.json"));
                var info = new RangeCollector().collect(directory, config, plan, "plan.json");
                Path history = directory.resolve((String) info.get("history_path"));
                assertEquals(HistoryFingerprint.sha256(history), info.get("history_sha256"));
                assertEquals(6, Files.readAllLines(history.resolveSibling("trace.jsonl")).size());
                assertFalse(Files.exists(history.resolveSibling("incomplete")));
                assertEquals("inside".equals(name) ? CheckerStatus.REJECT : CheckerStatus.ACCEPT,
                        verify(RangeHistory.load(history), false).getStatus());
            }
            try (var rows = statement.executeQuery("SELECT table_name FROM information_schema.tables "
                    + "WHERE table_schema='DBTEST'")) {
                assertTrue(rows.next());
                assertEquals("KEPT", rows.getString(1));
                assertFalse(rows.next());
            }
        }
    }
}
