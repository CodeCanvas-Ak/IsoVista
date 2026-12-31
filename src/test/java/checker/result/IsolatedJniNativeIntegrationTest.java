package checker.result;

import checker.IsolationLevel;
import checker.PolySI.PolySI;
import checker.PolySI.PolySER;
import checker.VeriStrong_SI.SMTCheckerSI;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import config.Config;
import history.DutyHistory;
import history.History;
import history.StockLevelHistory;
import history.loader.ElleHistoryLoader;
import history.loader.TextHistoryLoader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import util.RuntimeInfoRecorder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/** Native JNI end-to-end tests for generic CheckerRunner and Main CLI isolation. */
@Tag("native")
@Tag("slow")
class IsolatedJniNativeIntegrationTest {
    @TempDir
    Path dir;

    private static Path repoRoot() {
        return Path.of(System.getProperty("user.dir"));
    }

    private static Properties siProps() {
        Properties p = new Properties();
        p.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        return p;
    }

    private static Properties serProps() {
        Properties p = new Properties();
        p.setProperty(Config.CHECKER_ISOLATION, "SERIALIZABLE");
        return p;
    }

    @Test
    void polySITextViaGenericRunnerMatchesInProcessAndArchivesWorkerDot() throws Exception {
        Path caseDir = repoRoot().resolve("benchmarks/regression");
        for (String caseId : List.of("si-valid-accept", "si-dgraph-reject")) {
            History<Long, Long> history = new TextHistoryLoader()
                    .loadHistory(caseDir.resolve(caseId + "/history.txt").toString());
            CheckerResult baseline = CheckerRunner.run(new PolySI<Long, Long>(siProps()),
                    IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION", history, "text",
                    "sha-" + caseId, 0L);
            PolySI<Long, Long> callerPrototype = new PolySI<>(siProps());
            CheckerResult isolated = CheckerRunner.run(callerPrototype,
                    IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION", history, "text",
                    "sha-" + caseId, 120_000L);

            assertEquals(baseline.getStatus(), isolated.getStatus(), caseId + ": " + isolated.getError());
            assertNotEquals(CheckerStatus.ERROR, isolated.getStatus(), isolated.getError());
            assertEquals("PolySI", isolated.getChecker());
            assertEquals("SNAPSHOT_ISOLATION", isolated.getIsolation());
            assertEquals("sha-" + caseId, isolated.getHistorySha256());

            Path bugDir = dir.resolve("polysi-" + caseId);
            Files.createDirectories(bugDir);
            String ref = CheckerRunner.archiveCounterexample(isolated, callerPrototype, bugDir);
            if (baseline.getStatus() == CheckerStatus.REJECT) {
                assertEquals("conflict.dot", ref, "expected conflict.dot for " + caseId);
                Path dot = bugDir.resolve("conflict.dot");
                assertTrue(Files.isRegularFile(dot) && Files.size(dot) > 0L);
                assertTrue(Files.readString(dot).contains("digraph"));
            } else {
                assertNull(ref);
            }
        }
    }

