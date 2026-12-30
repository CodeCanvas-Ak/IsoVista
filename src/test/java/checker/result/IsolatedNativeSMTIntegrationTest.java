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
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

@Tag("native")
@Tag("slow")
class IsolatedNativeSMTIntegrationTest {
    @TempDir
    Path dir;

    // Transport/worker parity is checked on one accept and one reject per engine; every declared
    // SMT verdict for the remaining SI cases is enforced once by RegressionSuite --strict in CI.
    @ParameterizedTest(name = "{0} in-process and isolated")
    @CsvSource({
            "si-valid-accept, ACCEPT",
            "si-dgraph-reject, REJECT"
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
        Set<Path> workDirsBefore = workerWorkDirs();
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
        assertEquals(workDirsBefore, workerWorkDirs(),
                "isolated work directories created by this run must be cleaned up");
    }

    private static Set<Path> workerWorkDirs() throws Exception {
        try (var entries = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            return entries.filter(p -> p.getFileName().toString().startsWith("isovista-checker-jvm-"))
                    .map(p -> p.toAbsolutePath().normalize())
                    .collect(Collectors.toSet());
        }
    }
}
