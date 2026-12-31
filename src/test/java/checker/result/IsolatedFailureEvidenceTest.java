package checker.result;

import checker.IsolationLevel;
import config.Config;
import history.History;
import history.loader.TextHistoryLoader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import probetest.OomProbeChecker;
import probetest.TimeoutProbeChecker;
import util.RuntimeInfoRecorder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real worker JVM tests for unified OOM/timeout/error evidence and non-GC handle cleanup.
 * Tagged slow so L2 runs them; execute on a container with --init for reliable PID 1 reaping.
 */
@Tag("slow")
class IsolatedFailureEvidenceTest {
    @TempDir
    Path dir;

    private static Path tmpRoot() {
        return Path.of(System.getProperty("java.io.tmpdir"));
    }

    private static Set<Path> workerTempDirs() throws Exception {
        if (!Files.isDirectory(tmpRoot())) return Set.of();
        try (Stream<Path> stream = Files.list(tmpRoot())) {
            return stream.filter(p -> p.getFileName().toString().startsWith("isovista-checker-jvm-"))
                    .map(p -> p.toAbsolutePath().normalize())
                    .collect(Collectors.toSet());
        }
    }

    private static Set<Path> liveDirs() {
        return Set.copyOf(IsolatedCheckerRunner.LIVE_WORK_DIRS);
    }

    private History<Long, Long> sampleHistory(String name) throws Exception {
        Path file = dir.resolve(name + "-history.txt");
        Files.writeString(file, "w(1,1,1,0)\nr(1,1,1,0)\nw(1,2,2,1)\n");
        return new TextHistoryLoader().loadHistory(file.toString());
    }

    private static Properties oomProps(String mode) {
        Properties p = new Properties();
        p.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        p.setProperty("probe.oomMode", mode);
        return p;
    }

    private static Properties timeoutProps(String mode) {
        Properties p = new Properties();
        p.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        p.setProperty("probe.mode", mode);
        return p;
    }

    @Test
    void bare137IsErrorWhileOomEvidence137IsOomAndHeapExhaustionIsOom() throws Exception {
        Set<Path> dirsBefore = workerTempDirs();
        Set<Path> liveBefore = liveDirs();

        // Bare halt(137) with zero OOM evidence -> ERROR mentioning 137, never OOM.
        try (var bare = IsolatedCheckerRunner.runIsolated(
                new TimeoutProbeChecker(timeoutProps("crash")), IsolationLevel.SNAPSHOT_ISOLATION,
                "SNAPSHOT_ISOLATION", timeoutProps("crash"), sampleHistory("bare"), "text",
                "sha-bare137", 15000L)) {
            assertEquals(CheckerStatus.ERROR, bare.getResult().getStatus());
            assertTrue(bare.getResult().getError().contains("137"), bare.getResult().getError());
        }

        // Same halt(137) but worker emitted OOM evidence to its own worker.log -> OOM (priority 1).
        try (var oom137 = IsolatedCheckerRunner.runIsolated(
                new OomProbeChecker(oomProps("oom_log_then_halt137")), IsolationLevel.SNAPSHOT_ISOLATION,
                "SNAPSHOT_ISOLATION", oomProps("oom_log_then_halt137"), sampleHistory("oom137"), "text",
                "sha-oom137", 15000L)) {
            assertEquals(CheckerStatus.OOM, oom137.getResult().getStatus(), oom137.getResult().getError());
            assertTrue(oom137.getResult().getError().contains("out of memory"));
        }

        // Real bounded heap exhaustion under small worker heap override -> OOM, cleaned immediately.
        String prevHeap = System.getProperty(IsolatedCheckerRunner.WORKER_MAX_HEAP_MB_PROPERTY);
        System.setProperty(IsolatedCheckerRunner.WORKER_MAX_HEAP_MB_PROPERTY, "64");
        try {
            try (var heapOom = IsolatedCheckerRunner.runIsolated(
                    new OomProbeChecker(oomProps("heap_exhaustion")), IsolationLevel.SNAPSHOT_ISOLATION,
                    "SNAPSHOT_ISOLATION", oomProps("heap_exhaustion"), sampleHistory("heap"), "text",
                    "sha-heap", 30000L)) {
                assertEquals(CheckerStatus.OOM, heapOom.getResult().getStatus(), heapOom.getResult().getError());
            }
        } finally {
            if (prevHeap == null) System.clearProperty(IsolatedCheckerRunner.WORKER_MAX_HEAP_MB_PROPERTY);
            else System.setProperty(IsolatedCheckerRunner.WORKER_MAX_HEAP_MB_PROPERTY, prevHeap);
        }

        assertEquals(dirsBefore, workerTempDirs(), "no leftover worker temp dirs after OOM/crash runs");
        assertEquals(liveBefore, liveDirs(), "LIVE_WORK_DIRS restored to pre-test state");
    }