    @Test
    void polySERTextAndPredicateViaGenericRunnerPreserveSelectionAndAssumptions() throws Exception {
        History<Long, Long> serHist = new TextHistoryLoader()
                .loadHistory(repoRoot().resolve("benchmarks/regression/ser-pg-reject/history.txt").toString());
        CheckerResult ser = CheckerRunner.run(new PolySER<Long, Long>(serProps()),
                IsolationLevel.SERIALIZABLE, "POLYSI_SERIALIZABLE", serHist, "text",
                "sha-polyser", 120_000L);
        assertEquals(CheckerStatus.REJECT, ser.getStatus(), ser.getError());
        assertEquals("POLYSI_SERIALIZABLE", ser.getIsolation(), "selection config key must be preserved");
        assertEquals("SERIALIZABLE", ser.getResolvedIsolation());
        assertEquals("PolySER", ser.getChecker());
        Path serBug = dir.resolve("polyser-bug");
        Files.createDirectories(serBug);
        String serRef = CheckerRunner.archiveCounterexample(ser, new PolySER<>(serProps()), serBug);
        assertEquals("conflict.dot", serRef, ser.getCounterexampleNote());
        assertTrue(Files.size(serBug.resolve("conflict.dot")) > 0L);

        // Predicate duty-skew: PolySER rejects, with duty_versions.txt side file and assumptions preserved.
        DutyHistory duty = DutyHistory.load(repoRoot().resolve("benchmarks/regression/duty-skew/history.json"));
        Path baseArchive = dir.resolve("duty-base-archive");
        Path isoArchive = dir.resolve("duty-iso-archive");
        Files.createDirectories(baseArchive);
        Files.createDirectories(isoArchive);
        CheckerResult baseDuty = CheckerRunner.runPredicate(new PolySER<>(serProps()),
                IsolationLevel.SERIALIZABLE, "POLYSI_SERIALIZABLE", duty, "sha-duty-ser", 0L, baseArchive);
        CheckerResult isoDuty = CheckerRunner.runPredicate(new PolySER<>(serProps()),
                IsolationLevel.SERIALIZABLE, "POLYSI_SERIALIZABLE", duty, "sha-duty-ser", 120_000L, isoArchive);

        assertEquals(CheckerStatus.REJECT, baseDuty.getStatus(), baseDuty.getError());
        assertEquals(baseDuty.getStatus(), isoDuty.getStatus(), isoDuty.getError());
        assertEquals("POLYSI_SERIALIZABLE", isoDuty.getIsolation());
        assertEquals(baseDuty.getAssumptions(), isoDuty.getAssumptions());
        assertTrue(isoDuty.getAssumptions().contains(workload.PredicateType.of(duty).assumption));
        assertTrue(Files.isRegularFile(isoArchive.resolve("duty_versions.txt")),
                "duty_versions.txt must be written back to caller archive directory");
        assertArrayEquals(Files.readAllBytes(baseArchive.resolve("duty_versions.txt")),
                Files.readAllBytes(isoArchive.resolve("duty_versions.txt")));
        Path dutyBug = dir.resolve("duty-ser-bug");
        Files.createDirectories(dutyBug);
        assertEquals("conflict.dot", CheckerRunner.archiveCounterexample(isoDuty, new PolySER<>(serProps()), dutyBug));
        assertTrue(Files.size(dutyBug.resolve("conflict.dot")) > 0L);
    }

