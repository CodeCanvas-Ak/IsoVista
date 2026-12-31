package checker.result;

import checker.Checker;
import checker.CheckerCatalog;
import checker.CheckerModule;
import checker.CheckerRuntime;
import checker.HistoryAdapter;
import checker.IsolationLevel;
import checker.ProcessIsolationPolicy;
import history.History;
import history.Operation;
import history.PredicateHistory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import probetest.ProbeCheckerExtensions;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Contract tests for catalog dispatch, policy semantics, worker consistency and workload decoupling. */
class CheckerDispatchContractTest {

    @Test
    void processIsolationPolicyTruthTableIsIndependentOfRuntimeKind() {
        assertFalse(ProcessIsolationPolicy.NEVER.shouldIsolate(5000L, false));
        assertFalse(ProcessIsolationPolicy.ON_TIMEOUT.shouldIsolate(0L, false));
        assertFalse(ProcessIsolationPolicy.ON_TIMEOUT.shouldIsolate(-1L, false));
        assertTrue(ProcessIsolationPolicy.ON_TIMEOUT.shouldIsolate(1L, false));
        assertFalse(ProcessIsolationPolicy.ON_TIMEOUT.shouldIsolate(5000L, true), "dedicated JVM never nests");
        assertTrue(ProcessIsolationPolicy.ALWAYS.shouldIsolate(0L, false), "ALWAYS isolates even with timeout=0");
        assertTrue(ProcessIsolationPolicy.ALWAYS.shouldIsolate(5000L, false));
        assertFalse(ProcessIsolationPolicy.ALWAYS.shouldIsolate(0L, true), "ALWAYS still respects dedicated JVM guard");

        assertEquals(CheckerRuntime.NATIVE, CheckerCatalog.require("SNAPSHOT_ISOLATION").getRuntime());
        assertEquals(ProcessIsolationPolicy.ON_TIMEOUT, CheckerCatalog.require("SNAPSHOT_ISOLATION").getProcessIsolation());
        assertEquals(CheckerRuntime.JVM, CheckerCatalog.require("READ_COMMITTED").getRuntime());
        assertEquals(ProcessIsolationPolicy.NEVER, CheckerCatalog.require("READ_COMMITTED").getProcessIsolation());
        assertEquals(CheckerRuntime.EXTERNAL, CheckerCatalog.require("VIPER_SNAPSHOT_ISOLATION").getRuntime());
        assertEquals(ProcessIsolationPolicy.NEVER, CheckerCatalog.require("VIPER_SNAPSHOT_ISOLATION").getProcessIsolation());
    }

    @Test
    void serviceLoaderExtensionsRegisterButStayOutOfManifestListing() {
        assertEquals(16, CheckerCatalog.manifestEntries().size());
        assertEquals("C1Sample", CheckerCatalog.require("C1_SAMPLE_ISOLATION").getChecker());
        assertEquals("C1Sample", CheckerCatalog.require("C1_SAMPLE_ALWAYS").getChecker());
        assertNotNull(CheckerCatalog.require("POLYSI_PROBE_TEST"));
        assertNotNull(CheckerCatalog.require("WORKER_LOADER_PROBE_TEST"));
        assertNotNull(CheckerCatalog.require("SANITIZE_PROBE_TEST"));
        assertDoesNotThrow(() -> {
            String json = CheckerCatalog.toJson();
            assertFalse(json.contains("C1_SAMPLE_ISOLATION"), "manifest listing excludes test extensions");
            assertFalse(json.contains("POLYSI_PROBE_TEST"), "manifest listing excludes probe extensions");
        });
        assertEquals("C4", CheckerCatalog.findModuleForClass(checker.C4.C4List.class).getName(),
                "C4List inherits C4 module via superclass lookup rather than owning a module");
        assertTrue(CheckerCatalog.manifestEntries().values().stream().noneMatch(e -> "C4-list".equals(e.getChecker())));
        assertNull(CheckerCatalog.findModuleForClass(probetest.TimeoutProbeChecker.class),
                "unregistered probe class is not auto-registered by classpath scanning");
        assertFalse(IsolatedCheckerRunner.shouldIsolate(new probetest.TimeoutProbeChecker(new Properties()), "text", 5000L));
    }

