package checker.Viper;

import checker.IsolationLevel;
import checker.result.CheckerResult;
import checker.result.CheckerRunner;
import checker.result.CheckerStatus;
import history.History;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ViperTest {

    @TempDir
    Path tempDir;

    @Test
    void failedCheckCannotReuseAnEarlierVerdict() throws IOException {
        Path mode = tempDir.resolve("check mode");
        Path outputs = tempDir.resolve("outputs");
        Viper<Long, Long> checker = new Viper<>(new Properties(), fakeCommand(mode, outputs));

        Files.writeString(mode, "accept");
        CheckerResult accepted = run(checker);
        assertEquals(CheckerStatus.ACCEPT, accepted.getStatus());
        assertEquals(Map.of("Construction", 125L, "Encoding", 250L, "Solving", 500L), accepted.getStagesMs());

        Files.writeString(mode, "fail");
        CheckerResult failed = run(checker);
        assertEquals(CheckerStatus.ERROR, failed.getStatus());
        assertTrue(failed.getError().contains("deterministic failure"));
        assertTrue(failed.getStagesMs().isEmpty());

        List<String> usedOutputs = Files.readAllLines(outputs);
        assertEquals(2, usedOutputs.size());
        assertNotEquals(usedOutputs.get(0), usedOutputs.get(1));
        for (String path : usedOutputs) {
            assertFalse(Files.exists(Path.of(path).getParent()));
        }
    }

    @Test
    void successfulExitRequiresResultWithBooleanVerdict() throws IOException {
        Path mode = tempDir.resolve("check mode");
        Viper<Long, Long> checker = new Viper<>(new Properties(),
                fakeCommand(mode, tempDir.resolve("outputs")));

        Files.writeString(mode, "missing");
        assertEquals(CheckerStatus.ERROR, run(checker).getStatus());

        Files.writeString(mode, "ambiguous");
        assertEquals(CheckerStatus.ERROR, run(checker).getStatus());

        Files.writeString(mode, "reject");
        CheckerResult rejected = run(checker);
        assertEquals(CheckerStatus.REJECT, rejected.getStatus());
        assertTrue(rejected.getStagesMs().isEmpty());
    }

    private CheckerResult run(Viper<Long, Long> checker) {
        return CheckerRunner.run(checker, IsolationLevel.SNAPSHOT_ISOLATION, "VIPER_SNAPSHOT_ISOLATION",
                new History<Long, Long>(), "text", "history-sha256", 0);
    }

    private static List<String> fakeCommand(Path mode, Path outputs) {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        if (!Files.isExecutable(java)) {
            java = java.resolveSibling("java.exe");
        }
        return List.of(java.toString(), "-cp", System.getProperty("java.class.path"),
                FakeViper.class.getName(), mode.toString(), outputs.toString());
    }

    public static class FakeViper {
        public static void main(String[] args) throws IOException {
            List<String> options = List.of(args);
            Path perfFile = Path.of(options.get(options.indexOf("--perf_file") + 1)).toAbsolutePath();
            Files.writeString(Path.of(args[1]), perfFile + System.lineSeparator(),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            switch (Files.readString(Path.of(args[0]))) {
                case "fail":
                    System.err.println("deterministic failure");
                    System.exit(7);
                    return;
                case "missing":
                    return;
                case "ambiguous":
                    Files.writeString(perfFile, "{\"test_run\":{\"sat\":\"true\"}}\n");
                    return;
                case "reject":
                    Files.writeString(perfFile, "{\"test_run\":{\"sat\":false}}\n");
                    return;
                default:
                    Files.writeString(perfFile,
                            "{\"test_run\":{\"sat\":true,\"constructing_graph\":0.125,\"encoding\":0.25,\"solving\":0.5}}\n");
            }
        }
    }
}
