package checker.result;

import checker.CheckContext;
import checker.CheckerCatalog;
import checker.IsolationLevel;
import checker.PolySI.PolySI;
import config.Config;
import history.DutyHistory;
import history.History;
import history.PredicateHistory;
import history.RangeHistory;
import history.loader.ElleHistoryLoader;
import history.loader.TextHistoryLoader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import probetest.PolySIProbeChecker;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/** Non-native contract tests for JNI checker isolation through generic CheckerRunner entry points. */
@Tag("slow")
class CheckerRunnerIsolationTest {
    @TempDir
    Path dir;

    private static long currentPid() {
        return ProcessHandle.current().pid();
    }

    private static boolean pidAlive(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    private static void assertProcessDies(long pid, String description) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (pidAlive(pid) && System.nanoTime() < deadline) {
            Thread.sleep(50L);
        }
        assertFalse(pidAlive(pid), description + " (pid " + pid + ") must be dead");
    }

    private static Properties probeProps(String mode, Path marker) {
        Properties p = new Properties();
        p.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        p.setProperty("probe.mode", mode);
        if (marker != null) {
            p.setProperty("probe.marker", marker.toString());
        }
        return p;
    }

    /** Returns [workerPid, workerInputFileSha256, canonicalBody]. */
    private String[] runElleProbeInWorker(History<?, ?> history, Path historySource, Path snapshot)
            throws Exception {
        Properties p = probeInspectProps(snapshot);
        var result = CheckerRunner.run(new PolySIProbeChecker(p), IsolationLevel.SNAPSHOT_ISOLATION,
                "SNAPSHOT_ISOLATION", p, (History) history, "elle", "tag", 30_000L, historySource);
        assertEquals(CheckerStatus.ACCEPT, result.getStatus(), () -> "probe failed: " + result.getError());
        return parseSnapshot(Files.readString(snapshot));
    }