    @Test
    void failureSemanticsDistinguishSkipErrorAndUnsupportedFormat() {
        // Unknown selection key -> ERROR
        try (var outcome = CheckerRunner.runSelected(CheckRequest.builder()
                .selectionKey("NO_SUCH_SELECTION_KEY").format("text").input(new History<>()).timeoutMs(0L).build())) {
            assertEquals(CheckerStatus.ERROR, outcome.getResult().getStatus());
            assertTrue(outcome.getResult().getError().contains("Unknown isolation config"));
            assertNull(outcome.getResult().getSkippedReason());
        }

        // Format not declared for manifest entry -> SKIPPED (never runs verify even with wrong input type)
        try (var outcome = CheckerRunner.runSelected(CheckRequest.builder()
                .selectionKey("READ_COMMITTED").format("doctor-duty").input("not a duty history")
                .timeoutMs(0L).build())) {
            assertEquals(CheckerStatus.SKIPPED, outcome.getResult().getStatus());
            assertTrue(outcome.getResult().getSkippedReason().contains("doctor-duty"));
            assertEquals("C4", outcome.getResult().getChecker());
        }

        // Format IS declared but runtime input object is of wrong type -> ERROR, not SKIPPED
        try (var outcome = CheckerRunner.runSelected(CheckRequest.builder()
                .selectionKey("READ_COMMITTED").format("text").input("not a register history")
                .timeoutMs(0L).build())) {
            assertEquals(CheckerStatus.ERROR, outcome.getResult().getStatus());
            assertTrue(outcome.getResult().getError().contains("Input type mismatch"), outcome.getResult().getError());
        }

        // Non-REJECT outcome.archiveCounterexample returns null and never writes a graph
        try (var outcome = CheckerRunner.runSelected(CheckRequest.builder()
                .selectionKey("NO_SUCH_SELECTION_KEY").format("text").input(new History<>()).timeoutMs(0L).build())) {
            assertNull(outcome.archiveCounterexample(Path.of("should-not-be-created")));
        }
    }

    public static class CountingChecker implements Checker<Object, Object> {
        public static final AtomicInteger INSTANCES = new AtomicInteger();
        public static final AtomicInteger VERIFY_CALLS = new AtomicInteger();
        private final boolean verdict;
        public CountingChecker(Properties config) {
            INSTANCES.incrementAndGet();
            verdict = !Boolean.parseBoolean(config.getProperty("counting.reject", "false"));
        }
        @Override
        public boolean verify(History<Object, Object> history) {
            VERIFY_CALLS.incrementAndGet();
            return verdict;
        }
        @Override public void outputDotFile(String path) { }
        @Override public Map<String, Long> getProfileInfo() { return Map.of(); }
    }

