package checker.result;

import checker.Checker;
import checker.IsolationLevel;
import exceptions.NotImplementedException;
import history.History;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CheckerRunnerTest {
    @TempDir
    Path tempDir;

    public static class StubChecker implements Checker<Object, Object> {
        private final boolean verdict;
        private long sleepMs;
        private Throwable failure;
        private boolean dotImplemented = true;
        private boolean profileFails;
        private String format = "dot";

        private StubChecker(boolean verdict) {
            this.verdict = verdict;
        }

        @Override
        public boolean verify(History<Object, Object> history) {
            if (sleepMs > 0) {
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (failure instanceof RuntimeException) {
                throw (RuntimeException) failure;
            }
            if (failure instanceof Error) {
                throw (Error) failure;
            }
            return verdict;
        }

        @Override
        public void outputDotFile(String path) {
            if (!dotImplemented) {
                throw new NotImplementedException();
            }
            try {
                Files.writeString(Path.of(path), "digraph { a -> b }");
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public Map<String, Long> getProfileInfo() {
            if (profileFails) {
                throw new IllegalStateException("no profile");
            }
            return Map.of("Construction", 5L);
        }

        @Override
        public String counterexampleFormat() {
            return format;
        }
    }

    private CheckerResult run(StubChecker checker, long timeoutMs) {
        return CheckerRunner.run(checker, IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION",
                new History<>(), "text", "abc123", timeoutMs);
    }

    @Test
    void acceptAndRejectAreVerdicts() {
        assertEquals(CheckerStatus.ACCEPT, run(new StubChecker(true), 0).getStatus());
        CheckerResult reject = run(new StubChecker(false), 0);
        assertEquals(CheckerStatus.REJECT, reject.getStatus());
        assertEquals("abc123", reject.getHistorySha256());
        assertEquals("SNAPSHOT_ISOLATION", reject.getIsolation());
        assertEquals(5L, reject.getStagesMs().get("Construction"));
    }

    @Test
    void monitorStartedInsideTimeoutWorkerReportsToCaller() {
        var profiler = util.Profiler.getInstance();
        profiler.startTick("guarded");
        try {
            var result = run(new StubChecker(true) {
                @Override public boolean verify(History<Object, Object> history) {
                    var sampler = util.Profiler.getInstance().memorySampler();
                    var monitor = new Thread(() -> sampler.accept(Long.MAX_VALUE));
                    monitor.start();
                    try {
                        monitor.join();
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                    return true;
                }
            }, 5000);
            profiler.endTick("guarded");
            assertEquals(CheckerStatus.ACCEPT, result.getStatus());
            assertEquals(Long.MAX_VALUE, profiler.getMemory("guarded"));
        } finally {
            profiler.removeTag("guarded");
        }
    }

    @Test
    void timeoutIsNotReportedAsAVerdict() {
        StubChecker checker = new StubChecker(true);
        checker.sleepMs = 5_000;

        CheckerResult result = run(checker, 100);

        assertEquals(CheckerStatus.TIMEOUT, result.getStatus());
        assertTrue(result.getDurationMs() >= 100);
        assertNotNull(result.getError());
    }

    @Test
    void outOfMemoryIsReportedSeparately() {
        StubChecker checker = new StubChecker(true);
        checker.failure = new OutOfMemoryError("boom");

        assertEquals(CheckerStatus.OOM, run(checker, 0).getStatus());
    }

    @Test
    void crashIsAnErrorAndKeepsTheCause() {
        StubChecker checker = new StubChecker(true);
        checker.failure = new IllegalStateException("monosat missing");

        CheckerResult result = run(checker, 0);
        assertEquals(CheckerStatus.ERROR, result.getStatus());
        assertTrue(result.getError().contains("monosat missing"));
    }

    @Test
    void incompatibleHistoryIsSkippedBeforeVerification() throws Exception {
        String key = "STUB_INCOMPAT_SKIP_TEST";
        var module = new checker.CheckerModule("StubIncompat", StubChecker.class, p -> new StubChecker(true),
                Map.<String, checker.HistoryAdapter<?, ?>>of("elle", checker.HistoryAdapter.of(History.class,
                        StubChecker.class, (c, h, ctx) -> c.verify(h))));
        var entry = new checker.CheckerCatalog.Entry(key, "StubIncompat", IsolationLevel.SNAPSHOT_ISOLATION,
                "StubIncompat", checker.CheckerRuntime.JVM, checker.ProcessIsolationPolicy.NEVER,
                java.util.List.of("elle"), java.util.List.of("dot"), false);
        try (var ignored = checker.CheckerCatalog.register(entry, module)) {
            try (var outcome = CheckerRunner.runSelected(CheckRequest.builder()
                    .selectionKey(key).format("text").input(new History<>()).timeoutMs(0L).build())) {
                CheckerResult result = outcome.getResult();
                assertEquals(CheckerStatus.SKIPPED, result.getStatus());
                assertTrue(result.getSkippedReason().contains("text"), result.getSkippedReason());
                assertNull(result.getError());
            }
        }
    }

    @Test
    void profileFailureDoesNotTurnAVerdictIntoAnError() {
        StubChecker checker = new StubChecker(true);
        checker.profileFails = true;

        CheckerResult result = run(checker, 0);
        assertEquals(CheckerStatus.ACCEPT, result.getStatus());
        assertTrue(result.getStagesMs().isEmpty());
    }

    @Test
    void counterexampleIsArchivedAndReferenced() {
        StubChecker checker = new StubChecker(false);
        CheckerResult result = run(checker, 0);

        String reference = CheckerRunner.archiveCounterexample(result, checker, tempDir);

        assertEquals("conflict.dot", reference);
        assertEquals("conflict.dot", result.getCounterexampleRef());
        assertTrue(Files.isRegularFile(tempDir.resolve("conflict.dot")));
    }

    @Test
    void emptyGraphCannotReuseAnEarlierWitness() throws Exception {
        var checker = new StubChecker(false) {
            @Override public void outputDotFile(String path) {
                try {
                    Files.createFile(Path.of(path));
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        var dot = Files.writeString(tempDir.resolve("conflict.dot"), "digraph { a -> b }");
        var result = run(checker, 0);
        assertNull(CheckerRunner.archiveCounterexample(result, checker, tempDir));
        assertNull(result.getCounterexampleRef());
        assertFalse(Files.exists(dot));
    }

    @Test
    void unregisteredPredicateHistoryReturnsErrorInsteadOfEscaping() {
        history.PredicateHistory<Object> unregistered = new history.PredicateHistory<Object>() {
            @Override public String incompleteReason() { return null; }
            @Override public Map<String, Object> difference() { return Map.of(); }
            @Override public String diffFile() { return "diff.json"; }
        };

        CheckerResult result = CheckerRunner.runPredicate(new StubChecker(true), IsolationLevel.SNAPSHOT_ISOLATION,
                "SNAPSHOT_ISOLATION", unregistered, "sha-p1", 0L, tempDir);

        assertEquals(CheckerStatus.ERROR, result.getStatus());
        assertNotNull(result.getError());
        assertTrue(result.getError().contains("Unregistered history"), result.getError());
        assertEquals("sha-p1", result.getHistorySha256());
    }

    @Test
    void predicateLimitationFailureReturnsErrorInsteadOfEscaping() throws Exception {
        var range = history.RangeHistory.load(Path.of("benchmarks/regression/range-stable/history.json"));
        assertNull(range.incompleteReason(), "fixture must be complete so limitation() is reached");
        String key = "STUB_LIMIT_FAILURE_TEST";
        var module = new checker.CheckerModule("StubLimFail", StubChecker.class, p -> new StubChecker(true),
                Map.<String, checker.HistoryAdapter<?, ?>>of("range", checker.HistoryAdapter.limited(
                        history.RangeHistory.class, StubChecker.class,
                        h -> { throw new IllegalStateException("limitation boom"); },
                        (c, h, ctx) -> true)));
        var entry = new checker.CheckerCatalog.Entry(key, "StubLimFail", IsolationLevel.SNAPSHOT_ISOLATION,
                "StubLimFail", checker.CheckerRuntime.JVM, checker.ProcessIsolationPolicy.NEVER,
                java.util.List.of("range"), java.util.List.of("dot"), false);
        try (var ignored = checker.CheckerCatalog.register(entry, module)) {
            try (var outcome = CheckerRunner.runSelected(CheckRequest.builder()
                    .selectionKey(key).format("range").input(range).historySha256("sha-lim").timeoutMs(0L).build())) {
                CheckerResult result = outcome.getResult();
                assertEquals(CheckerStatus.ERROR, result.getStatus());
                assertNotNull(result.getError());
                assertTrue(result.getError().contains("limitation boom"), result.getError());
            }
        }
    }

    @Test
    void registeredPredicateKeepsTypeAssumption() throws Exception {
        var range = history.RangeHistory.load(Path.of("benchmarks/regression/range-stable/history.json"));
        var result = CheckerRunner.runPredicate(new checker.RangeSnapshot(new java.util.Properties()),
                IsolationLevel.SNAPSHOT_ISOLATION, "RANGE_SNAPSHOT_ISOLATION", range, "sha-ok", 5000L, tempDir);

        assertEquals(CheckerStatus.ACCEPT, result.getStatus(), result.getError());
        assertTrue(result.getAssumptions().stream().anyMatch(a -> a.contains("Two identical inclusive scans")),
                "range predicate assumption must be preserved: " + result.getAssumptions());
    }

    @Test
    void missingCounterexampleOutputIsRecordedNotFabricated() {
        StubChecker checker = new StubChecker(false);
        checker.dotImplemented = false;
        CheckerResult result = run(checker, 0);

        String reference = CheckerRunner.archiveCounterexample(result, checker, tempDir);

        assertNull(reference);
        assertEquals("none", result.getCounterexampleFormat());
        assertNotNull(result.getCounterexampleNote());
        assertFalse(Files.exists(tempDir.resolve("conflict.dot")));
    }
}
