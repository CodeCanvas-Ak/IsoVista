package collector;

import collector.H2.H2Collector;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import config.Config;
import generator.ExecutionPlan;
import generator.smallbank.SmallBankPlan;
import history.loader.TextHistoryLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import util.HistoryFingerprint;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class SmallBankTest {
    private static final Path DEFAULT = Path.of("benchmarks/workloads/smallbank/plan.json");
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path root;

    private JsonNode capture(SmallBankPlan plan) throws IOException {
        var props = new Properties();
        props.setProperty(Config.DB_TYPE, "H2");
        props.setProperty(Config.DB_ISOLATION, "TRANSACTION_READ_COMMITTED");
        props.setProperty(Config.DB_URL, "jdbc:h2:mem:" + UUID.randomUUID());
        props.setProperty(Config.DB_USERNAME, "sa");
        props.setProperty(Config.DB_PASSWORD, "");
        plan.applyTo(props);
        var pending = plan.newHistory();
        var collector = new H2Collector(props);
        try (var capture = new Capture(root, "c", "plan.json", plan.save(root.resolve("plan.json")),
                props, pending, null, true)) {
            collector.setCapture(capture);
            collector.setBank(plan);
            capture.publish(collector.collect(pending));
        } finally {
            collector.close();
        }
        return JSON.readTree(root.resolve("captures/c/capture.json").toFile());
    }

    @Test
    void reconcilesAllFiveTransactionsAndExcludesRolledBackVersions() throws Exception {
        var plan = (SmallBankPlan) ExecutionPlan.load(DEFAULT, HistoryFingerprint.sha256(DEFAULT));
        var report = capture(plan);
        assertArrayEquals(Files.readAllBytes(DEFAULT), Files.readAllBytes(root.resolve("plan.json")));
        assertEquals(9, report.get("planned").asInt());
        assertEquals(8, report.get("committed").asInt());
        assertEquals("aborted", report.at("/outcomes/6").asText());
        var ledger = report.get("smallbank");
        assertEquals(3700, ledger.get("actual_total_cents").asInt());
        assertEquals(2000, ledger.at("/committed/1/balance_cents").asInt());
        assertEquals(0, ledger.at("/committed/5/balance_cents").asInt(-1));
        assertEquals(100, ledger.at("/committed/7/penalty_cents").asInt());
        assertEquals(0, ledger.at("/committed/8/penalty_cents").asInt(-1));
        assertEquals(2900, ledger.at("/final_rows/4/cents").asInt());
        assertEquals(-1200, ledger.at("/final_rows/6/cents").asInt());
        assertEquals(7, ledger.at("/final_rows/6/version").asInt());
        var trace = Files.readString(root.resolve("captures/c/trace.jsonl"));
        assertTrue(trace.contains("\"error_type\":\"InsufficientSavings\""));
        assertTrue(trace.contains("\"cents\":-1200"));
        var history = new TextHistoryLoader().loadHistory(root.resolve("captures/c/history.txt").toString());
        assertNull(history.getTransaction(6));
        assertEquals(7L, history.getTransaction(7).getOps().get(2).getValue());
        assertNull(plan.newHistory().getTransaction(1).getOps().get(0).getValue());
    }

    @Test
    void equalBalancesHaveDistinctVersionsAndExactFundsAvoidPenalty() throws IOException {
        var json = JSON.createObjectNode().put("template", SmallBankPlan.TEMPLATE)
                .put("accounts", 1).put("initialCents", 1000);
        var session = json.putArray("sessions").addArray();
        session.addObject().put("type", "TRANSACT_SAVINGS").put("account", 1).put("cents", -1000);
        session.addObject().put("type", "TRANSACT_SAVINGS").put("account", 1).put("cents", 1000);
        session.addObject().put("type", "WRITE_CHECK").put("account", 1).put("cents", 2000);
        var ledger = capture(SmallBankPlan.parse(JSON.writeValueAsBytes(json))).get("smallbank");
        assertEquals(1000, ledger.at("/final_rows/1/cents").asInt());
        assertEquals(2, ledger.at("/final_rows/1/version").asInt());
        assertEquals(-1000, ledger.at("/final_rows/2/cents").asInt());
        assertEquals(0, ledger.at("/committed/3/penalty_cents").asInt(-1));
    }

    @Test
    void invalidInputsFailOffline() throws IOException {
        String source = Files.readString(DEFAULT);
        assertThrows(IOException.class, () -> ExecutionPlan.load(DEFAULT, "0".repeat(64)));
        for (var bad : List.of(source.replace("\"target\": 2", "\"target\": 1"),
                source.replace("\"account\": 3", "\"account\": 4"),
                source.replace("\"cents\": 250", "\"cents\": -1"),
                source.replace("2100", "1.5"), source.replace("2100", "\"2100\""),
                source.replace("BALANCE", "TRANSFER"), source.replace("1000", "-1"),
                source.replace("\"accounts\": 3", "\"accounts\": 1, \"accounts\": 3"),
                source.replace("smallbank/v1", "smallbank/v2"))) {
            assertNotEquals(source, bad);
            assertThrows(IOException.class, () -> SmallBankPlan.parse(bad.getBytes()));
        }
    }
}