    @Test
    void factoriesCreateFreshInstancesAndFactoryOrVerifyBoomReturnsError() throws Exception {
        String key = "DISPATCH_COUNTING_TEST";
        var module = new CheckerModule("CountingMod", CountingChecker.class, CountingChecker::new,
                Map.<String, HistoryAdapter<?, ?>>of("text", HistoryAdapter.of(History.class,
                        CountingChecker.class, (c, h, ctx) -> c.verify(h))));
        var entry = new CheckerCatalog.Entry(key, "CountingMod", IsolationLevel.SNAPSHOT_ISOLATION,
                "CountingMod", CheckerRuntime.JVM, ProcessIsolationPolicy.NEVER, List.of("text"),
                List.of("dot"), false);
        try (var ignored = CheckerCatalog.register(entry, module)) {
            int before = CountingChecker.INSTANCES.get();
            int callsBefore = CountingChecker.VERIFY_CALLS.get();
            try (var first = CheckerRunner.runSelected(CheckRequest.builder()
                    .selectionKey(key).format("text").input(new History<>()).timeoutMs(0L).build());
                 var second = CheckerRunner.runSelected(CheckRequest.builder()
                         .selectionKey(key).format("text").input(new History<>()).timeoutMs(0L).build())) {
                assertEquals(CheckerStatus.ACCEPT, first.getResult().getStatus());
                assertEquals(CheckerStatus.ACCEPT, second.getResult().getStatus());
                assertEquals(before + 2, CountingChecker.INSTANCES.get(), "fresh instance per runSelected call");
                assertEquals(callsBefore + 2, CountingChecker.VERIFY_CALLS.get());
            }

            // Adapter verify throwing RuntimeException -> ERROR (never semantic REJECT)
            String verifyBoomKey = "DISPATCH_VERIFY_BOOM_TEST";
            var boomModule = new CheckerModule("CountingBoomMod", CountingChecker.class, CountingChecker::new,
                    Map.<String, HistoryAdapter<?, ?>>of("text", HistoryAdapter.of(History.class,
                            CountingChecker.class, (c, h, ctx) -> { throw new IllegalStateException("verify boom"); })));
            var boomEntry = new CheckerCatalog.Entry(verifyBoomKey, "CountingBoomMod", IsolationLevel.SNAPSHOT_ISOLATION,
                    "CountingBoomMod", CheckerRuntime.JVM, ProcessIsolationPolicy.NEVER, List.of("text"),
                    List.of("dot"), false);
            try (var ignoredBoom = CheckerCatalog.register(boomEntry, boomModule)) {
                try (var outcome = CheckerRunner.runSelected(CheckRequest.builder()
                        .selectionKey(verifyBoomKey).format("text").input(new History<>()).timeoutMs(0L).build())) {
                    assertEquals(CheckerStatus.ERROR, outcome.getResult().getStatus());
                    assertTrue(outcome.getResult().getError().contains("verify boom"), outcome.getResult().getError());
                }
            }

            // Factory throwing under policy ALWAYS -> immediate ERROR, no worker spawn, not SKIPPED
            String failFactoryKey = "DISPATCH_FACTORY_FAIL_TEST";
            var failFactoryModule = new CheckerModule("CountingFailFactory", CountingChecker.class,
                    p -> { throw new IllegalStateException("factory boom"); },
                    Map.<String, HistoryAdapter<?, ?>>of("text", HistoryAdapter.of(History.class,
                            CountingChecker.class, (c, h, ctx) -> c.verify(h))));
            var failEntry = new CheckerCatalog.Entry(failFactoryKey, "CountingFailFactory",
                    IsolationLevel.SNAPSHOT_ISOLATION, "CountingFailFactory", CheckerRuntime.JVM,
                    ProcessIsolationPolicy.ALWAYS, List.of("text"), List.of("dot"), false);
            try (var ignoredFail = CheckerCatalog.register(failEntry, failFactoryModule)) {
                long start = System.nanoTime();
                try (var outcome = CheckerRunner.runSelected(CheckRequest.builder()
                        .selectionKey(failFactoryKey).format("text").input(new History<>()).timeoutMs(0L).build())) {
                    long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
                    assertEquals(CheckerStatus.ERROR, outcome.getResult().getStatus());
                    assertTrue(outcome.getResult().getError().contains("factory boom"), outcome.getResult().getError());
                    assertTrue(elapsedMs < 5000L, "factory failure must fail before spawning any worker");
                }
            }
        }
    }

    public static class ToyWorkflowHistory extends PredicateHistory<String> {
        private final String incomplete;

        public ToyWorkflowHistory(String incomplete) {
            this.incomplete = incomplete;
        }

        @Override public String incompleteReason() { return incomplete; }
        @Override public Map<String, Object> difference() { return Map.of("missing", 1); }
        @Override public String diffFile() { return "toy_workflow_diff.json"; }
    }

    public static class ToyWorkflowChecker implements Checker<Object, Object> {
        static final AtomicInteger VERIFY_COUNT = new AtomicInteger();
        public ToyWorkflowChecker(Properties config) {}
        @Override public boolean verify(History<Object, Object> history) {
            throw new AssertionError("register verify() must never be called for custom workflow adapter");
        }
        @Override public void outputDotFile(String path) { }
        @Override public Map<String, Long> getProfileInfo() { return Map.of(); }
    }

