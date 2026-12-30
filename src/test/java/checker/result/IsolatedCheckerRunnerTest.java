package checker.result;

import checker.Checker;
import probetest.TimeoutProbeChecker;
import checker.IsolationLevel;
import checker.PolySI.PolySI;
import checker.Viper.Viper;
import checker.VeriStrong_SI.SMTCheckerSI;
import history.History;
import history.loader.TextHistoryLoader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import util.RuntimeInfoRecorder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@Tag("slow")
class IsolatedCheckerRunnerTest {
    @TempDir
    Path dir;
    private static Properties configFor(String mode, Path marker) {
        Properties p = new Properties();
        p.setProperty("probe.mode", mode);
        if (marker != null) {
            p.setProperty("probe.marker", marker.toString());
        }
        return p;
    }

    private History<Long, Long> sampleHistory() throws Exception {
        Path file = dir.resolve("sample-history-" + System.nanoTime() + ".txt");
        Files.writeString(file, "w(1,1,1,0)\nr(1,1,1,0)\nw(1,2,2,1)\n");
        return new TextHistoryLoader().loadHistory(file.toString());
    }

    private static boolean pidAlive(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    private static void assertProcessDies(long pid, String description) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (pidAlive(pid) && System.nanoTime() < deadline) {
            Thread.sleep(50L);
        }
        assertFalse(pidAlive(pid), description + " (pid " + pid + ") must be dead");
    }

    @Test
    void shouldIsolateJniCheckersAcrossSupportedFormatsOnlyWithPositiveTimeout() {
        Properties p = configFor("accept", null);
        p.setProperty(config.Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        Properties serProps = new Properties();
        serProps.setProperty(config.Config.CHECKER_ISOLATION, "SERIALIZABLE");
        Checker ssm = new SMTCheckerSI<Long, Long>(p);
        Checker ssmSer = new checker.VeriStrong_SER.SMTCheckerSER<Long, Long>(serProps);
        Checker poly = new PolySI<Long, Long>(p);
        Checker polySer = new checker.PolySI.PolySER<Long, Long>(serProps);
        Checker viper = new Viper<Long, Long>(p);
        Checker elle = new checker.elle.Elle(p);

        assertTrue(IsolatedCheckerRunner.shouldIsolate(ssm, "text", 1000));
        assertTrue(IsolatedCheckerRunner.shouldIsolate(ssm, "TEXT", 1000));
        assertTrue(IsolatedCheckerRunner.shouldIsolate(ssm, "elle", 1000));
        assertFalse(IsolatedCheckerRunner.shouldIsolate(ssm, "text", 0));
        assertFalse(IsolatedCheckerRunner.shouldIsolate(ssm, "text", -1));
        assertFalse(IsolatedCheckerRunner.shouldIsolate(ssm, "doctor-duty", 1000));

        assertTrue(IsolatedCheckerRunner.shouldIsolate(ssmSer, "text", 1000));
        assertTrue(IsolatedCheckerRunner.shouldIsolate(ssmSer, "elle", 1000));

        assertTrue(IsolatedCheckerRunner.shouldIsolate(poly, "text", 1000));
        assertTrue(IsolatedCheckerRunner.shouldIsolate(poly, "elle", 1000));
        assertTrue(IsolatedCheckerRunner.shouldIsolate(poly, "doctor-duty", 1000));
        assertTrue(IsolatedCheckerRunner.shouldIsolate(poly, "stock-level", 1000));
        assertFalse(IsolatedCheckerRunner.shouldIsolate(poly, "range", 1000));

        assertTrue(IsolatedCheckerRunner.shouldIsolate(polySer, "text", 1000));
        assertTrue(IsolatedCheckerRunner.shouldIsolate(polySer, "doctor-duty", 1000));
        assertFalse(IsolatedCheckerRunner.shouldIsolate(polySer, "elle", 1000));

        assertFalse(IsolatedCheckerRunner.shouldIsolate(viper, "text", 1000));
        assertFalse(IsolatedCheckerRunner.shouldIsolate(elle, "elle", 1000));
        assertFalse(IsolatedCheckerRunner.shouldIsolate(null, "text", 1000));

        String key = "isovista.checker.dedicatedJvm";
        String previous = System.getProperty(key);
        System.setProperty(key, "true");
        try {
            assertFalse(IsolatedCheckerRunner.shouldIsolate(ssm, "text", 1000),
                    "already-isolated worker JVM must not nest another worker");
            assertFalse(IsolatedCheckerRunner.shouldIsolate(poly, "doctor-duty", 1000),
                    "already-isolated worker JVM must not nest another worker for predicates");
        } finally {
            if (previous == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, previous);
            }
        }
    }

