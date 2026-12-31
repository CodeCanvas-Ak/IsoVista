package c1sample;


import run.RuntimeDataSerializer;
import checker.CheckerCatalog;
import checker.result.CheckRequest;
import checker.result.CheckerRunner;
import checker.result.CheckerStatus;
import config.Config;
import history.History;
import history.loader.TextHistoryLoader;
import org.junit.jupiter.api.Tag;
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

import static org.junit.jupiter.api.Assertions.*;

/** C1 acceptance: external tool integration via checker.isolation with zero edits to generic runner/Main. */
class C1SampleIntegrationTest {

    @TempDir
    Path dir;

    private static final String ACCEPT_BODY = "w(1,10,0,1)\nw(2,20,1,2)\n";
    private static final String REJECT_BODY = "w(1,10,0,1)\nw(1,20,1,2)\n";

    @Test
    void c1AdapterCodeIsWithin200LineBudgetAndSeparatedFromToolAlgorithm() throws Exception {
        int adapterLines = Files.readAllLines(resolveRepoFile("src/test/java/c1sample/C1SampleAdapter.java")).size();
        int extensionLines = Files.readAllLines(resolveRepoFile("src/test/java/c1sample/C1SampleExtension.java")).size();
        assertTrue(adapterLines <= 200, "C1SampleAdapter.java must be <=200 lines, actual=" + adapterLines);
        assertTrue(adapterLines + extensionLines <= 200,
                "C1 adapter + SPI registration combined must be <=200 lines, actual=" + (adapterLines + extensionLines));
        assertTrue(adapterLines > 60, "sanity check: adapter budget assertion measured real code");
    }

    @Test
    void c1InProcessAcceptRejectCounterexampleAndPerformanceStages() throws Exception {
        History<?, ?> good = loadText(ACCEPT_BODY, "good.txt");
        History<?, ?> bad = loadText(REJECT_BODY, "bad.txt");
        Properties config = new Properties();

        // ON_TIMEOUT policy with timeoutMs=0 runs in-process
        try (var accept = CheckerRunner.runSelected(CheckRequest.builder()
                .selectionKey(C1SampleAdapter.SELECTION_ON_TIMEOUT).format("text").input(good)
                .config(config).historySha256("c1-good-sha").timeoutMs(0L).archive(dir).build())) {
            assertEquals(CheckerStatus.ACCEPT, accept.getResult().getStatus(), accept.getResult().getError());
            assertEquals("c1-good-sha", accept.getResult().getHistorySha256());
            assertTrue(accept.getResult().getStagesMs().containsKey("tool_parse_ms"), accept.getResult().getStagesMs().toString());
            assertTrue(accept.getResult().getStagesMs().containsKey("tool_verify_ms"));
            assertTrue(accept.getResult().getDurationMs() >= 0L);
            assertEquals(ProcessHandle.current().pid(), accept.getResult().getStagesMs().get("runner_pid"));
            assertNull(accept.archiveCounterexample(dir.resolve("should-not-exist")));
        }

        Path bugDir = dir.resolve("bug_reject");
        try (var reject = CheckerRunner.runSelected(CheckRequest.builder()
                .selectionKey(C1SampleAdapter.SELECTION_ON_TIMEOUT).format("text").input(bad)
                .config(config).historySha256("c1-bad-sha").timeoutMs(0L).archive(dir).build())) {
            assertEquals(CheckerStatus.REJECT, reject.getResult().getStatus(), reject.getResult().getError());
            assertEquals("C1Sample", reject.getResult().getChecker());
            assertEquals("dot", reject.getResult().getCounterexampleFormat());
            String ref = reject.archiveCounterexample(bugDir);
            assertEquals("conflict.dot", ref);
            Path dot = bugDir.resolve("conflict.dot");
            assertTrue(Files.isRegularFile(dot));
            String dotText = Files.readString(dot);
            assertTrue(dotText.contains("digraph") && dotText.contains("->"), dotText);
        }
    }