    @Test
    void newWorkloadNeedsNoPublicCheckerInterfaceExpansion() throws Exception {
        String key = "TOY_WORKFLOW_EXTENSION_TEST";
        var adapter = HistoryAdapter.of(ToyWorkflowHistory.class, ToyWorkflowChecker.class, (c, h, ctx) -> {
            ToyWorkflowChecker.VERIFY_COUNT.incrementAndGet();
            return !h.difference().isEmpty();
        });
        var module = new CheckerModule("ToyWorkflowChecker", ToyWorkflowChecker.class, ToyWorkflowChecker::new,
                Map.<String, HistoryAdapter<?, ?>>of("toy-workflow", adapter));
        var entry = new CheckerCatalog.Entry(key, "ToyWorkflowChecker", IsolationLevel.SNAPSHOT_ISOLATION,
                "ToyWorkflow", CheckerRuntime.JVM, ProcessIsolationPolicy.NEVER, List.of("toy-workflow"),
                List.of("none"), false);
        try (var ignored = CheckerCatalog.register(entry, module)) {
            int start = ToyWorkflowChecker.VERIFY_COUNT.get();
            try (var outcome = CheckerRunner.runSelected(CheckRequest.builder()
                    .selectionKey(key).format("toy-workflow").input(new ToyWorkflowHistory(null))
                    .timeoutMs(0L).build())) {
                assertEquals(CheckerStatus.ACCEPT, outcome.getResult().getStatus(), outcome.getResult().getError());
            }
            assertEquals(start + 1, ToyWorkflowChecker.VERIFY_COUNT.get(),
                    "custom workload verified through adapter without touching Checker interface");

            // Incomplete observation metadata skips before adapter verify is ever invoked
            try (var outcome = CheckerRunner.runSelected(CheckRequest.builder()
                    .selectionKey(key).format("toy-workflow").input(new ToyWorkflowHistory("partial projection"))
                    .timeoutMs(0L).build())) {
                assertEquals(CheckerStatus.SKIPPED, outcome.getResult().getStatus());
                assertEquals("partial projection", outcome.getResult().getSkippedReason());
            }
            assertEquals(start + 1, ToyWorkflowChecker.VERIFY_COUNT.get(),
                    "incomplete history must never reach checker verification");
        }
    }

    @Test
    @Tag("slow")
    void customWorkerLoaderRehydratesDtoInsideIsolatedWorker(@TempDir Path dir) throws Exception {
        Path source = dir.resolve("custom_payload.txt");
        Files.writeString(source, "custom-payload-works\n");
        Properties config = new Properties();
        config.setProperty("probe.expected_text", "custom-payload-works");

        var input = new ProbeCheckerExtensions.WorkerPayload("ignored-in-parent", ProcessHandle.current().pid());
        try (var outcome = CheckerRunner.runSelected(CheckRequest.builder()
                .selectionKey("WORKER_LOADER_PROBE_TEST")
                .format("worker-custom")
                .input(input)
                .config(config)
                .timeoutMs(0L) // ALWAYS policy still isolates with timeout=0
                .historySource(source)
                .archive(dir)
                .build())) {
            CheckerResult result = outcome.getResult();
            assertEquals(CheckerStatus.ACCEPT, result.getStatus(), result.getError());
            Long checkerPid = result.getStagesMs().get("checker_pid");
            assertNotNull(checkerPid);
            assertNotEquals(ProcessHandle.current().pid(), checkerPid,
                    "checker ran inside worker JVM, not parent");
            assertNull(outcome.archiveCounterexample(dir.resolve("bug")));
        }
    }