    @Test
    void polySIPredicateStockLevelMatchesBaselineVersionsAndDot() throws Exception {
        Path caseDir = repoRoot().resolve("benchmarks/regression");
        for (String caseId : List.of("stock-stable", "stock-swap")) {
            StockLevelHistory history = StockLevelHistory.load(caseDir.resolve(caseId + "/history.json"));
            Path baseArchive = dir.resolve(caseId + "-base");
            Path isoArchive = dir.resolve(caseId + "-iso");
            Files.createDirectories(baseArchive);
            Files.createDirectories(isoArchive);

            CheckerResult base = CheckerRunner.runPredicate(new PolySI<>(siProps()),
                    IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION", history,
                    "sha-" + caseId, 0L, baseArchive);
            PolySI<Long, Long> callerPrototype = new PolySI<>(siProps());
            CheckerResult iso = CheckerRunner.runPredicate(callerPrototype,
                    IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION", history,
                    "sha-" + caseId, 120_000L, isoArchive);

            assertEquals(base.getStatus(), iso.getStatus(), caseId + ": " + iso.getError());
            assertNotEquals(CheckerStatus.SKIPPED, iso.getStatus());
            assertEquals("SNAPSHOT_ISOLATION", iso.getIsolation());
            assertEquals("sha-" + caseId, iso.getHistorySha256());
            assertEquals(base.getAssumptions(), iso.getAssumptions());
            if (Files.isRegularFile(baseArchive.resolve("stock_versions.txt"))) {
                assertTrue(Files.isRegularFile(isoArchive.resolve("stock_versions.txt")));
                assertArrayEquals(Files.readAllBytes(baseArchive.resolve("stock_versions.txt")),
                        Files.readAllBytes(isoArchive.resolve("stock_versions.txt")));
            }
            Path bugDir = dir.resolve(caseId + "-bug");
            Files.createDirectories(bugDir);
            String ref = CheckerRunner.archiveCounterexample(iso, callerPrototype, bugDir);
            if (base.getStatus() == CheckerStatus.REJECT) {
                assertEquals("conflict.dot", ref, iso.getCounterexampleNote());
                assertTrue(Files.readString(bugDir.resolve("conflict.dot")).contains("digraph"));
            } else {
                assertNull(ref);
            }
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void smtSiElleGenericRunnerMatchesInProcessBaseline() throws Exception {
        Path edn = repoRoot().resolve("benchmarks/regression/elle-internal-read-reject/history.edn");
        assertElleParityAcrossTransports("smt-internal-read", edn, new SMTCheckerSI<>(elleProps()));

        Path extraEdn = dir.resolve("elle-with-fail.edn");
        Files.writeString(extraEdn, String.join("\n",
                "{:index 1, :type :ok, :process 7, :value [ [:append 1 10] [:append 2 20]]}",
                "{:index 2, :type :ok, :process 42, :value [ [:append 1 30]]}",
                "{:index 3, :type :fail, :process 7, :value [ [:append 1 99]]}",
                "{:index 4, :type :ok, :process 7, :value [ [:r 1 [10 30]] [:r 2 [20]] ]}",
                ""));
        assertElleParityAcrossTransports("smt-elle-with-fail", extraEdn, new SMTCheckerSI<>(elleProps()));
        assertElleParityAcrossTransports("polysi-elle-with-fail", extraEdn, new PolySI<>(elleProps()));

        Path richEdn = dir.resolve("elle-rich-whitespace-aborts.edn");
        Files.writeString(richEdn, String.join("\n",
                "{:index 0, :type :ok, :process 42, :value [ [:append 1 10] [:append 2 20]]}",
                "{:index 1, :type :fail, :process 7, :value [ [:append 1 99] [:append 3 77]]}",
                "{:index 2, :type :fail, :process 99, :value [ [:append 2 98]]}",
                "{:index 3, :type :ok, :process 7, :value [ [:r 1 [10 ]] [:r 2 []] ]}",
                "{:index 4, :type :ok, :process 42, :value [ [:r 1 nil] [:r 3 [ ]]]}",
                "{:index 5, :type :ok, :process 7, :value [ [:append 1 30] [:r 1 [10 30 ]] ]}",
                ""));
        assertElleParityAcrossTransports("smt-elle-rich-lists", richEdn, new SMTCheckerSI<>(elleProps()));
        assertElleParityAcrossTransports("polysi-elle-rich-lists", richEdn, new PolySI<>(elleProps()));

        Path internalReadWithAborts = dir.resolve("elle-internal-read-with-aborts.edn");
        Files.writeString(internalReadWithAborts, String.join("\n",
                "{:index 0, :type :ok, :process 42, :value [ [:append 1 10] ]}",
                "{:index 1, :type :fail, :process 11, :value [ [:append 5 50] ]}",
                "{:index 2, :type :fail, :process 12, :value [ [:append 6 60] ]}",
                "{:index 3, :type :ok, :process 7, :value [ [:r 1 []] [:r 5 [50] ] ]}",
                ""));
        assertElleParityAcrossTransports("smt-elle-internal-read-aborts", internalReadWithAborts,
                new SMTCheckerSI<>(elleProps()));
        assertElleParityAcrossTransports("polysi-elle-internal-read-aborts", internalReadWithAborts,
                new PolySI<>(elleProps()));
    }

    private static Properties elleProps() {
        Properties p = siProps();
        p.setProperty(Config.HISTORY_TYPE, "elle");
        return p;
    }

    private static Set<String> smtTempDirs() throws IOException {
        Path tmpRoot = Path.of(System.getProperty("java.io.tmpdir"));
        if (!Files.isDirectory(tmpRoot)) {
            return Set.of();
        }
        try (var stream = Files.list(tmpRoot)) {
            return stream.map(p -> p.getFileName().toString())
                    .filter(name -> name.startsWith("isovista-smt-"))
                    .collect(Collectors.toSet());
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void assertElleParityAcrossTransports(String label, Path edn, checker.Checker prototype) throws Exception {
        Set<String> tempBefore = smtTempDirs();
        History history = new ElleHistoryLoader().loadHistory(edn.toString());
        String tag = label + "-sha";

        CheckerResult base = CheckerRunner.run(prototype, IsolationLevel.SNAPSHOT_ISOLATION,
                "POLYSI+_SNAPSHOT_ISOLATION", history, "elle", tag, 0L);
        assertTrue(base.getStatus() == CheckerStatus.REJECT || base.getStatus() == CheckerStatus.ACCEPT,
                label + " in-process baseline must reach a verdict: " + base.getStatus() + " " + base.getError());

        CheckerResult isoMemory = CheckerRunner.run(prototype, IsolationLevel.SNAPSHOT_ISOLATION,
                "POLYSI+_SNAPSHOT_ISOLATION", null, history, "elle", tag, 120_000L, null);
        CheckerResult isoSource = CheckerRunner.run(prototype, IsolationLevel.SNAPSHOT_ISOLATION,
                "POLYSI+_SNAPSHOT_ISOLATION", null, history, "elle", tag, 120_000L, edn);

        assertEquals(base.getStatus(), isoMemory.getStatus(),
                label + " isolated in-memory elle must match in-process: " + isoMemory.getError());
        assertEquals(base.getStatus(), isoSource.getStatus(),
                label + " isolated source-snapshot elle must match in-process: " + isoSource.getError());
        assertEquals(tag, isoSource.getHistorySha256());

        if (base.getStatus() == CheckerStatus.REJECT) {
            Path baseBug = dir.resolve(label + "-base-bug");
            Path memBug = dir.resolve(label + "-mem-bug");
            Path srcBug = dir.resolve(label + "-src-bug");
            Files.createDirectories(baseBug);
            Files.createDirectories(memBug);
            Files.createDirectories(srcBug);
            String baseRef = CheckerRunner.archiveCounterexample(base, prototype, baseBug);
            String memRef = CheckerRunner.archiveCounterexample(isoMemory, prototype, memBug);
            String srcRef = CheckerRunner.archiveCounterexample(isoSource, prototype, srcBug);
            assertEquals(baseRef, memRef, label + " in-memory counterexample ref parity: " + isoMemory.getCounterexampleNote());
            assertEquals(baseRef, srcRef, label + " source counterexample ref parity: " + isoSource.getCounterexampleNote());
            if (baseRef != null) {
                assertTrue(Files.size(baseBug.resolve(baseRef)) > 0L);
                assertTrue(Files.size(memBug.resolve(memRef)) > 0L);
                assertTrue(Files.size(srcBug.resolve(srcRef)) > 0L);
            }
        }

        Set<String> tempAfter = new java.util.HashSet<>(smtTempDirs());
        tempAfter.removeAll(tempBefore);
        assertTrue(tempAfter.isEmpty(),
                "NativeSMTChecker leaked isovista-smt temp directories (e.g. unremoved _ww file): " + tempAfter);
    }

    @Test
    @SuppressWarnings("unchecked")
    void mainCliIsolatesPolySITextRejectTimeoutAndPolySERDutyEndToEnd() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Path root = repoRoot();

        // 1. PolySI on text REJECT produces archived conflict.dot and bug.json.
        Path run1 = dir.resolve("cli-polysi-reject");
        Map<String, String> c1 = baseCliConfig(root.resolve("benchmarks/regression/si-dgraph-reject/history.txt"), "text");
        c1.put(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        c1.put(Config.CHECKER_TIMEOUT_MS, "120000");
        Map<String, Object> meta1 = runMainCli(run1, c1, "polysi_reject", mapper);
        List<Map<String, Object>> results1 = (List<Map<String, Object>>) meta1.get("checker_results");
        assertEquals(1, results1.size());
        assertEquals("reject", results1.get(0).get("status"), results1.get(0).toString());
        assertEquals("PolySI", results1.get(0).get("checker"));
        assertEquals("conflict.dot", results1.get(0).get("counterexample_ref"));
        Path run1Dir = run1.resolve("result").resolve("polysi_reject");
        assertTrue(Files.size(run1Dir.resolve("bug_0/conflict.dot")) > 0L);
        assertTrue(Files.isRegularFile(run1Dir.resolve("bug_0/bug_hist.txt")));
        Map<String, Object> bugMeta1 = mapper.readValue(run1Dir.resolve("bug_0/bug.json").toFile(),
                new TypeReference<Map<String, Object>>() {});
        assertEquals("conflict.dot", bugMeta1.get("counterexample"));
        assertEquals("reject", bugMeta1.get("status"));

        // 2. PolySI with 1ms timeout is hard-killed, reported timeout (not verdict), cleans temp dirs.
        Path run2 = dir.resolve("cli-polysi-timeout");
        Map<String, String> c2 = baseCliConfig(root.resolve("benchmarks/regression/si-dgraph-reject/history.txt"), "text");
        c2.put(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        c2.put(Config.CHECKER_TIMEOUT_MS, "1");
        Map<String, Object> meta2 = runMainCli(run2, c2, "polysi_timeout", mapper);
        List<Map<String, Object>> results2 = (List<Map<String, Object>>) meta2.get("checker_results");
        assertEquals("timeout", results2.get(0).get("status"), results2.get(0).toString());
        assertEquals(Boolean.FALSE, meta2.get("have_bug"));
        Path tmp2 = run2.resolve("tmp");
        try (var entries = Files.list(tmp2)) {
            assertEquals(0L, entries.filter(p -> p.getFileName().toString().startsWith("isovista-checker-jvm-")).count(),
                    "no leftover isolated worker directories after timeout");
        }

        // 3. Predicate doctor-duty PolySER REJECT keeps selection string, assumptions, versions and DOT.
        Path run3 = dir.resolve("cli-polyser-duty");
        Map<String, String> c3 = baseCliConfig(root.resolve("benchmarks/regression/duty-skew/history.json"), "doctor-duty");
        c3.put(Config.CHECKER_ISOLATION, "POLYSI_SERIALIZABLE");
        c3.put(Config.CHECKER_TIMEOUT_MS, "120000");
        Map<String, Object> meta3 = runMainCli(run3, c3, "polyser_duty", mapper);
        List<Map<String, Object>> results3 = (List<Map<String, Object>>) meta3.get("checker_results");
        assertEquals("reject", results3.get(0).get("status"), results3.get(0).toString());
        assertEquals("PolySER", results3.get(0).get("checker"));
        assertEquals("POLYSI_SERIALIZABLE", results3.get(0).get("isolation"));
        List<String> assumptions = (List<String>) results3.get(0).get("assumptions");
        assertTrue(assumptions != null && assumptions.stream().anyMatch(a -> a.contains("Fixed shift")),
                "duty assumption must survive isolated run: " + assumptions);
        Path run3Dir = run3.resolve("result").resolve("polyser_duty");
        assertTrue(Files.isRegularFile(run3Dir.resolve("duty_diff.json")));
        assertTrue(Files.isRegularFile(run3Dir.resolve("duty_versions.txt")),
                "duty_versions.txt in current/ must be archived with run results");
        assertTrue(Files.size(run3Dir.resolve("duty_versions.txt")) > 0L);
        assertTrue(Files.isRegularFile(run3Dir.resolve("bug_0/bug_hist.json")));
        assertTrue(Files.isRegularFile(run3Dir.resolve("bug_0/duty_diff.json")));
        assertTrue(Files.size(run3Dir.resolve("bug_0/conflict.dot")) > 0L);
        Map<String, Object> bugMeta3 = mapper.readValue(run3Dir.resolve("bug_0/bug.json").toFile(),
                new TypeReference<Map<String, Object>>() {});
        assertEquals("conflict.dot", bugMeta3.get("counterexample"));
    }

    private static Map<String, String> baseCliConfig(Path historyFile, String historyType) {
        Map<String, String> map = new LinkedHashMap<>();
        map.put(Config.DB_TYPE, "NONE");
        map.put(Config.WORKLOAD_SKIP_GENERATION, "true");
        map.put(Config.HISTORY_TYPE, historyType);
        map.put(Config.HISTORY_PATH, historyFile.toAbsolutePath().toString());
        map.put("profiler.enable", "false");
        return map;
    }

    private Map<String, Object> runMainCli(Path workRoot, Map<String, String> configValues, String runId,
                                           ObjectMapper mapper) throws Exception {
        Path cwd = Files.createDirectories(workRoot.resolve("cwd"));
        Path tmp = Files.createDirectories(workRoot.resolve("tmp"));
        Properties config = new Properties();
        for (Map.Entry<String, String> e : configValues.entrySet()) config.setProperty(e.getKey(), e.getValue());
        config.setProperty(Config.OUTPUT_PATH, workRoot.resolve("result").toString());
        config.setProperty(Config.OUTPUT_RUN_ID, runId);
        Path configPath = workRoot.resolve("config.properties");
        try (var out = Files.newOutputStream(configPath)) {
            config.store(out, "cli isolation test");
        }

        List<String> cmd = new ArrayList<>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        cmd.add(IsolatedCheckerRunner.ENABLE_NATIVE_ACCESS_ARG);
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-Djava.io.tmpdir=" + tmp);
        String libPath = System.getProperty("java.library.path");
        if (libPath != null && !libPath.isEmpty()) cmd.add("-Djava.library.path=" + libPath);
        cmd.add("-cp");
        cmd.add(effectiveClasspath());
        cmd.add("Main");
        cmd.add(configPath.toString());

        Path stdout = workRoot.resolve("cli.stdout.log");
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd.toFile())
                .redirectErrorStream(true).redirectOutput(stdout.toFile());
        pb.environment().put("ISOVISTA_ROOT", repoRoot().toString());
        Process process = pb.start();
        boolean finished = process.waitFor(240, TimeUnit.SECONDS);
        if (!finished) {
            RuntimeInfoRecorder.destroyProcessTree(process.toHandle());
            fail("Main CLI did not finish in 240s for runId=" + runId + ": " + tail(stdout));
        }
        if (process.exitValue() != 0) {
            fail("Main CLI exited with " + process.exitValue() + " for runId=" + runId + ":\n" + tail(stdout));
        }
        Path metadata = workRoot.resolve("result").resolve(runId).resolve("metadata.json");
        assertTrue(Files.isRegularFile(metadata), "metadata.json missing at " + metadata);
        return mapper.readValue(metadata.toFile(), new TypeReference<Map<String, Object>>() {});
    }

    private static String tail(Path file) throws IOException {
        if (!Files.isRegularFile(file)) return "";
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        return String.join("\n", lines.subList(Math.max(0, lines.size() - 30), lines.size()));
    }

    private static String effectiveClasspath() {
        List<String> entries = new ArrayList<>();
        entries.add(repoRoot().resolve("target").resolve("test-classes").toString());
        entries.add(repoRoot().resolve("target").resolve("classes").toString());
        String surefireCp = System.getProperty("surefire.test.class.path");
        String cp = surefireCp != null && !surefireCp.isBlank() ? surefireCp : System.getProperty("java.class.path");
        for (String part : cp.split(Pattern.quote(File.pathSeparator))) {
            if (!part.isBlank() && !entries.contains(part)) entries.add(part);
        }
        return String.join(File.pathSeparator, entries);
    }
}