    private static String[] parseSnapshot(String content) {
        int nl1 = content.indexOf('\n');
        int nl2 = content.indexOf('\n', nl1 + 1);
        assertTrue(nl1 > 0 && nl2 > nl1);
        return new String[]{content.substring(0, nl1), content.substring(nl1 + 1, nl2), content.substring(nl2 + 1)};
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void elleInMemoryTransportDeliversIdenticalObservationToWorkerJvm() throws Exception {
        var originalHistory = new History<Integer, ElleHistoryLoader.ElleValue>();
        var s42 = new history.Session<Integer, ElleHistoryLoader.ElleValue>(42L);
        var s10 = new history.Session<Integer, ElleHistoryLoader.ElleValue>(10L);
        originalHistory.getSessions().put(42L, s42);
        originalHistory.getSessions().put(10L, s10);

        var t90 = new history.Transaction<Integer, ElleHistoryLoader.ElleValue>(90L, s42);
        t90.getOps().add(new history.Operation<>(history.Operation.Type.WRITE, 1,
                new ElleHistoryLoader.ElleValue(10, null), t90, 0));
        t90.getOps().add(new history.Operation<>(history.Operation.Type.WRITE, 2,
                new ElleHistoryLoader.ElleValue(20, null), t90, 1));
        s42.getTransactions().add(t90);

        var t55 = new history.Transaction<Integer, ElleHistoryLoader.ElleValue>(55L, s10);
        t55.getOps().add(new history.Operation<>(history.Operation.Type.READ, 1,
                new ElleHistoryLoader.ElleValue(10, java.util.List.of(10)), t55, 0));
        t55.getOps().add(new history.Operation<>(history.Operation.Type.READ, 3,
                new ElleHistoryLoader.ElleValue(null, java.util.List.of()), t55, 1));
        s10.getTransactions().add(t55);

        var t120 = new history.Transaction<Integer, ElleHistoryLoader.ElleValue>(120L, s42);
        t120.setSuccess(false);
        t120.getOps().add(new history.Operation<>(history.Operation.Type.READ, 1,
                new ElleHistoryLoader.ElleValue(20, java.util.List.of(10, 20)), t120, 0));
        s42.getTransactions().add(t120);

        originalHistory.getTransactions().put(90L, t90);
        originalHistory.getTransactions().put(120L, t120);
        originalHistory.getTransactions().put(55L, t55);
        originalHistory.addAbortedWrite(2, new ElleHistoryLoader.ElleValue(77, null));
        originalHistory.addAbortedWrite(9, new ElleHistoryLoader.ElleValue(88, java.util.List.of(88)));
        originalHistory.getKeySet().addAll(originalHistory.getTransactions().get(90L).getOps().stream()
                .map(op -> op.getKey()).collect(java.util.stream.Collectors.toSet()));
        originalHistory.getKeySet().add(3);

        String expectedBody = PolySIProbeChecker.describeElle(originalHistory);

        // In-process probe baseline: exact same observation, written by this JVM.
        Path inProcessSnap = dir.resolve("elle-inprocess.snap");
        var inProcProbe = new PolySIProbeChecker(probeInspectProps(inProcessSnap));
        assertTrue(inProcProbe.verify((History) originalHistory));
        String[] inProc = parseSnapshot(Files.readString(inProcessSnap));
        assertEquals(Long.toString(currentPid()), inProc[0]);

        // Cross-process worker without source snapshot -> internal lossless transport.
        Path workerSnap = dir.resolve("elle-worker.snap");
        String[] w = runElleProbeInWorker(originalHistory, null, workerSnap);
        assertNotEquals(Long.parseLong(w[0]), currentPid(), "Elle JNI probe must execute in an isolated JVM");
        assertNotEquals(inProc[1], w[1], "No-source path should use internal transport rather than an EDN copy");
        assertEquals(inProc[2], w[2], "Worker observation of in-memory Elle history must be 100% lossless");
        assertEquals(expectedBody, w[2]);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void elleSourceSnapshotPathCopiesOriginalEdnBytesAndLoadsIdentically() throws Exception {
        String edn = String.join("\n",
            "{:index 0, :type :invoke, :process 42, :value [:append 1 10]}",
            "{:index 1, :type :ok, :process 42, :value [ [:append 1 10] ]}",
            "{:index 2, :type :fail, :process 7, :value [ [:append 2 99] ]}",
            "{:index 3, :type :fail, :process 8, :value [ [:append 1 98] ]}",
            "{:index 4, :type :ok, :process 42, :value [ [:r 1 [10 ]] ]}",
            "{:index 5, :type :ok, :process 7, :value [ [:r 1 [10] ] ]}");
        Path ednFile = dir.resolve("verbatim-source.edn");
        byte[] bytes = edn.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Files.write(ednFile, bytes);
        String expectedSha = util.HistoryFingerprint.sha256(bytes);

        Path loaderLoadedHistorySnap = dir.resolve("loader-inproc.snap");
        var loaderHistory = new ElleHistoryLoader().loadHistory(ednFile.toString());
        assertTrue(new PolySIProbeChecker(probeInspectProps(loaderLoadedHistorySnap))
                .verify((History) loaderHistory));
        String[] inProc = parseSnapshot(Files.readString(loaderLoadedHistorySnap));

        Path workerSnap = dir.resolve("elle-verbatim-worker.snap");
        String[] w = runElleProbeInWorker(loaderHistory, ednFile, workerSnap);
        assertNotEquals(Long.parseLong(w[0]), currentPid());
        assertEquals(expectedSha, w[1], "Worker input file must be byte-identical to the source EDN snapshot");
        assertEquals(inProc[2], w[2], "Worker EDN observation must match in-process ElleHistoryLoader view");
        assertEquals(2, loaderHistory.getAbortedWrites().size(), "loader must keep both :fail writes");
        assertTrue(w[2].contains("aborted(2)="), "worker must observe both :fail aborted writes, got: " + w[2]);
    }

    private static Properties probeInspectProps(Path snapshot) {
        Properties p = new Properties();
        p.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        p.setProperty("probe.mode", "inspect_elle");
        p.setProperty("probe.snapshot", snapshot.toString());
        return p;
    }

    private History<Long, Long> sampleHistory() throws Exception {
        Path file = dir.resolve("sample-" + System.nanoTime() + ".txt");
        Files.writeString(file, "w(1,1,1,0)\nr(1,1,1,0)\nw(1,2,2,1)\n");
        return new TextHistoryLoader().loadHistory(file.toString());
    }

    @Test
    void genericRunIsolatesJniCheckerInWorkerJvmWhenTimeoutPositiveAndKeepsInProcessAtZero() throws Exception {
        PolySIProbeChecker probe = new PolySIProbeChecker(probeProps("accept", null));

        CheckerResult isolated = CheckerRunner.run(probe, IsolationLevel.SNAPSHOT_ISOLATION,
                "SNAPSHOT_ISOLATION", sampleHistory(), "text", "sha-iso", 20_000L);

        assertEquals(CheckerStatus.ACCEPT, isolated.getStatus(), isolated.getError());
        Long workerPid = isolated.getStagesMs().get("worker_pid");
        assertNotNull(workerPid, "worker profile must be reported from stages_ms");
        assertNotEquals(currentPid(), workerPid.longValue(),
                "PolySI JNI checker must run in a separate worker JVM, not inside the caller JVM");
        assertFalse(pidAlive(workerPid), "completed worker JVM must have exited");
        assertEquals(42L, isolated.getStagesMs().get("probe_profile_ms"));
        assertEquals("sha-iso", isolated.getHistorySha256());
        assertEquals("SNAPSHOT_ISOLATION", isolated.getIsolation());

        CheckerResult inProcess = CheckerRunner.run(probe, IsolationLevel.SNAPSHOT_ISOLATION,
                "SNAPSHOT_ISOLATION", sampleHistory(), "text", "sha-inline", 0L);
        assertEquals(CheckerStatus.ACCEPT, inProcess.getStatus(), inProcess.getError());
        assertEquals(currentPid(), inProcess.getStagesMs().get("worker_pid").longValue(),
                "timeoutMs=0 explicitly keeps verification in-process");
    }

    @Test
    void genericRunHardKillsUninterruptibleJniTimeoutAndItsGrandchildren() throws Exception {
        Path marker = dir.resolve("jni-hang-pids.txt");
        Properties props = probeProps("hang", marker);
        PolySIProbeChecker probe = new PolySIProbeChecker(props);
        long callerPid = currentPid();

        try {
            CheckerResult timedOut = CheckerRunner.run(probe, IsolationLevel.SNAPSHOT_ISOLATION,
                    "SNAPSHOT_ISOLATION", sampleHistory(), "text", "sha-jni-timeout", 3_000L);

            assertEquals(CheckerStatus.TIMEOUT, timedOut.getStatus(), timedOut.getError());
            assertEquals("verification exceeded 3000 ms", timedOut.getError());
            assertEquals("sha-jni-timeout", timedOut.getHistorySha256());
            assertTrue(timedOut.getStagesMs() == null || timedOut.getStagesMs().isEmpty());
            assertNull(timedOut.getCounterexampleRef());

            assertTrue(Files.isRegularFile(marker), "hung checker must have started and written its pids");
            List<String> lines = Files.readAllLines(marker);
            assertTrue(lines.size() >= 2, "expected worker and grandchild pid in marker: " + lines);
            long workerPid = Long.parseLong(lines.get(0).trim());
            long grandchildPid = Long.parseLong(lines.get(1).trim());
            assertNotEquals(callerPid, workerPid, "JNI work must not execute inside the caller JVM");
            assertProcessDies(workerPid, "timed-out worker JVM");
            assertProcessDies(grandchildPid, "grandchild of hung JNI worker");

            CheckerResult followUp = CheckerRunner.run(
                    new PolySIProbeChecker(probeProps("accept", null)), IsolationLevel.SNAPSHOT_ISOLATION,
                    "SNAPSHOT_ISOLATION", sampleHistory(), "text", "sha-followup", 20_000L);
            assertEquals(CheckerStatus.ACCEPT, followUp.getStatus(), "caller JVM must remain healthy after kill");
            assertEquals(42L, followUp.getStagesMs().get("probe_profile_ms"));
        } finally {
            // Clean up stray orphan sleepers if running against an unisolated baseline implementation.
            if (Files.isRegularFile(marker)) {
                for (String line : Files.readAllLines(marker)) {
                    String trimmed = line.trim();
                    if (!trimmed.isEmpty()) {
                        long pid = Long.parseLong(trimmed);
                        if (pid != callerPid) {
                            ProcessHandle.of(pid).ifPresent(handle -> {
                                handle.descendants().forEach(ProcessHandle::destroyForcibly);
                                handle.destroyForcibly();
                            });
                        }
                    }
                }
            }
        }
    }

    @Test
    void elleJniRunIsolatesAndPreservesAbortedWrites() throws Exception {
        Path edn = dir.resolve("history-with-abort.edn");
        Files.writeString(edn, String.join("\n",
                "{:index 1, :type :ok, :process 0, :value [[ :append 1 10]]}",
                "{:index 2, :type :fail, :process 1, :value [[ :append 2 20]]}",
                ""));
        History<?, ?> history = new ElleHistoryLoader().loadHistory(edn.toString());
        assertEquals(1, history.getAbortedWrites().size(), "fixture must carry one aborted write");

        CheckerResult result = CheckerRunner.run(new PolySIProbeChecker(probeProps("accept", null)),
                IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION",
                (History) history, "elle", "sha-elle", 20_000L);

        assertEquals(CheckerStatus.ACCEPT, result.getStatus(), result.getError());
        assertNotEquals(currentPid(), result.getStagesMs().get("worker_pid").longValue(),
                "elle PolySI JNI check must run in a worker JVM");
        assertEquals(1L, result.getStagesMs().get("aborted_count").longValue(),
                "abortedWrites must survive cross-JVM elle transport");
    }

    @Test
    void elleSourceSnapshotTransportPreservesExactLoaderView() throws Exception {
        Path edn = dir.resolve("source-snapshot.edn");
        Files.writeString(edn, String.join("\n",
                "{:index 1, :type :ok, :process 7, :value [[ :append 1 10]]}",
                "{:index 2, :type :ok, :process 42, :value [[ :append 2 30]]}",
                "{:index 3, :type :fail, :process 7, :value [ [:append 1 99]]}",
                ""));
        Properties props = probeProps("accept", null);
        props.setProperty(Config.HISTORY_TYPE, "elle");
        History<?, ?> loaded = new ElleHistoryLoader().loadHistory(edn.toString());

        CheckerResult isolated = CheckerRunner.run(new PolySIProbeChecker(props),
                IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION", props, (History) loaded,
                "elle", "sha-elle-source", 20_000L, edn);

        assertEquals(CheckerStatus.ACCEPT, isolated.getStatus(), isolated.getError());
        assertNotEquals(currentPid(), isolated.getStagesMs().get("worker_pid").longValue());
        assertEquals((long) loaded.getAbortedWrites().size(), isolated.getStagesMs().get("aborted_count").longValue());
        assertEquals((long) loaded.getKeySet().size(), isolated.getStagesMs().get("key_count").longValue());
        assertEquals(1L, isolated.getStagesMs().get("aborted_count").longValue());
        assertEquals("sha-elle-source", isolated.getHistorySha256());
    }

    @Test
    void predicateJsonTransportRoundTripsAllSevenRegisteredTypesLosslessly() throws Exception {
        Path repo = Path.of(System.getProperty("user.dir"));
        Map<String, String> fixtures = new java.util.LinkedHashMap<>();
        fixtures.put("range", "range-stable");
        fixtures.put("doctor-duty", "duty-skew");
        fixtures.put("twitter-timeline", "timeline-mixed");
        fixtures.put("rubis-bid", "rubis-mixed");
        fixtures.put("smallbank-balance", "balance-split");
        fixtures.put("ycsb-scan", "scan-shift");
        fixtures.put("stock-level", "stock-swap");

        PolySI<Long, Long> checker = new PolySI<>(probeProps("accept", null));
        int index = 0;
        for (Map.Entry<String, String> entry : fixtures.entrySet()) {
            String typeId = entry.getKey();
            Path fixture = repo.resolve("benchmarks/regression/" + entry.getValue() + "/history.json");
            PredicateHistory<?> original = PredicateHistory.load(typeId, fixture);
            Path serialized = dir.resolve("roundtrip-" + (index++) + ".json");
            PredicateHistory.JSON.writeValue(serialized.toFile(), original);
            PredicateHistory<?> reloaded = PredicateHistory.load(typeId, serialized);

            var originalType = workload.PredicateType.of(original);
            var reloadedType = workload.PredicateType.of(reloaded);
            assertEquals(typeId, originalType.id);
            assertEquals(originalType.id, reloadedType.id, "type.id changed after round-trip for " + typeId);
            assertEquals(originalType.assumption, reloadedType.assumption);
            var adapter = CheckerCatalog.adapterForInstance(checker, typeId);
            var ctx = new CheckContext("ROUNDTRIP", IsolationLevel.SNAPSHOT_ISOLATION, typeId,
                    new Properties(), dir, null, "");
            String originalLim = original.incompleteReason() != null ? original.incompleteReason()
                    : (adapter != null ? adapter.limitFor(checker, original, ctx)
                        : "checker does not support history type " + typeId);
            String reloadedLim = reloaded.incompleteReason() != null ? reloaded.incompleteReason()
                    : (adapter != null ? adapter.limitFor(checker, reloaded, ctx)
                        : "checker does not support history type " + typeId);
            assertEquals(originalLim, reloadedLim,
                    "limitation changed after round-trip for " + typeId);
            assertEquals(PredicateHistory.JSON.valueToTree(original),
                    PredicateHistory.JSON.valueToTree(reloaded),
                    "all serialized predicate fields must round-trip losslessly for " + typeId);
        }
        assertEquals(7, index);
    }

    @Test
    void isolatedRejectCounterexampleIsRetrievedThroughGenericArchiveCounterexample() throws Exception {
        Path bugDir = dir.resolve("bug-generic");
        PolySIProbeChecker unverifiedCallerInstance = new PolySIProbeChecker(probeProps("accept", null));
        CheckerResult result = CheckerRunner.run(new PolySIProbeChecker(probeProps("reject", null)),
                IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION", sampleHistory(), "text",
                "sha-reject-generic", 20_000L);

        assertEquals(CheckerStatus.REJECT, result.getStatus(), result.getError());
        String ref = CheckerRunner.archiveCounterexample(result, unverifiedCallerInstance, bugDir);

        assertEquals("conflict.dot", ref, "archiveCounterexample must use worker-produced artifact");
        assertEquals("conflict.dot", result.getCounterexampleRef());
        assertTrue(Files.isRegularFile(bugDir.resolve("conflict.dot")));
        assertTrue(Files.size(bugDir.resolve("conflict.dot")) > 0L);
        assertTrue(Files.readString(bugDir.resolve("conflict.dot")).contains("digraph"));
    }

    @Test
    void predicateJniRunIsolatesAndPreservesTypeAssumptionShaAndCounterexample() throws Exception {
        DutyHistory duty = DutyHistory.load(Path.of("benchmarks/regression/duty-skew/history.json"));
        assertNull(duty.incompleteReason(), "duty-skew must be a complete duty observation");
        String expectedAssumption = workload.PredicateType.of(duty).assumption;

        Properties baseProps = probeProps("reject", null);
        CheckerResult baseline = CheckerRunner.runPredicate(new PolySIProbeChecker(baseProps),
                IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION", duty, "sha-duty", 0L, dir.resolve("arch-base"));

        Path isoArchive = dir.resolve("arch-iso");
        PolySIProbeChecker isoChecker = new PolySIProbeChecker(probeProps("reject", null));
        CheckerResult isolated = CheckerRunner.runPredicate(isoChecker,
                IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION", duty, "sha-duty", 20_000L, isoArchive);

        assertEquals(CheckerStatus.REJECT, baseline.getStatus(), baseline.getError());
        assertEquals(CheckerStatus.REJECT, isolated.getStatus(), isolated.getError());
        assertEquals("PolySIProbe", isolated.getChecker());
        assertEquals("SNAPSHOT_ISOLATION", isolated.getIsolation());
        assertEquals("sha-duty", isolated.getHistorySha256());
        assertEquals(baseline.getAssumptions(), isolated.getAssumptions(),
                "predicate assumption list must be identical, never duplicated or dropped");
        assertEquals(1, Collections.frequency(isolated.getAssumptions(), expectedAssumption));
        Long workerPid = isolated.getStagesMs().get("worker_pid");
        assertNotNull(workerPid);
        assertNotEquals(currentPid(), workerPid.longValue(), "predicate verifyDuty must run in worker JVM");
        assertFalse(pidAlive(workerPid));
        assertEquals(42L, isolated.getStagesMs().get("probe_profile_ms"));

        Path bugDir = dir.resolve("bug-duty");
        String ref = CheckerRunner.archiveCounterexample(isolated,
                new PolySIProbeChecker(probeProps("accept", null)), bugDir);
        assertEquals("conflict.dot", ref, "predicate counterexample must come from the isolated worker");
        assertTrue(Files.isRegularFile(bugDir.resolve("conflict.dot")) && Files.size(bugDir.resolve("conflict.dot")) > 0L);
    }

    @Test
    void predicateArchiveSideFilesProducedInWorkerAreCopiedBackToCallerArchive() throws Exception {
        DutyHistory duty = DutyHistory.load(Path.of("benchmarks/regression/duty-skew/history.json"));
        Path archive = dir.resolve("caller-archive");
        Files.createDirectories(archive);

        CheckerResult result = CheckerRunner.runPredicate(
                new PolySIProbeChecker(probeProps("archive_touch", null)),
                IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION", duty, "sha-arch", 20_000L, archive);

        assertEquals(CheckerStatus.ACCEPT, result.getStatus(), result.getError());
        assertTrue(Files.isRegularFile(archive.resolve("probe_versions.txt")),
                "projection side files written in worker archive must be copied back to caller archive");
        assertEquals("w(1,1,0,0)\n", Files.readString(archive.resolve("probe_versions.txt")));
        Path pidFile = archive.resolve("probe_worker.pid");
        assertTrue(Files.isRegularFile(pidFile));
        long archivePid = Long.parseLong(Files.readString(pidFile).trim());
        assertNotEquals(currentPid(), archivePid, "archive files must be generated by worker, not caller JVM");
    }

    @Test
    void predicateLimitationSkipsWithoutSpawningWorkerAndUnregisteredTypeReturnsError() throws Exception {
        RangeHistory range = RangeHistory.load(Path.of("benchmarks/regression/range-phantom/history.json"));
        Path marker = dir.resolve("should-not-exist-pids.txt");
        PolySIProbeChecker hangProbe = new PolySIProbeChecker(probeProps("hang", marker));

        CheckerResult skipped = CheckerRunner.runPredicate(hangProbe,
                IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION", range, "sha-skip", 30_000L, dir);

        assertEquals(CheckerStatus.SKIPPED, skipped.getStatus(), skipped.getError());
        assertNotNull(skipped.getSkippedReason());
        assertFalse(Files.exists(marker), "limitation-unsupported predicate must skip before launching a worker");
        assertEquals(Collections.singletonList(workload.PredicateType.of(range).assumption), skipped.getAssumptions());

        Properties p = new Properties();
        p.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        PolySI<Long, Long> poly = new PolySI<>(p);
        PredicateHistory<Object> unregistered = new PredicateHistory<Object>() {
            @Override public String incompleteReason() { return null; }
            @Override public Map<String, Object> difference() { return Map.of(); }
            @Override public String diffFile() { return "u.json"; }
        };
        CheckerResult error = CheckerRunner.runPredicate(poly, IsolationLevel.SNAPSHOT_ISOLATION,
                "SNAPSHOT_ISOLATION", unregistered, "sha-unreg", 30_000L, dir);
        assertEquals(CheckerStatus.ERROR, error.getStatus());
        assertTrue(error.getError().contains("Unregistered history"), error.getError());
        assertEquals("sha-unreg", error.getHistorySha256());
    }

    @Test
    void dedicatedJvmMarkerSuppressesNestedIsolation() throws Exception {
        String key = "isovista.checker.dedicatedJvm";
        String previous = System.getProperty(key);
        System.setProperty(key, "true");
        try {
            CheckerResult result = CheckerRunner.run(new PolySIProbeChecker(probeProps("accept", null)),
                    IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION", sampleHistory(), "text",
                    "sha-dedicated", 20_000L);
            assertEquals(CheckerStatus.ACCEPT, result.getStatus(), result.getError());
            assertEquals(currentPid(), result.getStagesMs().get("worker_pid").longValue(),
                    "inside an already dedicated checker JVM the checker must run directly");
        } finally {
            if (previous == null) System.clearProperty(key);
            else System.setProperty(key, previous);
        }
    }

    @Test
    void workerCommandOptsIntoNativeAccessWithoutCopyingArbitraryJvmArgs() {
        Path tmp = dir.resolve("worker-tmp");
        Path work = dir.resolve("work");
        List<String> cmd = IsolatedCheckerRunner.workerJavaCommand(work, tmp, "/opt/native", "a.jar:b.jar");
        assertEquals(cmd.get(0), Path.of(System.getProperty("java.home"), "bin",
                System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java").toString());
        int nativeIdx = cmd.indexOf(IsolatedCheckerRunner.ENABLE_NATIVE_ACCESS_ARG);
        int cpIdx = cmd.indexOf("-cp");
        assertTrue(nativeIdx > 0 && nativeIdx < cpIdx, "native-access flag must be a JVM flag before -cp: " + cmd);
        assertEquals("a.jar:b.jar", cmd.get(cpIdx + 1));
        assertEquals(IsolatedCheckerRunner.class.getName(), cmd.get(cpIdx + 2));
        assertEquals(work.toString(), cmd.get(cmd.size() - 1));
        assertTrue(cmd.contains("-D" + IsolatedCheckerRunner.DEDICATED_JVM_PROPERTY + "=true"));
        assertTrue(cmd.contains("-Djava.library.path=/opt/native"));
        List<String> doubleDashOpts = cmd.stream().filter(s -> s.startsWith("--")).toList();
        assertEquals(List.of(IsolatedCheckerRunner.ENABLE_NATIVE_ACCESS_ARG), doubleDashOpts,
                "worker must not inherit unrelated parent --add-opens/--enable-preview/etc options");

        List<String> noLib = IsolatedCheckerRunner.workerJavaCommand(work, tmp, "", "a.jar");
        assertFalse(noLib.stream().anyMatch(s -> s.startsWith("-Djava.library.path=")));
        assertTrue(noLib.contains(IsolatedCheckerRunner.ENABLE_NATIVE_ACCESS_ARG));
    }
}