    @Test
    @Tag("slow")
    void c1AlwaysPolicyRunsExternalToolInsideIsolatedWorkerJvm() throws Exception {
        History<?, ?> bad = loadText(REJECT_BODY, "bad_always.txt");
        Path bugDir = dir.resolve("bug_always");
        // ALWAYS policy isolates even with timeoutMs=0 (worker budget defaults safely, no 1ms timeout).
        try (var outcome = CheckerRunner.runSelected(CheckRequest.builder()
                .selectionKey(C1SampleAdapter.SELECTION_ALWAYS).format("text").input(bad)
                .config(new Properties()).timeoutMs(0L).archive(dir).build())) {
            assertEquals(CheckerStatus.REJECT, outcome.getResult().getStatus(), outcome.getResult().getError());
            assertEquals(CheckerCatalog.require(C1SampleAdapter.SELECTION_ALWAYS).getChecker(), outcome.getResult().getChecker());
            assertNotEquals(ProcessHandle.current().pid(), outcome.getResult().getStagesMs().get("runner_pid"),
                    "ALWAYS policy executes C1 inside isolated worker JVM");
            String ref = outcome.archiveCounterexample(bugDir);
            assertEquals("conflict.dot", ref, "counterexample produced inside worker must be archived after worker close");
            assertTrue(Files.isRegularFile(bugDir.resolve("conflict.dot")));
        }
    }

    @Test
    @Tag("slow")
    void c1ExternalToolFailureAndTimeoutAreNonVerdictStatuses() throws Exception {
        History<?, ?> bad = loadText(REJECT_BODY, "bad_fail.txt");

        // Tool exits non-zero: must return ERROR, never REJECT.
        Properties failProps = new Properties();
        failProps.setProperty("c1.sample.fail", "true");
        try (var outcome = CheckerRunner.runSelected(CheckRequest.builder()
                .selectionKey(C1SampleAdapter.SELECTION_ON_TIMEOUT).format("text").input(bad)
                .config(failProps).timeoutMs(0L).build())) {
            assertEquals(CheckerStatus.ERROR, outcome.getResult().getStatus());
            assertNotNull(outcome.getResult().getError());
            assertTrue(outcome.getResult().getError().contains("exit code 3"), outcome.getResult().getError());
            assertNull(outcome.getResult().getCounterexampleRef());
        }

        // Tool hangs beyond budget under ON_TIMEOUT: must kill worker tree and return TIMEOUT, never REJECT/ACCEPT.
        Properties slowProps = new Properties();
        slowProps.setProperty("c1.sample.sleep_ms", "12000");
        long start = System.nanoTime();
        try (var outcome = CheckerRunner.runSelected(CheckRequest.builder()
                .selectionKey(C1SampleAdapter.SELECTION_ON_TIMEOUT).format("text").input(bad)
                .config(slowProps).timeoutMs(1500L).build())) {
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertEquals(CheckerStatus.TIMEOUT, outcome.getResult().getStatus(), outcome.getResult().getError());
            assertTrue(outcome.getResult().getError().contains("exceeded 1500 ms"), outcome.getResult().getError());
            assertTrue(elapsedMs < 15_000L, "worker and external child tool must be killed near timeout budget");
        }
        assertNoLingeringC1ToolProcess("c1.sample.sleep_ms");
    }

    @Test
    void c1ConfigCredentialsAreNotPassedToAdapterEnvironment() throws Exception {
        History<?, ?> good = loadText(ACCEPT_BODY, "good_secret.txt");
        Properties props = new Properties();
        props.setProperty("db.password", "c1SecretDbPassword");
        props.setProperty("db.url", "jdbc:postgresql://u:c1SecretDbPassword@localhost/db");
        props.setProperty("c1.sample.sleep_ms", "0"); // non-secret custom key passes through to adapter/tool
        try (var outcome = CheckerRunner.runSelected(CheckRequest.builder()
                .selectionKey(C1SampleAdapter.SELECTION_ON_TIMEOUT).format("text").input(good)
                .config(props).timeoutMs(0L).build())) {
            assertEquals(CheckerStatus.ACCEPT, outcome.getResult().getStatus(), outcome.getResult().getError());
        }
    }

