package checker;

import config.Config;
import history.History;
import history.loader.TextHistoryLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class NativeSMTCheckerTempCleanupTest {
    @TempDir
    Path workDir;

    @Test
    void solverScratchFilesDoNotMaskVerdictOrExceptionAndLeaveNoTempDirs() throws IOException {
        Path historyFile = workDir.resolve("history.txt");
        Files.writeString(historyFile, "w(1,1,0,0)\nw(2,1,0,1)\n");
        History<Long, Long> history = new TextHistoryLoader().loadHistory(historyFile.toString());
        Set<Path> before = smtTempDirs();

        var passing = new TestSmtChecker("true", false);
        assertTrue(passing.verify(history), "extra solver files must not mask a true verdict");

        var failing = new TestSmtChecker("false", true);
        IllegalStateException boom = assertThrows(IllegalStateException.class, () -> failing.verify(history));
        assertEquals("solver boom", boom.getMessage(), "original solver exception must propagate, not DirectoryNotEmptyException");
        assertEquals(before, smtTempDirs(), "isovista-smt temp directories must not leak");
    }

    private static Set<Path> smtTempDirs() throws IOException {
        try (var entries = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            return entries.filter(p -> p.getFileName().toString().startsWith("isovista-smt-"))
                    .map(p -> p.toAbsolutePath().normalize()).collect(Collectors.toSet());
        }
    }

    private static final class TestSmtChecker extends NativeSMTChecker<Long, Long> {
        private final boolean verdict;
        private final boolean throwBoom;

        TestSmtChecker(String verdict, boolean throwBoom) {
            super(configFor(verdict));
            this.verdict = Boolean.parseBoolean(verdict);
            this.throwBoom = throwBoom;
        }

        private static Properties configFor(String ignored) {
            Properties properties = new Properties();
            properties.setProperty(Config.HISTORY_TYPE, "text");
            return properties;
        }

        @Override
        protected void loadSolverLibrary() {
            // no-op: unit test exercises cleanup and logging without loading native monosat
        }

        @Override
        protected boolean solve(String path, String historyType, String profilePath) throws RuntimeException {
            try {
                Path dir = Path.of(path).getParent();
                Files.writeString(dir.resolve("solver-extra-scratch.bin"), "scratch");
                Files.writeString(dir.resolve("nested-dir-marker"), "x");
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            if (throwBoom) throw new IllegalStateException("solver boom");
            return verdict;
        }

        @Override
        protected String explain(History<Long, Long> input, boolean elle) {
            return "digraph {}";
        }
    }
}