    @Test
    @Tag("slow")
    void checkerConfigIsIdenticalInProcessAndWorkerWithoutSecrets(@TempDir Path dir) throws Exception {
        var history = new History<Long, Long>();
        var session = history.addSession(1L);
        var txn = history.addTransaction(session, 1L);
        txn.setSuccess(true);
        history.addOperation(txn, Operation.Type.WRITE, 1L, 1L);

        Path inProcessCapture = dir.resolve("in_process.properties");
        Path isolatedCapture = dir.resolve("isolated.properties");

        Properties base = new Properties();
        base.setProperty("db.password", "superSecretPassword99");
        base.setProperty("db.url", "jdbc:postgresql://user:superSecretPassword99@127.0.0.1:5432/testdb");
        base.setProperty("custom.endpoint", "https://alice:superSecretPassword99@example.internal/api");
        base.setProperty("checker.isolation", "POLYSI+_SNAPSHOT_ISOLATION"); // non-conflicting selection key must be pinned to enum
        base.setProperty("probe.custom", "custom-kept-123");
        base.setProperty("probe.capture_path", inProcessCapture.toString());

        CheckerResult inProcess;
        try (var outcome = CheckerRunner.runSelected(CheckRequest.builder()
                .selectionKey("SANITIZE_PROBE_TEST").format("text").input(history).config(base)
                .historySha256("cfg-sha").timeoutMs(0L).archive(dir).build())) {
            inProcess = outcome.getResult();
            assertEquals(CheckerStatus.ACCEPT, inProcess.getStatus(), inProcess.getError());
            assertEquals(ProcessHandle.current().pid(), inProcess.getStagesMs().get("captured_pid"),
                    "timeoutMs=0 with ON_TIMEOUT runs in caller JVM");
        }

        Properties isoConfig = (Properties) base.clone();
        isoConfig.setProperty("probe.capture_path", isolatedCapture.toString());
        CheckerResult isolated;
        try (var outcome = CheckerRunner.runSelected(CheckRequest.builder()
                .selectionKey("SANITIZE_PROBE_TEST").format("text").input(history).config(isoConfig)
                .historySha256("cfg-sha").timeoutMs(60_000L).archive(dir).build())) {
            isolated = outcome.getResult();
            assertEquals(CheckerStatus.ACCEPT, isolated.getStatus(), isolated.getError());
            assertNotEquals(ProcessHandle.current().pid(), isolated.getStagesMs().get("captured_pid"),
                    "timeoutMs>0 with ON_TIMEOUT runs in a dedicated worker JVM");
        }

        Properties p1 = loadProperties(inProcessCapture);
        Properties p2 = loadProperties(isolatedCapture);
        for (Properties p : List.of(p1, p2)) {
            assertEquals("custom-kept-123", p.getProperty("probe.custom"));
            assertEquals("SNAPSHOT_ISOLATION", p.getProperty("checker.isolation"),
                    "isolation pinned to resolved entry isolation, not conflicting caller string");
            assertEquals("text", p.getProperty("history.type"));
            assertNull(p.getProperty("db.password"), "db.password never reaches checker config");
            assertNull(p.getProperty("db.url"), "credential-bearing jdbc URL never reaches checker config");
            assertNull(p.getProperty("custom.endpoint"), "userinfo secret in URL never reaches checker config");
            for (String key : p.stringPropertyNames()) {
                assertFalse(p.getProperty(key).contains("superSecretPassword99"),
                        "secret value leaked into config key " + key);
            }
        }
        // Worker pins history.path to its local input file; in-process keeps caller path if provided.
        assertNotNull(p2.getProperty("history.path"));
        p1.remove("captured_pid");
        p2.remove("captured_pid");
        p1.remove("history.path");
        p2.remove("history.path");
        p1.remove("probe.capture_path");
        p2.remove("probe.capture_path");
        assertEquals(p1.stringPropertyNames(), p2.stringPropertyNames(), "identical checker config key sets");
        for (String k : p1.stringPropertyNames()) {
            assertEquals(p1.getProperty(k), p2.getProperty(k), "config mismatch for key " + k);
        }
        assertEquals(inProcess.getStatus(), isolated.getStatus());
        assertEquals(inProcess.getAssumptions(), isolated.getAssumptions());
        assertEquals(inProcess.getChecker(), isolated.getChecker());
    }

    private static Properties loadProperties(Path file) throws java.io.IOException {
        Properties p = new Properties();
        try (var in = Files.newInputStream(file)) {
            p.load(in);
        }
        return p;
    }
}
