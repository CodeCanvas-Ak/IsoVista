import collector.H2.H2Collector;
import com.fasterxml.jackson.databind.ObjectMapper;
import config.Config;
import generator.general.GeneralGenerator;
import generator.general.PlanBatch;
import generator.general.PlanSpec;
import generator.general.TransactionPlan;
import history.Operation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import picocli.CommandLine;
import util.HistoryFingerprint;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ForkJoinPool;

import static org.junit.jupiter.api.Assertions.*;

class TransactionPlanTest {
    private static final Path FIXTURE = Path.of("examples/plans/two-sessions.json");
    private static final Path CONFIG = Path.of("examples/plans/two-sessions.properties");
    private static final String SHA = "e07d1819377505464d328cbf18140905944f81ef83bb10fc71a3b1d2feebd70d";
    @TempDir Path temp;

    private Properties config() throws IOException {
        var props = new Properties();
        try (var in = Files.newInputStream(CONFIG)) {
            props.load(in);
        }
        return props;
    }

    @Test
    void variableDirectedPlanKeepsRealSessionLengthsAndRepeatedWrites() throws Exception {
        var bytes = Files.readAllBytes(Path.of("examples/plans/directed-variable.json"));
        var plan = TransactionPlan.parse(bytes);
        assertArrayEquals(bytes, plan.bytes());
        var history = plan.newHistory();
        assertEquals(6, history.getTransactions().size());
        assertEquals(3, history.getTransaction(1).getSession().getTransactions().size());
        assertEquals(2, history.getTransaction(4).getSession().getTransactions().size());
        assertEquals(1, history.getTransaction(6).getSession().getTransactions().size());
        assertEquals(7, history.getTransaction(1).getOps().size());
        assertEquals(3, history.getTransaction(6).getOps().size());
        assertEquals(1L, history.getTransaction(1).getOps().get(3).getValue());
        assertEquals(2L, history.getTransaction(1).getOps().get(5).getValue());
        assertEquals(3L, history.getTransaction(2).getOps().get(2).getValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"transactions", "operations", "readRatio"})
    void variableDimensionsMustMatchEvenWithFreshIdentity(String field) throws Exception {
        var json = new ObjectMapper();
        var doc = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(
                Files.readAllBytes(Path.of("examples/plans/directed-variable.json")));
        var params = (com.fasterxml.jackson.databind.node.ObjectNode) doc.get("parameters");
        if ("readRatio".equals(field)) params.put(field, 0.5);
        else params.put(field, params.get(field).asInt() + 1);
        var id = HistoryFingerprint.sha256(json.writeValueAsBytes(new Object[]{
                doc.get("generator"), params, doc.get("historyIndex"), doc.get("sessions")}));
        doc.put("instanceId", id);
        doc.put("planSeed", Long.parseUnsignedLong(id.substring(0, 16), 16));
        var bytes = (json.writeValueAsString(doc) + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var error = assertThrows(IOException.class, () -> TransactionPlan.parse(bytes));
        assertTrue(error.getMessage().contains("invalid directed dimensions"));
    }

    @Test
    void directedIdentityBindsOperationsAndRecipe() throws Exception {
        var bytes = Files.readAllBytes(Path.of("examples/plans/directed.json"));
        var plan = TransactionPlan.parse(bytes);
        assertArrayEquals(bytes, plan.bytes());
        assertEquals(127, plan.historyIndex());
        var json = new ObjectMapper();
        for (String field : List.of("key", "historyIndex", "generator")) {
            var doc = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(bytes);
            if (field.equals("key")) {
                var op = doc.at("/sessions/0/transactions/0/operations/0");
                ((com.fasterxml.jackson.databind.node.ObjectNode) op).put("key", 1);
            } else if (field.equals("generator")) {
                doc.put(field, "general/v1");
            } else {
                doc.put(field, 126);
            }
            var changed = (json.writeValueAsString(doc) + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            assertThrows(IOException.class, () -> TransactionPlan.parse(changed));
        }
    }

    @Test
    void splitSamplingSeparatesEarlyDrawsWithoutChangingLegacyPlans() throws Exception {
        var props = config();
        new PlanSpec(2, 1, 2, .5, 1, "uniform", 43).applyTo(props);
        var legacy = PlanSpec.from(props);
        props.setProperty(Config.WORKLOAD_SAMPLING, "split");
        var split = PlanSpec.from(props);
        var generator = new GeneralGenerator(split);
        var patterns = new java.util.HashSet<String>();
        for (int i = 1; i <= 256; i++) {
            var history = generator.plan(i).newHistory();
            var pattern = new StringBuilder();
            for (int tid = 1; tid <= 2; tid++) {
                for (var op : history.getTransaction(tid).getOps()) {
                    pattern.append(op.getType() == Operation.Type.READ ? 'R' : 'W');
                }
            }
            patterns.add(pattern.toString());
        }
        assertEquals(16, patterns.size());
        var first = scheduled(split, 1);
        assertArrayEquals(first.bytes(), scheduled(split, 4).bytes());
        var path = temp.resolve("split.json");
        assertArrayEquals(first.bytes(), TransactionPlan.load(path, first.save(path)).bytes());
        assertNotEquals(new ObjectMapper().readTree(first.bytes()).get("instanceId"),
                new ObjectMapper().readTree(scheduled(legacy, 1).bytes()).get("instanceId"));
        legacy.applyTo(props);
        assertEquals(legacy, PlanSpec.from(props));
        split.applyTo(props);
        assertEquals(split, PlanSpec.from(props));
        props.setProperty(Config.WORKLOAD_SAMPLING, "unsupported");
        assertThrows(IllegalArgumentException.class, () -> PlanSpec.from(props));
    }

    @Test
    void standaloneCommandsPinBytesAndDoNotRequireJdbcOrCheckerSettings() throws IOException {
        var output = temp.resolve("plans");
        assertEquals(0, new CommandLine(new Main()).execute("--save-plans", output.toString(), CONFIG.toString()));
        assertEquals(SHA, HistoryFingerprint.sha256(FIXTURE));
        assertArrayEquals(Files.readAllBytes(FIXTURE), Files.readAllBytes(output.resolve("point-1-history-1.json")));
        assertEquals(0, new CommandLine(new Main()).execute("--load-plan", FIXTURE.toString(), "--sha256", SHA));
        assertThrows(IOException.class, () -> TransactionPlan.load(FIXTURE, "0".repeat(64)));
        assertThrows(IOException.class, () -> new PlanBatch(config()).saveAll(output));
    }

    @Test
    void eachReloadBuildsIndependentPendingTransactionsAndUnknownReads() throws IOException {
        var plan = TransactionPlan.load(FIXTURE, SHA);
        var first = plan.newHistory();
        first.getTransaction(1).setSuccess(true);
        first.getTransaction(1).getOps().get(0).setValue(99L);
        first.addInitSession();
        var next = plan.newHistory();
        assertEquals(2, next.getSessions().size());
        assertEquals(2, next.getTransactions().size());
        assertEquals(new GeneralGenerator(config()).generate().getOperations(), next.getOperations());
        assertFalse(next.getTransaction(1).isSuccess());
        assertNull(next.getTransaction(1).getOps().get(0).getValue());
        assertEquals(2L, next.getTransaction(2).getOps().get(0).getValue());
        assertArrayEquals(Files.readAllBytes(FIXTURE), plan.bytes());
    }

    @Test
    void jdbcExecutesBothPendingTransactionsWithoutChangingTheirSource() throws IOException {
        var plan = TransactionPlan.load(FIXTURE, SHA);
        var props = new Properties();
        plan.parameters().applyTo(props);
        props.setProperty(Config.DB_URL, "jdbc:h2:mem:plan_replay");
        props.setProperty(Config.DB_USERNAME, "sa");
        props.setProperty(Config.DB_PASSWORD, "");
        props.setProperty(Config.DB_ISOLATION, "TRANSACTION_READ_COMMITTED");
        var collector = new H2Collector(props);
        try {
            var observed = collector.collect(plan.newHistory());
            assertTrue(observed.getTransaction(1).isSuccess());
            assertTrue(observed.getTransaction(2).isSuccess());
            assertEquals(1L, observed.getTransaction(1).getOps().get(2).getValue());
            assertEquals(2L, observed.getTransaction(2).getOps().get(1).getValue());
            assertArrayEquals(Files.readAllBytes(FIXTURE), plan.bytes());
        } finally {
            collector.close();
        }
    }

    @Test
    void fixedSampleDistinguishesUniformZipfAndHotspot() {
        for (var distribution : List.of("uniform", "zipf", "hotspot")) {
            var spec = new PlanSpec(4, 100, 25, .5, 100, distribution, 42);
            var ops = new GeneralGenerator(spec).generate().getOperations();
            long hot = ops.stream().filter(op -> op.getKey() <= 20).count();
            long first = ops.stream().filter(op -> op.getKey() == 1).count();
            if ("uniform".equals(distribution)) assertEquals(2000, hot, 250);
            if ("zipf".equals(distribution)) assertEquals(4144, first, 300);
            if ("hotspot".equals(distribution)) assertEquals(8000, hot, 250);
        }
    }

    @Test
    void ycsbPinsSingleRecordTransactionsAndHasAnIndependentSeedDomain() throws IOException {
        Path root = Path.of("benchmarks/workloads/ycsb");
        var props = new Properties();
        try (var in = Files.newInputStream(root.resolve("default.properties"))) {
            props.load(in);
        }
        var plan = TransactionPlan.load(root.resolve("plan.json"),
                "14cc562b907419429b8d7b49fa0e591f52c02d88055623aae055fef20245230d");
        assertArrayEquals(plan.bytes(), new GeneralGenerator(props).plan(1).bytes());
        var history = plan.newHistory();
        assertEquals(24, history.getTransactions().size());
        assertTrue(history.getTransactions().values().stream().allMatch(t -> t.getOps().size() == 1));
        assertEquals(12, history.getOperations().stream().filter(o -> o.getType() == Operation.Type.READ).count());
        props.setProperty(Config.WORKLOAD_TYPE, "general");
        assertNotEquals(plan.instanceId(), new GeneralGenerator(props).plan(1).instanceId());
        plan.parameters().applyTo(props);
        assertEquals("ycsb", props.getProperty(Config.WORKLOAD_TYPE));
        props.setProperty(Config.WORKLOAD_OPERATION, "2");
        assertThrows(IllegalArgumentException.class, () -> new PlanBatch(props));
    }

    private TransactionPlan scheduled(PlanSpec spec, int workers) throws Exception {
        var pool = new ForkJoinPool(workers);
        try {
            return pool.submit(() -> new GeneralGenerator(spec).plan(2)).get();
        } finally {
            pool.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"uniform", "zipf", "hotspot"})
    void samplingIsStableAndWritesFollowSessionOrder(String distribution) throws Exception {
        var spec = new PlanSpec(8, 7, 12, .4, 19, distribution, Long.MIN_VALUE);
        var plan = scheduled(spec, 1);
        assertArrayEquals(plan.bytes(), scheduled(spec, 4).bytes());
        var changed = new PlanSpec(8, 7, 12, .4, 19, distribution, Long.MAX_VALUE);
        var history = plan.newHistory();
        assertNotEquals(history.getOperations(), scheduled(changed, 4).newHistory().getOperations());
        assertNotEquals(history.getOperations(), new GeneralGenerator(spec).plan(1).newHistory().getOperations());
        Path file = temp.resolve("saved.json");
        var loaded = TransactionPlan.load(file, plan.save(file)).newHistory();
        int id = 0;
        var counts = new HashMap<Long, Long>();
        for (int s = 1; s <= 8; s++) {
            assertEquals(7, loaded.getSession(s).getTransactions().size());
            for (var txn : loaded.getSession(s).getTransactions()) {
                assertEquals(++id, txn.getId());
                assertFalse(txn.isSuccess());
                assertEquals(history.getTransaction(id).getOps(), txn.getOps());
                assertEquals(12, txn.getOps().size());
                for (var op : txn.getOps()) {
                    assertTrue(op.getKey() >= 1 && op.getKey() <= 19);
                    if (op.getType() == Operation.Type.READ) assertNull(op.getValue());
                    else assertEquals(counts.merge(op.getKey(), 1L, Long::sum), op.getValue());
                }
            }
        }
    }

    @Test
    void scanOrderBatchSizeAndDatabaseDoNotChangeTheSamePoint() throws IOException {
        var props = config();
        props.setProperty(Config.WORKLOAD_HISTORY, "2");
        props.setProperty(Config.WORKLOAD_VARIABLE, "session");
        props.setProperty(Config.WORKLOAD_SESSION, "[3,2]");
        props.setProperty(Config.DB_PASSWORD, "never-store-this");
        var out = temp.resolve("scan");
        new PlanBatch(props).saveAll(out);
        assertEquals("[3,2]", props.getProperty(Config.WORKLOAD_SESSION));
        assertArrayEquals(Files.readAllBytes(FIXTURE), Files.readAllBytes(out.resolve("point-2-history-1.json")));
        props.setProperty(Config.WORKLOAD_SESSION, "[2,3]");
        props.setProperty(Config.WORKLOAD_HISTORY, "3");
        props.setProperty(Config.DB_TYPE, "H2");
        props.setProperty(Config.WORKLOAD_READ_PROPORTION, "0.50");
        props.setProperty(Config.WORKLOAD_DISTRIBUTION, "UNIFORM");
        var reversed = new PlanBatch(props);
        var lines = Files.readAllLines(out.resolve("manifest.jsonl"));
        assertEquals(4, lines.size());
        for (int i = 0; i < 4; i++) {
            var entry = new ObjectMapper().readTree(lines.get(i));
            Path file = out.resolve(entry.get("file").asText());
            assertEquals(HistoryFingerprint.sha256(file), entry.get("plan_sha256").asText());
            var expected = new GeneralGenerator(reversed.spec(1 - i / 2)).plan(i % 2 + 1);
            assertArrayEquals(expected.bytes(), Files.readAllBytes(file));
        }
    }

    @Test
    void missingSeedIsResolvedOnceAndOneKeyHotspotWorksAtBothReadExtremes() throws IOException {
        var props = config();
        props.remove(Config.WORKLOAD_SEED);
        props.setProperty(Config.WORKLOAD_VARIABLE, "readproportion");
        props.setProperty(Config.WORKLOAD_READ_PROPORTION, "[0,1]");
        props.setProperty(Config.WORKLOAD_DISTRIBUTION, "hotspot");
        props.setProperty(Config.WORKLOAD_KEY, "1");
        var batch = new PlanBatch(props);
        for (int i = 0; i < 2; i++) {
            assertEquals(props.getProperty(Config.WORKLOAD_SEED), Long.toString(batch.spec(i).getSeed()));
            var history = new GeneralGenerator(batch.spec(i)).generate();
            assertEquals(i == 0 ? 6L : null, history.getTransaction(2).getOps().get(2).getValue());
        }
    }

    @Test
    void rejectInvalidLaterPointsAndOverflowBeforeStartingBatch() throws IOException {
        var props = config();
        props.setProperty(Config.WORKLOAD_VARIABLE, "transaction");
        for (String invalid : List.of("[1,0]", "[1,2147483647]", "[1,]", "[]", "[1,2147483648]")) {
            props.setProperty(Config.WORKLOAD_TRANSACTION, invalid);
            assertThrows(IllegalArgumentException.class, () -> new PlanBatch(props));
        }
        for (double ratio : List.of(-1., 2., Double.NaN, Double.POSITIVE_INFINITY)) {
            assertThrows(IllegalArgumentException.class, () -> new PlanSpec(1, 1, 1, ratio, 1, "zipf", 7));
        }
    }

    @Test
    void rejectUnknownVersionsDuplicateIdsObservedReadsAndCorruptWrites() throws IOException {
        String original = Files.readString(FIXTURE);
        for (var malformed : List.of(original.replace("general/v1", "general/v2"),
                original.replace("\"version\":1", "\"version\":2"),
                original.replace("\"id\":2", "\"id\":1"),
                original.replace("\"id\":2,\"operations\"", "\"id\":1,\"operations\""),
                original.replace("\"key\":2", "\"key\":3"),
                original.replace("\"READ\"", "\"READ\",\"value\":0"),
                original.replace("\"value\":2", "\"value\":1"),
                original.replace("\"value\":2", "\"value\":2147483648"),
                original.replace("\"value\":1", "\"value\":0"),
                original.replace("\"waits\":[]", "\"waits\":[{}]"),
                original.replace("\"planSeed\":-", "\"planSeed\":"),
                original.replace("\n", "\r\n"), original + "{}")) {
            assertNotEquals(original, malformed);
            Path file = Files.writeString(temp.resolve("invalid.json"), malformed);
            assertThrows(IOException.class, () -> TransactionPlan.load(file, null), malformed);
        }
    }
}
