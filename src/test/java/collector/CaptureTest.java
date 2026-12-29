package collector;

import collector.H2.H2Client;
import collector.H2.H2Collector;
import com.fasterxml.jackson.databind.ObjectMapper;
import config.Config;
import generator.general.GeneralGenerator;
import generator.general.TransactionPlan;
import history.History;
import history.Operation;
import history.loader.TextHistoryLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import util.HistoryFingerprint;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.Properties;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CaptureTest {
    private static final Path PLAN = Path.of("examples/plans/repeat-read.json");
    private static final Path GATES = Path.of("examples/plans/repeat-read.schedule.json");
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path root;
    private final String url = "jdbc:h2:mem:" + UUID.randomUUID();

    private Properties config() {
        var config = new Properties();
        config.setProperty(Config.DB_TYPE, "H2");
        config.setProperty(Config.DB_ISOLATION, "TRANSACTION_READ_COMMITTED");
        config.setProperty(Config.DB_URL, url);
        config.setProperty(Config.DB_USERNAME, "sa");
        config.setProperty(Config.DB_PASSWORD, "");
        config.setProperty(Config.WORKLOAD_KEY, "1");
        return config;
    }

    private Capture open(History<Long, Long> pending, Path schedule) throws IOException {
        return new Capture(root, "c", "plan.json", HistoryFingerprint.sha256(PLAN), config(), pending, schedule, true);
    }

    @Test
    void gatesOrderReadWriteCommitAndSecondRead() throws Exception {
        var p = new Properties();
        try (var in = Files.newInputStream(Path.of("examples/plans/repeat-read.properties"))) {
            p.load(in);
        }
        assertArrayEquals(Files.readAllBytes(PLAN), new GeneralGenerator(p).plan(1).bytes());
        var pending = TransactionPlan.load(PLAN, null).newHistory();
        var collector = new H2Collector(config());
        try (var capture = open(pending, GATES)) {
            collector.setCapture(capture);
            var item = capture.publish(collector.collect(pending));
            Path path = root.resolve((String) item.get("history_path"));
            assertEquals(HistoryFingerprint.sha256(path), item.get("history_sha256"));
            var restored = new TextHistoryLoader().loadHistory(path.toString());
            assertEquals(0L, restored.getTransaction(1).getOps().get(0).getValue());
            assertEquals(1L, restored.getTransaction(1).getOps().get(1).getValue());
            assertEquals(1L, restored.getTransaction(2).getOps().get(1).getValue());
            assertTrue(restored.getTransaction(0).isSuccess());
            assertFalse(Files.exists(path.resolveSibling("incomplete")));
            assertEquals(2, JSON.readTree(path.resolveSibling("capture.json").toFile()).get("committed").asInt());
        } finally {
            collector.close();
        }
    }

    @Test
    void writeSkewPlanAndScheduleProduceExpectedRegisterHistory() throws Exception {
        Path skewPlan = Path.of("examples/plans/write-skew.json");
        Path skewSchedule = Path.of("examples/plans/write-skew.schedule.json");
        var pending = TransactionPlan.load(skewPlan, null).newHistory();
        var cfg = config();
        cfg.setProperty(Config.WORKLOAD_KEY, "2");
        cfg.setProperty(Config.DB_ISOLATION, "TRANSACTION_REPEATABLE_READ");
        var collector = new H2Collector(cfg);
        try (var capture = new Capture(root, "skew", "write-skew.json",
                HistoryFingerprint.sha256(skewPlan), cfg, pending, skewSchedule, true)) {
            collector.setCapture(capture);
            var item = capture.publish(collector.collect(pending));
            Path path = root.resolve((String) item.get("history_path"));
            assertEquals(
                    "w(1,0,0,0)\nw(2,0,0,0)\nr(1,0,1,1)\nr(2,0,1,1)\nw(1,1,1,1)\n"
                            + "r(1,0,2,2)\nr(2,0,2,2)\nw(2,1,2,2)\n",
                    Files.readString(path));
            assertTrue(JSON.readTree(path.resolveSibling("capture.json").toFile()).get("schedule_complete").asBoolean());
        } finally {
            collector.close();
        }
    }

    @Test
    void cyclesAreRejectedAndAbortingTheOtherSessionReleasesWaiters() throws Exception {
        var pending = TransactionPlan.load(PLAN, null).newHistory();
        byte[] cyclic = Files.readString(GATES).replace("\"after_op\":1", "\"after_op\":2").getBytes();
        assertThrows(IOException.class, () -> new Schedule(cyclic, pending));
        var schedule = new Schedule(Files.readAllBytes(GATES), pending);
        schedule.abort(2);
        assertThrows(IllegalStateException.class, () -> schedule.await(1, 2));
        assertFalse(schedule.complete());
    }

    @Test
    void failedWriteLeavesTraceAndDoesNotPublishAnEmptyHistory() throws Exception {
        var h = new History<Long, Long>();
        h.addOperation(h.addTransaction(h.addSession(1), 1), Operation.Type.WRITE, 9L, 1L);
        var collector = new H2Collector(config());
        try (var capture = open(h, null)) {
            collector.setCapture(capture);
            assertThrows(IllegalStateException.class, () -> collector.collect(h));
        } finally {
            collector.close();
        }
        var dir = root.resolve("captures/c");
        assertTrue(Files.exists(dir.resolve("incomplete")));
        assertFalse(Files.exists(dir.resolve("history.txt")));
        assertTrue(Files.readString(dir.resolve("trace.jsonl")).contains("\"status\":\"aborted\""));
    }

    @Test
    void lostCommitAcknowledgementIsNeverReplayed() throws Exception {
        var pending = new History<Long, Long>();
        var session = pending.addSession(1);
        pending.addOperation(pending.addTransaction(session, 1), Operation.Type.WRITE, 1L, 1L);
        pending.addOperation(pending.addTransaction(session, 2), Operation.Type.WRITE, 1L, 2L);
        var commits = new java.util.concurrent.atomic.AtomicInteger();
        try (DBClient client = new H2Client(url, "sa", "");
             var statement = client.connection.createStatement(); var capture = open(pending, null)) {
            statement.execute("CREATE SCHEMA dbtest");
            statement.execute("CREATE TABLE dbtest.variables (var BIGINT PRIMARY KEY, val BIGINT)");
            statement.execute("INSERT INTO dbtest.variables VALUES (1, 0)");
            Connection delegate = client.connection;
            client.connection = (Connection) java.lang.reflect.Proxy.newProxyInstance(
                    Connection.class.getClassLoader(), new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                        var value = method.invoke(delegate, args);
                        if (method.getName().equals("commit")) {
                            commits.incrementAndGet();
                            throw new SQLException("lost response", "08006");
                        }
                        return value;
                    });
            assertThrows(SQLException.class, () -> client.execSession(session, IsolationLevel.TRANSACTION_READ_COMMITTED, capture));
            assertEquals(1, commits.get());
            assertFalse(pending.getTransaction(1).isSuccess());
        }
        var outcomes = JSON.readTree(root.resolve("captures/c/capture.json").toFile()).get("outcomes");
        assertEquals("commit_unknown", outcomes.get("1").asText());
        assertEquals("not_started", outcomes.get("2").asText());
    }

    @Test
    void failedPublicationRetainsIncompleteMarker() throws Exception {
        var pending = TransactionPlan.load(PLAN, null).newHistory();
        var collector = new H2Collector(config());
        try (var capture = open(pending, GATES)) {
            collector.setCapture(capture);
            var observed = collector.collect(pending);
            Files.createDirectory(root.resolve("captures/c/history.txt"));
            assertThrows(IOException.class, () -> capture.publish(observed));
        } finally {
            collector.close();
        }
        assertTrue(Files.exists(root.resolve("captures/c/incomplete")));
        assertEquals("incomplete", JSON.readTree(root.resolve("captures/c/capture.json").toFile()).get("status").asText());
    }

    @Test
    void retriedReadsUseOnlyFinalAttemptAndExhaustedTransactionsAreAccountedFor() throws Exception {
        var h = new History<Long, Long>();
        var session = h.addSession(1);
        var t1 = h.addTransaction(session, 1);
        h.addOperation(t1, Operation.Type.READ, 1L, null);
        h.addOperation(t1, Operation.Type.WRITE, 1L, 1L);
        h.addOperation(h.addTransaction(session, 2), Operation.Type.WRITE, 1L, 2L);
        h.addOperation(h.addTransaction(session, 3), Operation.Type.WRITE, 1L, 3L);
        try (var fixture = DriverManager.getConnection(url, "sa", ""); var sql = fixture.createStatement()) {
            sql.execute("CREATE SCHEMA dbtest");
            sql.execute("CREATE TABLE dbtest.variables (var BIGINT PRIMARY KEY, val BIGINT)");
            sql.execute("INSERT INTO dbtest.variables VALUES (1, 99)");
            try (DBClient client = new H2Client(url, "sa", "") {
                boolean first = true;
                @Override
                protected void bindWrite(PreparedStatement statement, Operation<Long, Long> op) throws SQLException {
                    if (first) {
                        first = false;
                        sql.executeUpdate("UPDATE dbtest.variables SET val=0");
                        throw new SQLTransactionRollbackException("retry");
                    }
                    if (op.getValue() == 2) throw new SQLTransactionRollbackException("exhaust");
                    super.bindWrite(statement, op);
                }
            }; var capture = open(h, null)) {
                client.maxRestartTimes = 2;
                client.execSession(session, IsolationLevel.TRANSACTION_READ_COMMITTED, capture);
                assertEquals(0L, t1.getOps().get(0).getValue());
                assertFalse(h.getTransaction(2).isSuccess());
                assertTrue(h.getTransaction(3).isSuccess());
                h.getTransactions().remove(2L);
                session.getTransactions().remove(1);
                h.addInitSession();
                capture.publish(h);
            }
        }
        var dir = root.resolve("captures/c");
        var summary = JSON.readTree(dir.resolve("capture.json").toFile());
        assertEquals(3, summary.get("planned").asInt());
        assertEquals(2, summary.get("committed").asInt());
        assertEquals("aborted", summary.get("outcomes").get("2").asText());
        assertTrue(Files.readString(dir.resolve("trace.jsonl")).contains("\"value\":99"));
        assertFalse(Files.readString(dir.resolve("history.txt")).contains(",99,"));
    }
}
