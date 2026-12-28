package checker.result;

import checker.IsolationLevel;
import checker.VeriStrong_SER.SMTCheckerSER;
import checker.VeriStrong_SI.SMTCheckerSI;
import history.History;
import history.loader.TextHistoryLoader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

@Tag("native")
class IsolatedNativeSMTIntegrationTest {
    @TempDir
    Path dir;

    private static Path repoRoot() {
        return Path.of(System.getProperty("user.dir"));
    }

    private History<Long, Long> loadCase(String caseId) throws Exception {
        Path file = repoRoot().resolve("benchmarks").resolve("regression").resolve(caseId).resolve("history.txt");
        assertTrue(Files.isRegularFile(file), "missing regression history: " + file);
        return new TextHistoryLoader().loadHistory(file.toString());
    }

    @Test
    void checksLongUpdateChainWithAndWithoutFinalWriteConflict() throws Exception {
        for (var status : new CheckerStatus[]{CheckerStatus.ACCEPT, CheckerStatus.REJECT}) {
            String id = status == CheckerStatus.ACCEPT ? "si-long-accept" : "si-long-reject";
            assertCase("SMT_SI", new SMTCheckerSI<Long, Long>(new Properties()),
                    IsolationLevel.SNAPSHOT_ISOLATION, "POLYSI+_SNAPSHOT_ISOLATION", id, status);
        }
    }

    @Test
    void rejectsInconsistentThreeWriterOrder() throws Exception {
        assertCase("SMT_SI", new SMTCheckerSI<Long, Long>(new Properties()),
                IsolationLevel.SNAPSHOT_ISOLATION, "POLYSI+_SNAPSHOT_ISOLATION", "si-write-chain", CheckerStatus.REJECT);
    }

    @Test
    void rejectsInconsistentOrderWithBlindWrites() throws Exception {
        assertCase("SMT_SI", new SMTCheckerSI<Long, Long>(new Properties()),
                IsolationLevel.SNAPSHOT_ISOLATION, "POLYSI+_SNAPSHOT_ISOLATION", "si-write-chain-blind", CheckerStatus.REJECT);
    }

    @Test
    void rejectsConcurrentUpdatesFromTheSameVersion() throws Exception {
        assertCase("SMT_SI", new SMTCheckerSI<Long, Long>(new Properties()),
                IsolationLevel.SNAPSHOT_ISOLATION, "POLYSI+_SNAPSHOT_ISOLATION", "si-lost-update", CheckerStatus.REJECT);
    }

    @Test
    void smtSiIsolatedMatchesInProcessAndArchivesCounterexample() throws Exception {
        assertCase("SMT_SI", new SMTCheckerSI<Long, Long>(new Properties()),
                IsolationLevel.SNAPSHOT_ISOLATION, "POLYSI+_SNAPSHOT_ISOLATION", "si-valid-accept", CheckerStatus.ACCEPT);
        assertCase("SMT_SI", new SMTCheckerSI<Long, Long>(new Properties()),
                IsolationLevel.SNAPSHOT_ISOLATION, "POLYSI+_SNAPSHOT_ISOLATION", "si-dgraph-reject", CheckerStatus.REJECT);
    }

    @Test
    void smtSerIsolatedMatchesInProcessAndArchivesCounterexample() throws Exception {
        assertCase("SMT_SER", new SMTCheckerSER<Long, Long>(new Properties()),
                IsolationLevel.SERIALIZABLE, "SERIALIZABLE", "ser-valid-accept", CheckerStatus.ACCEPT);
        assertCase("SMT_SER", new SMTCheckerSER<Long, Long>(new Properties()),
                IsolationLevel.SERIALIZABLE, "SERIALIZABLE", "ser-pg-reject", CheckerStatus.REJECT);
    }

    private void assertCase(String label, checker.Checker<Long, Long> prototype, IsolationLevel level,
                            String config, String caseId, CheckerStatus expected) throws Exception {
        assertTrue(IsolatedCheckerRunner.shouldIsolate(prototype, "text", 120000L),
                label + " should use isolated runner with timeout");
        History<Long, Long> history = loadCase(caseId);
        CheckerResult baseline = CheckerRunner.run(prototype, level, config, history, "text", "sha-" + caseId, 0L);
        assertEquals(expected, baseline.getStatus(), "in-process baseline for " + caseId);

        Path bugDir = dir.resolve(label + "-" + caseId);
        Files.createDirectories(bugDir);
        try (IsolatedCheckerRunner.IsolatedRun run = IsolatedCheckerRunner.runIsolated(
                prototype, level, config, new Properties(), history, "text", "sha-" + caseId, 120000L)) {
            CheckerResult result = run.getResult();
            assertEquals(expected, result.getStatus(), "isolated verdict for " + caseId + ": " + result.getError());
            assertEquals(baseline.getStatus(), result.getStatus());
            assertEquals("sha-" + caseId, result.getHistorySha256());
            assertEquals(label, result.getChecker());
            if (expected == CheckerStatus.ACCEPT) {
                assertNull(run.copyCounterexampleTo(bugDir));
            } else {
                String ref = run.copyCounterexampleTo(bugDir);
                assertNotNull(ref, "expected archived counterexample for " + caseId);
                Path dot = bugDir.resolve(ref);
                assertTrue(Files.isRegularFile(dot) && Files.size(dot) > 0L, "non-empty DOT required");
                String content = Files.readString(dot);
                assertTrue(content.contains("digraph") || content.contains("strict digraph"),
                        "DOT content must be a graph: " + content.substring(0, Math.min(80, content.length())));
            }
        }
        assertFalse(Files.list(Path.of(System.getProperty("java.io.tmpdir")))
                .anyMatch(p -> p.getFileName().toString().startsWith("isovista-checker-jvm-")),
                "isolated work directories must be cleaned up");
    }
}
