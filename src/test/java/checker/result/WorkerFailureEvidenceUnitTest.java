package checker.result;

import checker.IsolationLevel;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Non-slow, non-native deterministic tests for worker result strictness, OOM evidence attribution,
 * deadline-race precedence, 137 handling, heap budgeting and counterexample copy cleanup.
 */
class WorkerFailureEvidenceUnitTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path dir;

    private static Properties baseProps() {
        Properties p = new Properties();
        p.setProperty("probe.oomMode", "reject");
        return p;
    }

    private static IsolatedCheckerRunner.IsolatedRun callResolveTimedOutWorker(Path resultFile, Path workDir,
                                                                        Path archiveOut, long timeoutMs) {
        return IsolatedCheckerRunner.resolveTimedOutWorker(resultFile, workDir, null, archiveOut,
                probetest.OomProbeChecker.class, "OOM_PROBE", IsolationLevel.SNAPSHOT_ISOLATION,
                "SNAPSHOT_ISOLATION", "sha-unit", "dot", System.nanoTime() - 1_000_000L, timeoutMs);
    }

    private static IsolatedCheckerRunner.IsolatedRun callResolveExited(int exit, Path resultFile,
                                                                       Path workDir, Path archiveOut) {
        return IsolatedCheckerRunner.resolveExitedWorker(exit, resultFile, workDir, null, archiveOut,
                probetest.OomProbeChecker.class, "OOM_PROBE", IsolationLevel.SNAPSHOT_ISOLATION,
                "SNAPSHOT_ISOLATION", "sha-unit", "dot", System.nanoTime() - 1_000_000L);
    }

    private void writeValidResult(Path resultFile, CheckerStatus status) throws Exception {
        CheckerResult r = new CheckerResult();
        r.setChecker("OOM_PROBE");
        r.setIsolation("SNAPSHOT_ISOLATION");
        r.setResolvedIsolation("SNAPSHOT_ISOLATION");
        r.setStatus(status);
        r.setHistorySha256("sha-unit");
        r.setCounterexampleFormat("dot");
        if (status == CheckerStatus.REJECT) {
            r.setCounterexampleRef("conflict.dot");
        }
        Files.createDirectories(resultFile.getParent());
        JSON.writeValue(resultFile.toFile(), r.toMap());
    }

    @Test
    void workerJavaCommandHasBoundedHeapAndPrivateErrorFileWithoutExitOnOom() throws Exception {
        Path work = dir.resolve("cmd-work");
        Path tmp = dir.resolve("cmd-tmp");
        List<String> cmd = IsolatedCheckerRunner.workerJavaCommand(work, tmp, "", "a.jar");
        int xmxIdx = -1;
        for (int i = 0; i < cmd.size(); i++) {
            if (cmd.get(i).matches("-Xmx[0-9]+m")) {
                xmxIdx = i;
                break;
            }
        }
        assertTrue(xmxIdx > 0, "worker command must carry a numeric -Xmx budget: " + cmd);
        assertTrue(xmxIdx < cmd.indexOf("-cp"), "-Xmx must be before -cp");
        assertTrue(cmd.contains("-XX:ErrorFile=" + work.resolve("hs_err_pid%p.log")));
        assertFalse(cmd.contains("-XX:+ExitOnOutOfMemoryError"), "worker must write OOM result, not ExitOnOOME");
        List<String> doubleDash = cmd.stream().filter(s -> s.startsWith("--")).toList();
        assertEquals(List.of(IsolatedCheckerRunner.ENABLE_NATIVE_ACCESS_ARG), doubleDash);
    }

    @Test
    void workerMaxHeapBudgetLeavesRoomForParentAndCgroupAndHonorsOverride() {
        long mb256 = IsolatedCheckerRunner.computeWorkerMaxHeapMb(4096L, 4096L, 8192L, null);
        assertEquals(1024L, mb256, "quarter of 4096 MiB budget");

        long smallBudget = IsolatedCheckerRunner.computeWorkerMaxHeapMb(8192L, 256L, 16384L, null);
        assertTrue(smallBudget <= 64L, "small cgroup budget must cap worker heap: " + smallBudget);
        assertTrue(smallBudget >= 16L);

        long tinyParent = IsolatedCheckerRunner.computeWorkerMaxHeapMb(300L, 32768L, 32768L, null);
        assertTrue(tinyParent <= 150L, "worker heap must leave at least half of parent heap: " + tinyParent);

        long huge = IsolatedCheckerRunner.computeWorkerMaxHeapMb(65536L, 131072L, 131072L, null);
        assertEquals(2048L, huge, "worker heap capped at 2 GiB ceiling");

        assertEquals(333L, IsolatedCheckerRunner.computeWorkerMaxHeapMb(4096L, 8192L, 8192L, "333"));
        assertEquals(1024L, IsolatedCheckerRunner.computeWorkerMaxHeapMb(4096L, 4096L, 4096L, "garbage"));
        assertEquals(1024L, IsolatedCheckerRunner.computeWorkerMaxHeapMb(4096L, 4096L, 4096L, "-10"));

        assertTrue(IsolatedCheckerRunner.computeWorkerMaxHeapMb(4096L, 4096L, 4096L, null) <= 2048L,
                "worker heap should be at most half parent heap");
    }

    @Test
    void workerOomEvidenceIgnoresBare137AndSigsegvAndAcceptsWorkerLocalSignals() throws Exception {
        Path work = dir.resolve("evidence-work");
        Files.createDirectories(work);
        assertNull(IsolatedCheckerRunner.workerOomEvidence(work), "empty workDir has no OOM evidence");

        Files.writeString(work.resolve("worker.log"), "SLF4J: no providers found, continuing normally\n");
        assertNull(IsolatedCheckerRunner.workerOomEvidence(work), "ordinary worker log is not OOM evidence");

        Files.writeString(work.resolve("hs_err_pid12345.log"),
                "# A fatal error has been detected by the Java Runtime Environment:\n# SIGSEGV (0xb) at pc=0x0\n");
        assertNull(IsolatedCheckerRunner.workerOomEvidence(work), "SIGSEGV hs_err must not be classified as OOM");

        Files.delete(work.resolve("hs_err_pid12345.log"));
        Files.writeString(work.resolve("hs_err_pid12346.log"),
                "# A fatal error has been detected:\njava.lang.OutOfMemoryError: Java heap space\n");
        assertNotNull(IsolatedCheckerRunner.workerOomEvidence(work), "OOM header in private hs_err is OOM evidence");
        Files.delete(work.resolve("hs_err_pid12346.log"));

        Files.writeString(work.resolve("oom.marker"), "oom\n");
        assertEquals("worker oom marker", IsolatedCheckerRunner.workerOomEvidence(work));
        Files.delete(work.resolve("oom.marker"));

        Files.writeString(work.resolve("worker.log"), "trace prefix\njava.lang.OutOfMemoryError: Java heap space\n");
        assertNotNull(IsolatedCheckerRunner.workerOomEvidence(work), "OOM stack trace in worker.log is evidence");
    }

    @Test
    void readValidWorkerResultStrictlyRejectsTruncatedMissingOrUnknownStatus() throws Exception {
        Path work = dir.resolve("read-work");
        Files.createDirectories(work);
        Path resultFile = dir.resolve("strict-result").resolve("result.json");

        assertNull(IsolatedCheckerRunner.readValidWorkerResult(resultFile), "missing file");
        Files.createDirectories(resultFile.getParent());
        Files.writeString(resultFile, "");
        assertNull(IsolatedCheckerRunner.readValidWorkerResult(resultFile), "empty file");
        Files.writeString(resultFile, "{\"checker\":\"X\",\"status\":");
        assertNull(IsolatedCheckerRunner.readValidWorkerResult(resultFile), "truncated JSON");
        Files.writeString(resultFile, "{\"checker\":\"X\"}");
        assertNull(IsolatedCheckerRunner.readValidWorkerResult(resultFile), "missing status");
        Files.writeString(resultFile, "{\"checker\":\"X\",\"status\":\"maybe_ok\"}");
        assertNull(IsolatedCheckerRunner.readValidWorkerResult(resultFile), "unknown status");
        Files.writeString(resultFile, "{\"checker\":\"\",\"status\":\"accept\"}");
        assertNull(IsolatedCheckerRunner.readValidWorkerResult(resultFile), "blank checker");

        writeValidResult(resultFile, CheckerStatus.ACCEPT);
        CheckerResult ok = IsolatedCheckerRunner.readValidWorkerResult(resultFile);
        assertNotNull(ok);
        assertEquals(CheckerStatus.ACCEPT, ok.getStatus());
        assertEquals("sha-unit", ok.getHistorySha256());
    }

    @Test
    void writeOomResultQuietlyProducesSecretFreeValidOomResult() throws Exception {
        Path work = dir.resolve("oom-fallback-work");
        Files.createDirectories(work);
        Properties meta = new Properties();
        meta.setProperty("selection_key", "OOM_PROBE");
        meta.setProperty("isolation", "SNAPSHOT_ISOLATION");
        meta.setProperty("isolation_config", "SNAPSHOT_ISOLATION");
        meta.setProperty("history_sha256", "sha-meta");
        meta.setProperty("db.password", "super-secret-password-xyz");
        try (var out = Files.newOutputStream(work.resolve("meta.properties"))) {
            meta.store(out, "meta");
        }
        assertTrue(IsolatedCheckerRunner.writeOomResultQuietly(work, new OutOfMemoryError("super-secret-password-xyz")));
        assertFalse(Files.exists(work.resolve("result").resolve("result.json.tmp")), "temp result file cleaned up");
        CheckerResult restored = IsolatedCheckerRunner.readValidWorkerResult(
                work.resolve("result").resolve("result.json"));
        assertNotNull(restored);
        assertEquals(CheckerStatus.OOM, restored.getStatus());
        assertEquals("OOM_PROBE", restored.getChecker());
        assertEquals("sha-meta", restored.getHistorySha256());
        assertTrue(restored.getError().contains("out of memory"));
        assertFalse(restored.getError().contains("super-secret-password-xyz"), "OOM error must not leak secrets");
        assertTrue(IsolatedCheckerRunner.writeOomResultQuietly(work, new OutOfMemoryError("x")));
    }

    @Test
    void resolveTimedOutWorkerHonorsDeadlineResultThenOomThenTimeout() throws Exception {
        // Case A: completed ACCEPT result + OOM marker both present -> completed result wins.
        Path workA = dir.resolve("race-a");
        Path resultA = workA.resolve("result/result.json");
        writeValidResult(resultA, CheckerStatus.ACCEPT);
        Files.writeString(workA.resolve("oom.marker"), "oom");
        IsolatedRunOutcomeAssert.accept(callResolveTimedOutWorker(resultA, workA, dir.resolve("arch-a"), 4321L));
        assertFalse(Files.exists(workA), "completed non-REJECT temp dir deleted");

        // Case B: completed REJECT result -> REJECT wins and workDir retained until close for CE copy.
        Path workB = dir.resolve("race-b");
        Path resultB = workB.resolve("result/result.json");
        writeValidResult(resultB, CheckerStatus.REJECT);
        try (var run = callResolveTimedOutWorker(resultB, workB, dir.resolve("arch-b"), 4321L)) {
            assertEquals(CheckerStatus.REJECT, run.getResult().getStatus());
            assertTrue(Files.exists(workB), "REJECT workDir retained until close");
        }
        assertFalse(Files.exists(workB), "REJECT workDir cleaned on close");

        // Case C: no valid result, OOM marker present -> OOM beats timeout.
        Path workC = dir.resolve("race-c");
        Files.createDirectories(workC.resolve("result"));
        Files.writeString(workC.resolve("result/result.json"), "{\"status\":\"acc");
        Files.writeString(workC.resolve("oom.marker"), "oom");
        var runC = callResolveTimedOutWorker(workC.resolve("result/result.json"), workC,
                dir.resolve("arch-c"), 4321L);
        assertEquals(CheckerStatus.OOM, runC.getResult().getStatus());
        assertTrue(runC.getResult().getError().contains("out of memory"));
        assertFalse(runC.getResult().getError().contains("verification exceeded"));
        assertFalse(Files.exists(workC));

        // Case D: no result, no OOM evidence -> exact TIMEOUT string and cleanup.
        Path workD = dir.resolve("race-d");
        Files.createDirectories(workD);
        var runD = callResolveTimedOutWorker(workD.resolve("result/result.json"), workD,
                dir.resolve("arch-d"), 4321L);
        assertEquals(CheckerStatus.TIMEOUT, runD.getResult().getStatus());
        assertEquals("verification exceeded 4321 ms", runD.getResult().getError());
        assertFalse(Files.exists(workD));
    }

    @Test
    void resolveExitedWorkerHandlesSame137AcrossEvidenceAndNeverGuessesFromStatusString() throws Exception {
        // Bare 137 -> ERROR mentioning 137.
        Path work1 = dir.resolve("exit-bare137");
        Files.createDirectories(work1);
        var r1 = callResolveExited(137, work1.resolve("result/result.json"), work1, dir.resolve("arch1"));
        assertEquals(CheckerStatus.ERROR, r1.getResult().getStatus());
        assertTrue(r1.getResult().getError().contains("137"));
        assertFalse(Files.exists(work1));

        // Same 137 + worker oom marker -> OOM.
        Path work2 = dir.resolve("exit-marker137");
        Files.createDirectories(work2);
        Files.writeString(work2.resolve("oom.marker"), "oom");
        var r2 = callResolveExited(137, work2.resolve("result/result.json"), work2, dir.resolve("arch2"));
        assertEquals(CheckerStatus.OOM, r2.getResult().getStatus());
        assertFalse(Files.exists(work2));

        // Same 137 + valid published OOM result.json -> OOM preserved.
        Path work3 = dir.resolve("exit-json137");
        writeValidResult(work3.resolve("result/result.json"), CheckerStatus.OOM);
        var r3 = callResolveExited(137, work3.resolve("result/result.json"), work3, dir.resolve("arch3"));
        assertEquals(CheckerStatus.OOM, r3.getResult().getStatus());
        assertFalse(Files.exists(work3));

        // SIGSEGV hs_err + exit 137 -> NOT OOM (only 137/SIGSEGV is error).
        Path work4 = dir.resolve("exit-segv137");
        Files.createDirectories(work4);
        Files.writeString(work4.resolve("hs_err_pid99.log"), "# SIGSEGV (0xb) in native solver\n");
        var r4 = callResolveExited(137, work4.resolve("result/result.json"), work4, dir.resolve("arch4"));
        assertEquals(CheckerStatus.ERROR, r4.getResult().getStatus());
        assertTrue(r4.getResult().getError().contains("137"));
        assertFalse(Files.exists(work4));

        // Exit 0 with unknown status string must not default to ERROR silently as success: becomes ERROR with exit 0.
        Path work5 = dir.resolve("exit-unknown-status");
        Path result5 = work5.resolve("result/result.json");
        Files.createDirectories(result5.getParent());
        Files.writeString(result5, "{\"checker\":\"OOM_PROBE\",\"status\":\"suspicious_status\"}");
        var r5 = callResolveExited(0, result5, work5, dir.resolve("arch5"));
        assertEquals(CheckerStatus.ERROR, r5.getResult().getStatus());
        assertFalse(Files.exists(work5));
    }

    @Test
    void copyCounterexampleHandlesNullBugDirMissingFileAndTraversalSafely() throws Exception {
        Path work = dir.resolve("ce-work");
        writeValidResult(work.resolve("result/result.json"), CheckerStatus.REJECT);
        Path ceDir = work.resolve("result/counterexample");
        Files.createDirectories(ceDir);
        Files.writeString(ceDir.resolve("conflict.dot"), "digraph g { a -> b; }\n");

        // Null target dir: returns null with note, does not throw NPE, workDir intact until close.
        var run = callResolveExited(0, work.resolve("result/result.json"), work, dir.resolve("arch-ce"));
        try (run) {
            assertNull(run.copyCounterexampleTo(null));
            assertNotNull(run.getResult().getCounterexampleNote());
            assertNotNull(run.getResult().getCounterexampleRef());

            Path bug = dir.resolve("bug-out");
            assertEquals("conflict.dot", run.copyCounterexampleTo(bug));
            assertTrue(Files.size(bug.resolve("conflict.dot")) > 0);

            run.getResult().setCounterexampleRef("..");
            assertNull(run.copyCounterexampleTo(bug));
            assertNull(run.getResult().getCounterexampleRef());

            run.getResult().setCounterexampleRef("missing.dot");
            assertNull(run.copyCounterexampleTo(bug));
            assertNull(run.getResult().getCounterexampleRef());
        }
        assertFalse(Files.exists(work), "workDir removed on close");
    }

    private static final class IsolatedRunOutcomeAssert {
        static void accept(IsolatedCheckerRunner.IsolatedRun run) {
            assertEquals(CheckerStatus.ACCEPT, run.getResult().getStatus());
            assertTrue(run.getResult().getHistorySha256().equals("sha-unit"));
        }
    }
}