    @Test
    void constructorOomInsideWorkerMapsToOomNotGenericError() throws Exception {
        Set<Path> dirsBefore = workerTempDirs();
        try (var ctorOom = IsolatedCheckerRunner.runIsolated(
                new OomProbeChecker(oomProps("ctor_oom")), IsolationLevel.SNAPSHOT_ISOLATION,
                "SNAPSHOT_ISOLATION", oomProps("ctor_oom"), sampleHistory("ctor"), "text",
                "sha-ctor-oom", 15000L)) {
            assertEquals(CheckerStatus.OOM, ctorOom.getResult().getStatus(), ctorOom.getResult().getError());
            assertTrue(ctorOom.getResult().getError().contains("out of memory"));
        }
        assertEquals(dirsBefore, workerTempDirs());
    }

    @Test
    void concurrentOomTimeoutCrashAcceptRejectDoNotMisattributeOrHarmBystander() throws Exception {
        Set<Path> dirsBefore = workerTempDirs();
        Process bystander = new ProcessBuilder("sh", "-c", "sleep 60").start();
        RuntimeInfoRecorder.addPid(bystander.pid());
        ExecutorService pool = Executors.newFixedThreadPool(5);
        try {
            Future<CheckerResult> oomFuture = pool.submit(() -> {
                try (var r = IsolatedCheckerRunner.runIsolated(
                        new OomProbeChecker(oomProps("hang_with_oom_log")), IsolationLevel.SNAPSHOT_ISOLATION,
                        "SNAPSHOT_ISOLATION", oomProps("hang_with_oom_log"), sampleHistory("c-oom"), "text",
                        "sha-c-oom", 4000L)) {
                    return r.getResult();
                }
            });
            Future<CheckerResult> timeoutFuture = pool.submit(() -> {
                try (var r = IsolatedCheckerRunner.runIsolated(
                        new TimeoutProbeChecker(timeoutProps("hang")), IsolationLevel.SNAPSHOT_ISOLATION,
                        "SNAPSHOT_ISOLATION", timeoutProps("hang"), sampleHistory("c-to"), "text",
                        "sha-c-to", 3500L)) {
                    return r.getResult();
                }
            });
            Future<CheckerResult> crashFuture = pool.submit(() -> {
                try (var r = IsolatedCheckerRunner.runIsolated(
                        new TimeoutProbeChecker(timeoutProps("crash")), IsolationLevel.SNAPSHOT_ISOLATION,
                        "SNAPSHOT_ISOLATION", timeoutProps("crash"), sampleHistory("c-crash"), "text",
                        "sha-c-crash", 15000L)) {
                    return r.getResult();
                }
            });
            Future<CheckerResult> acceptFuture = pool.submit(() -> {
                try (var r = IsolatedCheckerRunner.runIsolated(
                        new TimeoutProbeChecker(timeoutProps("accept")), IsolationLevel.SNAPSHOT_ISOLATION,
                        "SNAPSHOT_ISOLATION", timeoutProps("accept"), sampleHistory("c-acc"), "text",
                        "sha-c-acc", 15000L)) {
                    return r.getResult();
                }
            });
            Path bugDir = dir.resolve("concurrent-bug");
            Future<String> rejectFuture = pool.submit(() -> {
                try (var r = IsolatedCheckerRunner.runIsolated(
                        new TimeoutProbeChecker(timeoutProps("reject")), IsolationLevel.SNAPSHOT_ISOLATION,
                        "SNAPSHOT_ISOLATION", timeoutProps("reject"), sampleHistory("c-rej"), "text",
                        "sha-c-rej", 15000L)) {
                    assertEquals(CheckerStatus.REJECT, r.getResult().getStatus(), r.getResult().getError());
                    String copied = r.copyCounterexampleTo(bugDir);
                    return copied != null && Files.isRegularFile(bugDir.resolve(copied)) ? copied : "copy-failed";
                }
            });

            CheckerResult oom = oomFuture.get(45, TimeUnit.SECONDS);
            assertEquals(CheckerStatus.OOM, oom.getStatus(), "OOM log must beat timeout when worker hangs: " + oom.getError());
            assertFalse(oom.getError().contains("verification exceeded"));

            CheckerResult timeout = timeoutFuture.get(45, TimeUnit.SECONDS);
            assertEquals(CheckerStatus.TIMEOUT, timeout.getStatus(), timeout.getError());
            assertEquals("verification exceeded 3500 ms", timeout.getError());

            CheckerResult crash = crashFuture.get(45, TimeUnit.SECONDS);
            assertEquals(CheckerStatus.ERROR, crash.getStatus(), crash.getError());
            assertTrue(crash.getError().contains("137"), crash.getError());

            CheckerResult accept = acceptFuture.get(45, TimeUnit.SECONDS);
            assertEquals(CheckerStatus.ACCEPT, accept.getStatus(), accept.getError());

            assertEquals("conflict.dot", rejectFuture.get(45, TimeUnit.SECONDS));

            assertTrue(bystander.isAlive(), "concurrent sibling worker cleanup must never kill caller bystander");
            assertEquals(dirsBefore, workerTempDirs(), "all concurrent worker temp dirs cleaned");
        } finally {
            RuntimeInfoRecorder.removePid(bystander.pid());
            RuntimeInfoRecorder.destroyProcessTree(bystander.toHandle());
            bystander.waitFor(5, TimeUnit.SECONDS);
            pool.shutdownNow();
        }
    }