    @Test
    @Tag("slow")
    void c1SelectionKeyWorksThroughUnmodifiedMainCliSubprocess() throws Exception {
        Path configFile = dir.resolve("c1.properties");
        Path historyFile = dir.resolve("history_source.txt");
        Files.writeString(historyFile, REJECT_BODY);
        Properties p = new Properties();
        p.setProperty(Config.DB_TYPE, "NONE");
        p.setProperty(Config.WORKLOAD_SKIP_GENERATION, "true");
        p.setProperty(Config.HISTORY_TYPE, "text");
        p.setProperty(Config.HISTORY_PATH, historyFile.toString());
        p.setProperty(Config.CHECKER_ISOLATION, C1SampleAdapter.SELECTION_ON_TIMEOUT);
        p.setProperty(Config.OUTPUT_PATH, dir.resolve("archived_runs").toAbsolutePath().toString());
        try (var out = Files.newOutputStream(configFile)) {
            p.store(out, "C1 subprocess config");
        }

        Path stdout = dir.resolve("main.stdout");
        Path stderr = dir.resolve("main.stderr");
        List<String> cmd = new ArrayList<>(List.of(javaBinary(), "--enable-native-access=ALL-UNNAMED",
                "-cp", testClasspath(), "Main", configFile.toAbsolutePath().toString()));
        Process process = new ProcessBuilder(cmd).directory(dir.toFile())
                .redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
        try {
            assertTrue(process.waitFor(120, TimeUnit.SECONDS), "Main subprocess timed out");
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
        String allOutput = Files.readString(stdout) + "\n" + Files.readString(stderr);
        assertEquals(0, process.exitValue(), () -> "Main failed: " + tail(allOutput));

        // Main writes current/ then RuntimeDataSerializer archives artifacts into output.path/<run_id>/.
        List<Path> metadataFiles;
        try (var walk = Files.walk(dir)) {
            metadataFiles = walk.filter(file -> file.getFileName().toString().equals("bug.json")).toList();
        }
        assertEquals(1, metadataFiles.size(), "Main archived exactly one bug.json; output tail: " + tail(allOutput));
        Path bugDir = metadataFiles.get(0).getParent();
        assertTrue(Files.isRegularFile(bugDir.resolve("conflict.dot")), "Main archived C1 conflict.dot");
        assertTrue(Files.isRegularFile(bugDir.resolve("bug_hist.txt")), "Main archived bug_hist.txt");
        String metadata = Files.readString(bugDir.resolve("bug.json"));
        assertTrue(metadata.contains("\"checker\"") && metadata.contains("C1Sample"), metadata);
        assertTrue(metadata.contains("conflict.dot"), metadata);
    }

    private static void assertNoLingeringC1ToolProcess(String configKey) throws Exception {
        // Our timed-out tool slept 12s; after worker tree kill no tool child should still be alive.
        Thread.sleep(500L);
        long selfPid = ProcessHandle.current().pid();
        var lingering = ProcessHandle.allProcesses()
                .filter(h -> h.pid() != selfPid)
                .filter(h -> h.info().commandLine().orElse("").contains("c1sample.C1SampleTool"))
                .filter(ProcessHandle::isAlive)
                .toList();
        assertTrue(lingering.isEmpty(), "timed-out C1 tool child processes must be terminated: " + lingering);
    }

    private History<?, ?> loadText(String body, String fileName) throws Exception {
        Path file = dir.resolve(fileName);
        Files.writeString(file, body);
        return new TextHistoryLoader().loadHistory(file.toString());
    }

    private static String javaBinary() {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        return Paths.get(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
    }

    private static String testClasspath() {
        Set<String> entries = new LinkedHashSet<>();
        for (String source : List.of(System.getProperty("java.class.path", ""),
                System.getProperty("surefire.test.class.path", ""))) {
            for (String part : source.split(Pattern.quote(File.pathSeparator))) {
                if (!part.isEmpty()) entries.add(Paths.get(part).toAbsolutePath().normalize().toString());
            }
        }
        return String.join(File.pathSeparator, entries);
    }

    private static Path resolveRepoFile(String rel) {
        Path direct = Paths.get(rel);
        return Files.exists(direct) ? direct : Paths.get("..").resolve(rel);
    }

    private static String tail(String s) {
        return s.length() <= 2000 ? s : s.substring(s.length() - 2000);
    }

}
