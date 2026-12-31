package run;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import config.Config;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies live progress.json writes and archive handoff without disturbing terminal metadata.json. */
class RunOrchestratorProgressTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path dir;

    @Test
    void cliRunWritesProgressSnapshotAndArchivesItWithFinishedFlag() throws Exception {
        Path historyFile = dir.resolve("small.txt");
        Files.writeString(historyFile, "w(1,10,0,1)\nr(1,10,0,1)\n");
        Properties props = new Properties();
        props.setProperty(Config.DB_TYPE, "NONE");
        props.setProperty(Config.WORKLOAD_SKIP_GENERATION, "true");
        props.setProperty(Config.HISTORY_TYPE, "text");
        props.setProperty(Config.HISTORY_PATH, historyFile.toAbsolutePath().toString());
        props.setProperty(Config.CHECKER_ISOLATION, "READ_COMMITTED");
        props.setProperty(Config.OUTPUT_PATH, dir.resolve("archived").toAbsolutePath().toString());
        Path configFile = dir.resolve("run.properties");
        try (var out = Files.newOutputStream(configFile)) {
            props.store(out, "progress test config");
        }

        Path stdout = dir.resolve("main.stdout");
        Path stderr = dir.resolve("main.stderr");
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        String javaBin = Paths.get(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
        List<String> cmd = new ArrayList<>(List.of(javaBin, "--enable-native-access=ALL-UNNAMED",
                "-cp", testClasspath(), "Main", configFile.toAbsolutePath().toString()));
        Process process = new ProcessBuilder(cmd).directory(dir.toFile())
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS), "Main subprocess timed out");
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
        String captured = Files.readString(stdout) + "\n" + Files.readString(stderr);
        assertEquals(0, process.exitValue(), () -> "Main failed: " + captured);

        // Main.main cleans ./current on success; archived progress.json remains under output.path/<run>/.
        Path archiveRoot = dir.resolve("archived");
        List<Path> runDirs;
        try (var list = Files.list(archiveRoot)) {
            runDirs = list.filter(Files::isDirectory).toList();
        }
        assertEquals(1, runDirs.size(), "expected exactly one archived run directory");
        Path runDir = runDirs.get(0);

        Path progressFile = runDir.resolve("progress.json");
        assertTrue(Files.isRegularFile(progressFile), "progress.json must be archived alongside run artifacts");
        JsonNode progress = JSON.readTree(Files.readString(progressFile));
        assertTrue(progress.get("finished").asBoolean(), "archived progress.json must be marked finished");
        assertEquals("Archive", progress.get("stage").asText());
        assertEquals(100.0, progress.get("percentage").asDouble(), 1e-9);
        assertEquals(progress.get("total_units").asLong(), progress.get("completed_units").asLong());
        assertFalse(progress.get("stages").isEmpty());

        JsonNode metadata = JSON.readTree(Files.readString(runDir.resolve("metadata.json")));
        assertEquals("Finished", metadata.get("status").asText(), "terminal metadata.json semantics unchanged");
        JsonNode runJson = JSON.readTree(Files.readString(runDir.resolve("run.json")));
        boolean listed = false;
        for (JsonNode item : runJson.get("artifacts")) {
            if ("progress.json".equals(item.asText())) {
                listed = true;
            }
        }
        assertTrue(listed, "run.json artifacts must list progress.json");
        assertFalse(Files.exists(runDir.resolve("progress.json.tmp")), "no progress tmp file in archive");
    }

    private static String testClasspath() {
        Set<String> entries = new LinkedHashSet<>();
        for (String source : List.of(System.getProperty("java.class.path", ""),
                System.getProperty("surefire.test.class.path", ""))) {
            for (String part : source.split(Pattern.quote(File.pathSeparator))) {
                if (!part.isEmpty()) {
                    entries.add(Paths.get(part).toAbsolutePath().normalize().toString());
                }
            }
        }
        return String.join(File.pathSeparator, entries);
    }
}