    @Test
    void retainedRejectHandleExpiresByTtlAndExplicitReleaseWithoutGc() throws Exception {
        Set<Path> dirsBefore = workerTempDirs();
        Path archiveOut = dir.resolve("retained-archive");

        // First REJECT retained via CheckerRunner.finishIsolated, kept strongly reachable (never GC'd).
        var run1 = IsolatedCheckerRunner.runIsolated(
                new TimeoutProbeChecker(timeoutProps("reject")), IsolationLevel.SNAPSHOT_ISOLATION,
                "SNAPSHOT_ISOLATION", timeoutProps("reject"), sampleHistory("ret1"), "text",
                "sha-ret1", 15000L);
        CheckerResult result1 = CheckerRunner.finishIsolated(run1);
        assertEquals(CheckerStatus.REJECT, result1.getStatus(), result1.getError());
        assertNotEquals(dirsBefore, workerTempDirs(), "retained REJECT workDir is kept for counterexample archive");

        // Force TTL expiration while result1 is STILL strongly referenced -> cleaned without GC and without archive.
        int swept = CheckerRunner.sweepRetainedIsolated(
                System.nanoTime() + TimeUnit.HOURS.toNanos(2), CheckerRunner.retainedTtlNanos());
        assertTrue(swept >= 1, "expected TTL sweep to close retained handle");
        assertEquals(dirsBefore, workerTempDirs(), "TTL sweep must delete retained workDir even when result is live");
        assertNotNull(result1);

        // Second REJECT released explicitly (caller skips archive) -> freed immediately without GC.
        var run2 = IsolatedCheckerRunner.runIsolated(
                new TimeoutProbeChecker(timeoutProps("reject")), IsolationLevel.SNAPSHOT_ISOLATION,
                "SNAPSHOT_ISOLATION", timeoutProps("reject"), sampleHistory("ret2"), "text",
                "sha-ret2", 15000L);
        CheckerResult result2 = CheckerRunner.finishIsolated(run2);
        assertEquals(CheckerStatus.REJECT, result2.getStatus(), result2.getError());
        assertNotEquals(dirsBefore, workerTempDirs());
        CheckerRunner.releaseIsolatedResources(result2);
        assertEquals(dirsBefore, workerTempDirs(), "explicit release must remove retained workDir without GC");

        // Calling archive afterwards is safe and does not crash or recreate leaked handles.
        Path bug2 = dir.resolve("bug-after-release");
        assertNull(CheckerRunner.archiveCounterexample(result2, null, bug2));
        assertNotNull(result2.getCounterexampleNote());
        assertEquals(dirsBefore, workerTempDirs());
        assertNotNull(archiveOut);
    }
}