    @Test
    void timeoutHardKillsWorkerAndGrandchildrenWithoutHarmingParallelOrSubsequentWork() throws Exception {
        Path marker = dir.resolve("hang-pids.txt");

        // Process registered under the calling thread, representing another task's external process.
        Process bystander = TimeoutProbeChecker.spawnSleeper();
        RuntimeInfoRecorder.addPid(bystander.pid());
        ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "parallel-checker-caller");
            t.setDaemon(true);
            return t;
        });
        try {
            // Concurrent isolated checker running in the same parent JVM.
            Future<CheckerResult> concurrent = pool.submit(() -> {
                try (IsolatedCheckerRunner.IsolatedRun run = IsolatedCheckerRunner.runIsolated(
                        new TimeoutProbeChecker(configFor("accept", null)),
                        IsolationLevel.SNAPSHOT_ISOLATION, "PolySI", configFor("accept", null),
                        sampleHistory(), "text", "sha-concurrent-accept", 20000L)) {
                    return run.getResult();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });

            CheckerResult timedOut;
            try (IsolatedCheckerRunner.IsolatedRun run = IsolatedCheckerRunner.runIsolated(
                    new TimeoutProbeChecker(configFor("hang", marker)),
                    IsolationLevel.SNAPSHOT_ISOLATION, "PolySI", configFor("hang", marker),
                    sampleHistory(), "text", "sha-timeout-case", 4000L)) {
                timedOut = run.getResult();
            }

            assertEquals(CheckerStatus.TIMEOUT, timedOut.getStatus());
            assertEquals("verification exceeded 4000 ms", timedOut.getError());
            assertEquals("sha-timeout-case", timedOut.getHistorySha256());
            assertTrue(timedOut.getStagesMs().isEmpty(), "timeout must not report a running worker profile");
            assertTrue(timedOut.getDurationMs() >= 3500L, "timeout duration should reflect real wall clock: " + timedOut.getDurationMs());
            assertNull(timedOut.getCounterexampleRef());

            assertTrue(Files.isRegularFile(marker), "probe worker should have started and written its pids");
            String[] pids = Files.readString(marker).trim().split("\\s+");
            assertEquals(2, pids.length);
            long workerPid = Long.parseLong(pids[0]);
            long grandchildPid = Long.parseLong(pids[1]);
            assertProcessDies(workerPid, "timed-out worker JVM");
            assertProcessDies(grandchildPid, "grandchild of timed-out worker");

            assertTrue(bystander.isAlive(), "unrelated process registered on caller thread must not be killed");

            CheckerResult concurrentResult = concurrent.get(30, TimeUnit.SECONDS);
            assertEquals(CheckerStatus.ACCEPT, concurrentResult.getStatus(),
                    "concurrent checker in the same JVM must complete: " + concurrentResult.getError());

            // Subsequent accept and reject checks overlap after a hard timeout and keep their own verdicts.
            Future<CheckerResult> acceptFuture = pool.submit(() -> runShort("accept"));
            Path bugDir = dir.resolve("bug-after");
            try (IsolatedCheckerRunner.IsolatedRun rejectRun = IsolatedCheckerRunner.runIsolated(
                    new TimeoutProbeChecker(configFor("reject", null)),
                    IsolationLevel.SNAPSHOT_ISOLATION, "PolySI", configFor("reject", null),
                    sampleHistory(), "text", "sha-followup-reject", 15000L)) {
                assertEquals(CheckerStatus.REJECT, rejectRun.result.getStatus());
                assertEquals("sha-followup-reject", rejectRun.result.getHistorySha256());
                String ref = rejectRun.copyCounterexampleTo(bugDir);
                assertEquals("conflict.dot", ref);
                assertEquals(ref, rejectRun.result.getCounterexampleRef());
                Path dot = bugDir.resolve(ref);
                assertTrue(Files.isRegularFile(dot) && Files.size(dot) > 0, "copied DOT must exist and be non-empty");
            }

            CheckerResult acceptAfter = acceptFuture.get(30, TimeUnit.SECONDS);
            assertEquals(CheckerStatus.ACCEPT, acceptAfter.getStatus());
            assertEquals("sha-followup-accept", acceptAfter.getHistorySha256());
            assertEquals(42L, acceptAfter.getStagesMs().get("probe_profile_ms"));
        } finally {
            RuntimeInfoRecorder.removePid(bystander.pid());
            bystander.destroyForcibly();
            pool.shutdownNow();
        }
    }

    private CheckerResult runShort(String mode) throws Exception {
        try (IsolatedCheckerRunner.IsolatedRun run = IsolatedCheckerRunner.runIsolated(
                new TimeoutProbeChecker(configFor(mode, null)),
                IsolationLevel.SNAPSHOT_ISOLATION, "PolySI", configFor(mode, null),
                sampleHistory(), "text", "sha-followup-" + mode, 15000L)) {
            return run.getResult();
        }
    }

    @Test
    void solverErrorAndWorkerCrashAreErrorsNotTimeoutsOrJvmDeath() throws Exception {
        CheckerResult error = runShort("error");
        assertEquals(CheckerStatus.ERROR, error.getStatus());
        assertTrue(error.getError().contains("probe simulated solver failure"), "unexpected error: " + error.getError());
        assertEquals(42L, error.getStagesMs().get("probe_profile_ms"));

        CheckerResult crashed = runShort("crash");
        assertEquals(CheckerStatus.ERROR, crashed.getStatus());
        assertTrue(crashed.getError().contains("137"), "crash exit code should be reported: " + crashed.getError());
        assertTrue(crashed.getStagesMs().isEmpty());
    }
}