import config.Config;
import generator.ExecutionPlan;
import generator.ycsb.ScanPlan;
import history.History;
import history.Operation;
import history.loader.TextHistoryLoader;
import history.loader.ElleHistoryLoader;
import history.loader.ElleHistoryLoader.ElleValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import picocli.CommandLine;
import util.HistoryFingerprint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MainTest {
    @Test
    void webConfigurationLeavesControlByteForStopListener() throws IOException {
        byte[] config = "db.password=\\u4e2d\\\\p\\nXT\n".getBytes(StandardCharsets.US_ASCII);
        byte[] message = ByteBuffer.allocate(config.length + 5).putInt(config.length)
                .put(config).put((byte) 'T').array();
        var pipe = new ByteArrayInputStream(message);
        assertEquals("\u4e2d\\p\nXT", Main.readWebConfig(pipe).getProperty("db.password"));
        assertEquals('T', pipe.read());
    }

    @Test
    void webConfigurationRejectsIncompleteFrames() {
        for (byte[] frame : new byte[][]{{}, {0, 0, 0, 0}, {-1, -1, -1, -1}, {0, 0, 0, 3, 1}}) {
            assertThrows(IOException.class, () -> Main.readWebConfig(new ByteArrayInputStream(frame)));
        }
    }

    @TempDir
    Path tempDir;

    @Test
    void loadHistoryPreservesPathCase() throws IOException {
        Path historyDir = tempDir.resolve("MixedCase\u0130");
        Files.createDirectories(historyDir);
        Path historyPath = historyDir.resolve("History.txt");
        Files.writeString(historyPath, "w(1,1,0,0)\nr(1,1,0,0)\n");

        Properties config = new Properties();
        config.setProperty(Config.HISTORY_PATH, historyPath.toString());
        config.setProperty(Config.HISTORY_TYPE, "TEXT");

        History history = Main.loadHistory(config);

        assertEquals(2, history.getOperations().size());
    }

    @Test
    void outputBugHistoryComparesHistoryTypeByValue() {
        History<Long, Long> history = new History<>();
        var session = history.addSession(0);
        var transaction = history.addTransaction(session, 0);
        transaction.setSuccess(true);
        history.addOperation(transaction, Operation.Type.WRITE, 1L, 1L);

        Properties config = new Properties();
        config.setProperty(Config.HISTORY_TYPE, new String("TEXT"));

        Main.outputBugHistory(history, config, tempDir);

        Path outputPath = tempDir.resolve("bug_hist.txt");
        assertTrue(Files.exists(outputPath));
        History<Long, Long> loadedHistory = new TextHistoryLoader().loadHistory(outputPath.toString());
        assertEquals(transaction.getOps(), loadedHistory.getTransaction(0).getOps());
    }

    @Test
    void outputBugHistorySupportsElle() {
        History<Integer, ElleValue> history = new History<>();
        Properties config = new Properties();
        config.setProperty(Config.HISTORY_TYPE, "ELLE");

        Main.outputBugHistory(history, config, tempDir);

        assertTrue(Files.exists(tempDir.resolve("bug_hist.edn")));
    }

    @Test
    void rejectedImportedElleHistoryKeepsItsEventBytes() throws IOException {
        Path input = tempDir.resolve("input.edn");
        String original = "{:index 1, :type :invoke, :process 7, :value [[:append 0 1]]}\n"
                + "{:index 2, :type :invoke, :process 8, :value [[:append 0 2]]}\n"
                + "{:index 3, :type :ok, :process 7, :value [[:append 0 1]]}\n"
                + "{:index 4, :type :fail, :process 8, :value [[:append 0 2]]}\n";
        Files.writeString(input, original);
        Properties config = new Properties();
        config.setProperty(Config.HISTORY_TYPE, "ELLE");
        config.setProperty(Config.WORKLOAD_SKIP_GENERATION, "true");
        config.setProperty(Config.HISTORY_PATH, input.toString());

        Path snapshot = Main.snapshotHistory(config, tempDir);
        Files.writeString(input, "new input");
        config.setProperty(Config.HISTORY_PATH, snapshot.toString());
        History<Integer, ElleValue> history = new ElleHistoryLoader().loadHistory(snapshot.toString());

        Main.outputBugHistory(history, config, tempDir);

        assertEquals(original, Files.readString(tempDir.resolve("bug_hist.edn")));
    }

    private static String runLoadPlanCli(Path planFile) {
        PrintStream originalOut = System.out;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(buffer, true, java.nio.charset.StandardCharsets.UTF_8));
            int rc = new CommandLine(new Main()).execute("--load-plan", planFile.toString());
            assertEquals(0, rc, buffer.toString(java.nio.charset.StandardCharsets.UTF_8));
        } finally {
            System.setOut(originalOut);
        }
        String output = buffer.toString(java.nio.charset.StandardCharsets.UTF_8).trim();
        assertFalse(output.isEmpty(), "--load-plan must print one summary line");
        return output;
    }

    @Test
    void loadPlanSummariesReflectActualTemplateCountsAndUnknowns() throws Exception {
        Path scanDir = Path.of("benchmarks", "ycsb-scan");
        // (file, sessions, pendingTxns, attempts, retries)
        String[][] scanCases = {
                {"start.json", "2", "2", "2", "0"},
                {"beyond.json", "2", "2", "2", "0"},
                {"dual.json", "3", "3", "3", "0"},
                {"mutate-bc.json", "3", "3", "3", "0"},
                {"mutate-cb.json", "3", "3", "3", "0"},
                {"retry-value.json", "3", "3", "4", "1"},
                {"retry-enter.json", "3", "3", "4", "1"},
        };
        for (String[] c : scanCases) {
            Path file = scanDir.resolve(c[0]);
            ExecutionPlan plan = ExecutionPlan.load(file, null);
            assertTrue(plan instanceof ScanPlan, c[0] + " should load as ScanPlan");
            assertEquals(Integer.parseInt(c[1]), ((ScanPlan) plan).sessionCount(), c[0] + " sessionCount");
            String sha = HistoryFingerprint.sha256(Files.readAllBytes(file));
            String expected = String.format("plan_sha256=%s sessions=%s pending_transactions=%s "
                    + "operations=unknown attempts=%s retries=%s", sha, c[1], c[2], c[3], c[4]);
            assertEquals(expected, plan.summary(), c[0] + " plan.summary()");
            assertEquals(expected, runLoadPlanCli(file), c[0] + " --load-plan stdout");
        }

        // v5 interleaved: retryCount from plan.timing, attempts = rollbackCount + 4 across A,B,C,D.
        for (String name : new String[]{"interleave-early.json", "interleave-late.json", "interleave-hidden.json"}) {
            Path file = scanDir.resolve(name);
            ScanPlan plan = (ScanPlan) ExecutionPlan.load(file, null);
            int rollbacks = plan.timing().getRollbackCount();
            String expected = "plan_sha256=" + HistoryFingerprint.sha256(Files.readAllBytes(file))
                    + " sessions=4 pending_transactions=4 operations=unknown attempts="
                    + (rollbacks + 4) + " retries=" + rollbacks;
            assertEquals(expected, plan.summary(), name);
            assertEquals(expected, runLoadPlanCli(file), name + " --load-plan stdout");
        }

        // Duty: two JDBC sessions even when 3 doctors are in the shift table; runtime retries are unknown.
        for (String name : new String[]{"skew.json", "serial-spare.json"}) {
            Path file = Path.of("benchmarks", "doctor-duty", name);
            String expected = "plan_sha256=" + HistoryFingerprint.sha256(Files.readAllBytes(file))
                    + " sessions=2 pending_transactions=2 operations=unknown attempts=unknown retries=unknown";
            assertEquals(expected, ExecutionPlan.load(file, null).summary(), name);
            assertEquals(expected, runLoadPlanCli(file), name + " --load-plan stdout");
        }

        // Stock-Level predicate: operations must no longer be the fake fixed value 3.
        Path stockFile = Path.of("benchmarks", "stock-level", "swap.json");
        String stockSha = HistoryFingerprint.sha256(Files.readAllBytes(stockFile));
        String stockExpected = "plan_sha256=" + stockSha
                + " sessions=2 pending_transactions=2 operations=unknown attempts=2 retries=0";
        assertEquals(stockExpected, ExecutionPlan.load(stockFile, null).summary());
        assertEquals(stockExpected, runLoadPlanCli(stockFile));

        // Register plan: exact sessions/transactions/operations, attempts/retries unknown (runtime conflict retries).
        Path regFile = Path.of("examples", "plans", "two-sessions.json");
        ExecutionPlan regPlan = ExecutionPlan.load(regFile, null);
        var pending = ((ExecutionPlan.Registers) regPlan).newHistory();
        String regExpected = "plan_sha256=" + HistoryFingerprint.sha256(Files.readAllBytes(regFile))
                + " sessions=" + pending.getSessions().size()
                + " pending_transactions=" + pending.getTransactions().size()
                + " operations=" + pending.getOperations().size()
                + " attempts=unknown retries=unknown";
        assertEquals(regExpected, regPlan.summary());
        assertEquals(regExpected, runLoadPlanCli(regFile));
        assertTrue(regExpected.contains("operations=" + pending.getOperations().size()));
    }

    @Test
    void missingDatabaseTypeFailsWithClearConfigError() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new Main().run(new Properties()));

        assertEquals("Missing required configuration: db.type", error.getMessage());
    }

    @Test
    void unknownDatabaseFailsBeforeCheckerInitialization() {
        Properties config = new Properties();
        config.setProperty(Config.DB_TYPE, "not-a-database");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new Main().run(config));

        assertTrue(error.getMessage().contains("Unknown database type"));
    }
}
