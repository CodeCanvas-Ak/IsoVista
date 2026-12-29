package checker.result;

import checker.IsolationLevel;
import checker.VeriStrong_SER.SMTCheckerSER;
import checker.VeriStrong_SI.SMTCheckerSI;
import history.History;
import history.loader.TextHistoryLoader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

@Tag("native")
class IsolatedNativeSMTIntegrationTest {
    @TempDir
    Path dir;

    @ParameterizedTest(name = "{0} in-process and isolated")
    @CsvSource({
            "si-valid-accept, ACCEPT",
            "si-dgraph-reject, REJECT",
            "si-long-accept, ACCEPT",
            "si-long-reject, REJECT",
            "si-write-chain, REJECT",
            "si-write-chain-blind, REJECT",
            "si-lost-update, REJECT"
    })
    void snapshotIsolation(String caseId, CheckerStatus expected) throws Exception {
        assertCase("SMT_SI", new SMTCheckerSI<>(new Properties()), IsolationLevel.SNAPSHOT_ISOLATION,
                "POLYSI+_SNAPSHOT_ISOLATION", caseId, expected);
    }

    @ParameterizedTest(name = "{0} in-process and isolated")
    @CsvSource({"ser-valid-accept, ACCEPT", "ser-pg-reject, REJECT"})
    void serializability(String caseId, CheckerStatus expected) throws Exception {
        assertCase("SMT_SER", new SMTCheckerSER<>(new Properties()), IsolationLevel.SERIALIZABLE,
                "SERIALIZABLE", caseId, expected);
    }

    private void assertCase(String label, checker.Checker<Long, Long> prototype, IsolationLevel level,
                            String config, String caseId, CheckerStatus expected) throws Exception {
        assertTrue(IsolatedCheckerRunner.shouldIsolate(prototype, "text", 120000L),
                label + " should use isolated runner with timeout");
        Path path = Path.of("benchmarks", "regression", caseId, "history.txt");
        History<Long, Long> history = new TextHistoryLoader().loadHistory(path.toString());
        CheckerResult baseline = CheckerRunner.run(prototype, level, config, history, "text", "sha-" + caseId, 0L);
        assertEquals(expected, baseline.getStatus(), "in-process baseline for " + caseId);

        Path bugDir = dir.resolve(label + "-" + caseId);
        Files.createDirectories(bugDir);
        try (IsolatedCheckerRunner.IsolatedRun run = IsolatedCheckerRunner.runIsolated(
                prototype, level, config, new Properties(), history, "text", "sha-" + caseId, 120000L)) {
            CheckerResult result = run.getResult();
            assertEquals(expected, result.getStatus(), "isolated verdict for " + caseId + ": " + result.getError());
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
                assertTrue(content.contains("digraph"),
                        "DOT content must be a graph: " + content.substring(0, Math.min(80, content.length())));
            }
        }
        try (var entries = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            assertTrue(entries.noneMatch(p -> p.getFileName().toString().startsWith("isovista-checker-jvm-")),
                    "isolated work directories must be cleaned up");
        }
    }
}
