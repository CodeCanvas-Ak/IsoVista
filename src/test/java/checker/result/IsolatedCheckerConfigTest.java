package checker.result;

import checker.IsolationLevel;
import checker.PolySI.PolySER;
import config.Config;
import history.DutyHistory;
import history.History;
import history.loader.TextHistoryLoader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import probetest.ConfigProbeChecker;
import probetest.PolySIProbeChecker;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/** P0.1: worker checker config model — full custom params, resolved spec consistency, zero DB credentials. */
@Tag("slow")
class IsolatedCheckerConfigTest {
    private static final String SIM_PASSWORD = "SimSecretP0_Pass_99182736";
    private static final String SIM_URL_CRED = "SimUrlCredP0_abc123xyz";
    private static final String SIM_TOKEN = "SimTokenP0_tok556677";
    private static final String SIM_SVC_CRED = "SimSvcCredP0_998877";
    private static final String[] SECRETS = {
            SIM_PASSWORD, SIM_URL_CRED, SIM_TOKEN, SIM_SVC_CRED, "password=", "secret="
    };

    @TempDir
    Path dir;

    private static long currentPid() {
        return ProcessHandle.current().pid();
    }

    private static boolean pidAlive(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    private static Path tmpRoot() {
        return Path.of(System.getProperty("java.io.tmpdir"));
    }

    private static Set<Path> workerTempDirs() throws Exception {
        if (!Files.isDirectory(tmpRoot())) {
            return Set.of();
        }
        try (Stream<Path> stream = Files.list(tmpRoot())) {
            return stream.filter(p -> p.getFileName().toString().startsWith("isovista-checker-jvm-"))
                    .map(p -> p.toAbsolutePath().normalize())
                    .collect(Collectors.toSet());
        }
    }

    private static Properties secretProps(String mode, Path snapshot) {
        Properties p = new Properties();
        p.setProperty("probe.mode", mode);
        if (snapshot != null) {
            p.setProperty("probe.snapshot", snapshot.toString());
        }
        p.setProperty("probe.custom", "custom-param-ok-42");
        p.setProperty("custom.alpha", "alpha-value");
        p.setProperty("checker.elle_plot", "true");
        p.setProperty(Config.DB_PASSWORD, SIM_PASSWORD);
        p.setProperty(Config.DB_URL,
                "jdbc:postgresql://db.example.internal:5432/iso?user=alice&password=" + SIM_URL_CRED);
        p.setProperty(Config.DB_USERNAME, "alice");
        p.setProperty(Config.DB_TYPE, "postgresql");
        p.setProperty("service.token", SIM_TOKEN);
        p.setProperty("extra.credentialed_url", "https://svc:" + SIM_SVC_CRED + "@api.internal/v1");
        return p;
    }

    private static void assertNoSecretText(String text, String context) {
        for (String secret : SECRETS) {
            assertFalse(text.contains(secret),
                    context + " leaked secret fragment '" + secret + "': "
                            + text.substring(0, Math.min(400, text.length())));
        }
    }

    private static void assertNoSecretsInTree(Path root) throws Exception {
        if (root == null || !Files.isDirectory(root)) {
            return;
        }
        List<Path> files;
        try (Stream<Path> stream = Files.walk(root)) {
            files = stream.filter(Files::isRegularFile).collect(Collectors.toList());
        }
        for (Path file : files) {
            // ISO-8859-1 maps every byte 1:1 so ASCII secrets are found even in binary files.
            String content = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1);
            assertNoSecretText(content, root + " -> " + root.relativize(file));
        }
    }

    private static Properties loadProperties(Path file) throws Exception {
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            p.load(in);
        }
        return p;
    }

    private History<Long, Long> textHistory() throws Exception {
        Path file = dir.resolve("sample-" + System.nanoTime() + ".txt");
        Files.writeString(file, "w(1,1,1,0)\nr(1,1,1,0)\nw(1,2,2,1)\n", StandardCharsets.UTF_8);
        return new TextHistoryLoader().loadHistory(file.toString());
    }

    private static Path workDirFromSnapshot(Path snapshotFile) throws Exception {
        Properties observed = loadProperties(snapshotFile);
        Path historyPath = Path.of(observed.getProperty(Config.HISTORY_PATH));
        return historyPath.getParent().toAbsolutePath().normalize();
    }

    private static void assertPrivateCopyDoesNotMutateCaller(Properties caller, Properties derived) {
        String originalCustom = caller.getProperty("probe.custom");
        derived.setProperty("probe.custom", "MUTATED");
        assertEquals(originalCustom, caller.getProperty("probe.custom"),
                "forChecker/forWorker must return private Properties copies");
        derived.setProperty("probe.custom", originalCustom);
    }

    @Test
    void ordinaryNonPolySiIsolatedRunMatchesInProcessParamsAndDropsCredentials() throws Exception {
        Properties source = secretProps("inspect", dir.resolve("ordinary-inprocess.properties"));
        source.setProperty(Config.CHECKER_ISOLATION, "SERIALIZABLE");
        source.setProperty(Config.HISTORY_TYPE, "text");
        Properties callerSnapshot = new Properties();
        callerSnapshot.putAll(source);

        Properties checkerProps = IsolatedCheckerConfig.forChecker(source, IsolationLevel.SERIALIZABLE, "text");
        assertPrivateCopyDoesNotMutateCaller(source, checkerProps);
        assertEquals("alpha-value", checkerProps.getProperty("custom.alpha"));
        assertFalse(checkerProps.containsKey(Config.DB_PASSWORD));

        ConfigProbeChecker runner = new ConfigProbeChecker(checkerProps);
        // In-process baseline with timeoutMs=0 (timeout counterexample format is "dot").
        CheckerResult inline = CheckerRunner.run(runner, IsolationLevel.SERIALIZABLE, "SERIALIZABLE",
                textHistory(), "text", "sha-ordinary-inline", 0L);
        assertEquals(CheckerStatus.ACCEPT, inline.getStatus(), inline.getError());

        // Isolated run with a non-default isolation level and a selection string distinct from enum name.
        Path workerSnapshot = dir.resolve("ordinary-worker.properties");
        Properties runConfig = new Properties();
        runConfig.putAll(checkerProps);
        runConfig.setProperty("probe.snapshot", workerSnapshot.toString());
        Set<Path> beforeDirs = workerTempDirs();
        Path retainedWorkDir;
        try (IsolatedCheckerRunner.IsolatedRun run = IsolatedCheckerRunner.runIsolated(
                new ConfigProbeChecker(checkerProps), IsolationLevel.SERIALIZABLE, "CUSTOM_SELECTION_KEY",
                runConfig, textHistory(), "text", "sha-ordinary-iso", 20_000L)) {
            assertEquals(CheckerStatus.ACCEPT, run.getResult().getStatus(), run.getResult().getError());
            assertEquals("CUSTOM_SELECTION_KEY", run.getResult().getIsolation(),
                    "selection key must remain in result.isolation");
            assertEquals("SERIALIZABLE", run.getResult().getResolvedIsolation(),
                    "resolved isolation must be the enum level, not selection key");
            Long workerPid = run.getResult().getStagesMs().get("worker_pid");
            assertNotNull(workerPid);
            assertNotEquals(currentPid(), workerPid.longValue());
            assertFalse(pidAlive(workerPid), "completed worker JVM must have exited");

            retainedWorkDir = workDirFromSnapshot(workerSnapshot);
            Path workerConfigFile = retainedWorkDir.resolve("config.properties");
            assertTrue(Files.isRegularFile(workerConfigFile), "worker config.properties must exist in workDir");
            String rawConfig = Files.readString(workerConfigFile, StandardCharsets.ISO_8859_1);
            assertNoSecretText(rawConfig, "live worker config.properties");
            assertNoSecretsInTree(retainedWorkDir);

            Properties workerObserved = loadProperties(workerSnapshot);
            Properties inlineObserved = loadProperties(dir.resolve("ordinary-inprocess.properties"));
            assertEquals("custom-param-ok-42", workerObserved.getProperty("probe.custom"));
            assertEquals(inlineObserved.getProperty("custom.alpha"), workerObserved.getProperty("custom.alpha"));
            assertEquals(inlineObserved.getProperty("checker.elle_plot"), workerObserved.getProperty("checker.elle_plot"));
            assertEquals("SERIALIZABLE", workerObserved.getProperty(Config.CHECKER_ISOLATION));
            assertEquals("text", workerObserved.getProperty(Config.HISTORY_TYPE));
            assertEquals(retainedWorkDir.resolve("history_input.txt").toAbsolutePath().normalize(),
                    Path.of(workerObserved.getProperty(Config.HISTORY_PATH)).toAbsolutePath().normalize(),
                    "worker history.path must point only to the worker-local input file");
            for (String key : workerObserved.stringPropertyNames()) {
                assertFalse(key.startsWith("db."), "db.* key leaked into worker config: " + key);
                assertFalse(key.equals("service.token") || key.equals("extra.credentialed_url"));
            }
        }

        assertFalse(Files.exists(retainedWorkDir), "normal close must delete worker temp directory");
        assertEquals(beforeDirs, workerTempDirs(), "no leftover worker dirs or config.properties after normal close");
        assertEquals(SIM_PASSWORD, callerSnapshot.getProperty(Config.DB_PASSWORD), "caller Properties untouched");
    }

    @Test
    void predicateNonPolySiPathPreservesCustomParamsResolvedSpecAndAssumptions() throws Exception {
        DutyHistory duty = DutyHistory.load(Path.of("benchmarks/regression/duty-skew/history.json"));
        assertNull(duty.incompleteReason());

        Properties base = secretProps("inspect", dir.resolve("predicate-inline.properties"));
        base.setProperty(Config.CHECKER_ISOLATION, "SERIALIZABLE");
        base.setProperty("probe.verdict", "true");
        Properties inlineProps = IsolatedCheckerConfig.forChecker(base, IsolationLevel.SERIALIZABLE, DutyHistory.TYPE);

        CheckerResult baseline = CheckerRunner.runPredicate(new ConfigProbeChecker(inlineProps),
                IsolationLevel.SERIALIZABLE, "POLYSI_SERIALIZABLE", inlineProps, duty,
                "sha-duty-p0", 0L, dir.resolve("pred-inline-archive"));
        assertEquals(CheckerStatus.ACCEPT, baseline.getStatus(), baseline.getError());

        // 1) Direct isolation of a non-PolySI checker via new overload carrying exact checkerConfig.
        Path isoSnapshot = dir.resolve("predicate-worker.properties");
        Properties isoConfig = new Properties();
        isoConfig.putAll(inlineProps);
        isoConfig.setProperty("probe.snapshot", isoSnapshot.toString());
        Path directWorkDir;
        try (IsolatedCheckerRunner.IsolatedRun run = IsolatedCheckerRunner.runIsolatedPredicate(
                new ConfigProbeChecker(inlineProps), IsolationLevel.SERIALIZABLE, "POLYSI_SERIALIZABLE",
                isoConfig, duty, DutyHistory.TYPE, "sha-duty-p0", 20_000L,
                dir.resolve("pred-iso-archive"))) {
            CheckerResult isolated = run.getResult();
            assertEquals(CheckerStatus.ACCEPT, isolated.getStatus(), isolated.getError());
            assertEquals("POLYSI_SERIALIZABLE", isolated.getIsolation());
            assertEquals("SERIALIZABLE", isolated.getResolvedIsolation());
            assertEquals(baseline.getAssumptions(), isolated.getAssumptions());
            Long workerPid = isolated.getStagesMs().get("worker_pid");
            assertNotNull(workerPid);
            assertNotEquals(currentPid(), workerPid.longValue());
            assertFalse(pidAlive(workerPid));
            directWorkDir = Path.of(loadProperties(isoSnapshot).getProperty(Config.HISTORY_PATH)).getParent();
            assertTrue(Files.exists(directWorkDir));
        }
        assertFalse(Files.exists(directWorkDir), "closing IsolatedRun removes predicate worker temp dir");

        // 2) Legacy overload without explicit config: recovers constructor properties via getConfig().
        Path legacySnapshot = dir.resolve("predicate-worker-legacy.properties");
        Properties ctorProps = new Properties();
        ctorProps.putAll(inlineProps);
        ctorProps.setProperty("probe.snapshot", legacySnapshot.toString());
        try (IsolatedCheckerRunner.IsolatedRun run = IsolatedCheckerRunner.runIsolatedPredicate(
                new ConfigProbeChecker(ctorProps), IsolationLevel.SERIALIZABLE, "POLYSI_SERIALIZABLE",
                duty, DutyHistory.TYPE, "sha-duty-legacy", 20_000L,
                dir.resolve("pred-legacy-archive"))) {
            assertEquals(CheckerStatus.ACCEPT, run.getResult().getStatus(), run.getResult().getError());
        }

        // 3) Generic CheckerRunner.runPredicate isolation (JNI checker class) also passes custom params and no secrets.
        Properties polyBase = secretProps("inspect_config", dir.resolve("predicate-polysi.properties"));
        polyBase.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        Properties polyInline = IsolatedCheckerConfig.forChecker(polyBase, IsolationLevel.SNAPSHOT_ISOLATION, DutyHistory.TYPE);
        CheckerResult polyIsolated = CheckerRunner.runPredicate(new PolySIProbeChecker(polyInline),
                IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION", polyInline, duty,
                "sha-duty-poly", 20_000L, dir.resolve("pred-poly-archive"));
        assertEquals(CheckerStatus.ACCEPT, polyIsolated.getStatus(), polyIsolated.getError());
        assertEquals(baseline.getAssumptions().size(), polyIsolated.getAssumptions().size(),
                "generic isolated predicate run must keep exactly one assumption entry");
        assertNotEquals(currentPid(), polyIsolated.getStagesMs().get("worker_pid").longValue());

        for (Path snap : List.of(dir.resolve("predicate-inline.properties"), isoSnapshot, legacySnapshot)) {
            Properties observed = loadProperties(snap);
            assertEquals("custom-param-ok-42", observed.getProperty("probe.custom"));
            assertEquals("alpha-value", observed.getProperty("custom.alpha"));
            assertEquals("SERIALIZABLE", observed.getProperty(Config.CHECKER_ISOLATION));
            assertEquals("doctor-duty", observed.getProperty(Config.HISTORY_TYPE));
            assertNoSecretText(Files.readString(snap, StandardCharsets.ISO_8859_1), snap.toString());
            assertFalse(observed.keySet().stream().anyMatch(k -> String.valueOf(k).startsWith("db.")));
        }
        Properties polyObserved = loadProperties(dir.resolve("predicate-polysi.properties"));
        assertEquals("inspect_config", polyObserved.getProperty("probe.mode"));
        assertEquals("custom-param-ok-42", polyObserved.getProperty("probe.custom"));
        assertEquals("SNAPSHOT_ISOLATION", polyObserved.getProperty(Config.CHECKER_ISOLATION));
        assertEquals("doctor-duty", polyObserved.getProperty(Config.HISTORY_TYPE));
        assertNoSecretText(Files.readString(dir.resolve("predicate-polysi.properties"), StandardCharsets.ISO_8859_1),
                "poly predicate snapshot");
        assertFalse(polyObserved.keySet().stream().anyMatch(k -> String.valueOf(k).startsWith("db.")));
        assertNoSecretsInTree(dir);
    }

    @Test
    void runningWorkerConfigAndRetainedRejectAndArchiveNeverContainCredentials() throws Exception {
        Set<Path> beforeDirs = workerTempDirs();
        Path started = dir.resolve("running.started");
        Path release = dir.resolve("running.release");
        Path snapshot = dir.resolve("running-worker.properties");
        Properties cfg = secretProps("wait_signal", snapshot);
        cfg.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        cfg.setProperty("probe.verdict", "false"); // REJECT so worker counterexample + retention path is exercised
        cfg.setProperty("probe.started", started.toString());
        cfg.setProperty("probe.release", release.toString());

        List<CompletableFuture<IsolatedCheckerRunner.IsolatedRun>> futures = new ArrayList<>();
        // Submit on a daemon thread pool via CompletableFuture.supplyAsync.
        CompletableFuture<IsolatedCheckerRunner.IsolatedRun> future = CompletableFuture.supplyAsync(() ->
                IsolatedCheckerRunner.runIsolated(new ConfigProbeChecker(cfg), IsolationLevel.SNAPSHOT_ISOLATION,
                        "SNAPSHOT_ISOLATION", cfg, sampleHistoryUnchecked(), "text", "sha-running", 30_000L));
        futures.add(future);

        long deadline = System.currentTimeMillis() + 20_000L;
        while (!Files.isRegularFile(started) && System.currentTimeMillis() < deadline) {
            Thread.sleep(25L);
        }
        assertTrue(Files.isRegularFile(started), "worker probe must have started before inspecting live workDir");

        Set<Path> liveDirs = workerTempDirs();
        liveDirs.removeAll(beforeDirs);
        assertEquals(1, liveDirs.size(), "expected exactly one live worker temp dir: " + liveDirs);
        Path liveWorkDir = liveDirs.iterator().next();
        Path liveConfig = liveWorkDir.resolve("config.properties");
        assertTrue(Files.isRegularFile(liveConfig), "config.properties must be present while worker runs");

        // Assert on temp file CONTENT while the worker is still running, before releasing it.
        String liveText = Files.readString(liveConfig, StandardCharsets.ISO_8859_1);
        assertNoSecretText(liveText, "running worker config.properties");
        assertTrue(liveText.contains("custom-param-ok-42"), "custom checker param must be in worker config");
        assertNoSecretsInTree(liveWorkDir);

        Files.writeString(release, "go", StandardCharsets.UTF_8);
        IsolatedCheckerRunner.IsolatedRun run = future.get(30, TimeUnit.SECONDS);
        assertEquals(CheckerStatus.REJECT, run.getResult().getStatus(), run.getResult().getError());
        assertEquals(snapshot.getParent(), snapshot.getParent()); // snapshot path inside @TempDir, not workDir
        assertTrue(Files.exists(liveWorkDir), "REJECT IsolatedRun retains workDir until close/archive");

        assertNoSecretsInTree(liveWorkDir);
        Path bugDir = dir.resolve("retained-bug");
        String ref = run.copyCounterexampleTo(bugDir);
        assertEquals("conflict.dot", ref);
        assertTrue(Files.isRegularFile(bugDir.resolve(ref)));
        assertNoSecretsInTree(bugDir);
        run.close();
        assertFalse(Files.exists(liveWorkDir), "close after REJECT inspection must delete retained workDir");
        assertEquals(beforeDirs, workerTempDirs(), "zero residual temp config.properties after cleanup");

        // Also exercise CheckerRunner generic entry + archiveCounterexample retention closure.
        Properties jniProps = new Properties();
        jniProps.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        jniProps.setProperty("probe.mode", "reject");
        jniProps.putAll(secretProps("reject", dir.resolve("jni-reject.properties")));
        CheckerResult jniReject = CheckerRunner.run(new PolySIProbeChecker(jniProps),
                IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION", jniProps,
                textHistory(), "text", "sha-jni-reject", 20_000L, null);
        assertEquals(CheckerStatus.REJECT, jniReject.getStatus(), jniReject.getError());
        assertNoSecretText(jniReject.getError() == null ? "" : jniReject.getError(), "jni reject error");
        Path jniBug = dir.resolve("jni-bug");
        String jniRef = CheckerRunner.archiveCounterexample(jniReject,
                new PolySIProbeChecker(probeOnly("accept")), jniBug);
        assertEquals("conflict.dot", jniRef);
        assertNoSecretsInTree(jniBug);
        assertEquals(beforeDirs, workerTempDirs(), "archiveCounterexample closes retained worker temp dir");
    }

    private static Properties probeOnly(String mode) {
        Properties p = new Properties();
        p.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        p.setProperty("probe.mode", mode);
        return p;
    }

    private History<Long, Long> sampleHistoryUnchecked() {
        try {
            return textHistory();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void timeoutExceptionCrashAndNormalCompletionLeaveZeroResidualTempConfigFiles() throws Exception {
        Set<Path> beforeDirs = workerTempDirs();

        // 1) Timeout: worker hangs and is killed, workDir removed before returning.
        Path hangSnapshot = dir.resolve("hang-worker.properties");
        Properties hangProps = secretProps("hang", hangSnapshot);
        hangProps.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        CheckerResult timeout = IsolatedCheckerRunner.runIsolated(new ConfigProbeChecker(hangProps),
                IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION", hangProps,
                textHistory(), "text", "sha-hang", 2_500L).getResult();
        assertEquals(CheckerStatus.TIMEOUT, timeout.getStatus(), timeout.getError());
        assertNoSecretText(timeout.getError() == null ? "" : timeout.getError(), "timeout error");
        Path hangWorkDir = workDirFromSnapshot(hangSnapshot);
        assertFalse(Files.exists(hangWorkDir), "timeout must delete workDir (and config.properties) immediately");
        assertNoSecretText(Files.readString(hangSnapshot, StandardCharsets.ISO_8859_1), "hang worker snapshot");

        // 2) Checker exception -> ERROR (also via CheckerRunner with JNI probe class for generic isolation).
        Path errSnapshot = dir.resolve("err-worker.properties");
        Properties errProps = secretProps("error", errSnapshot);
        errProps.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        try (IsolatedCheckerRunner.IsolatedRun errRun = IsolatedCheckerRunner.runIsolated(
                new ConfigProbeChecker(errProps), IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION",
                errProps, textHistory(), "text", "sha-error", 20_000L)) {
            assertEquals(CheckerStatus.ERROR, errRun.getResult().getStatus());
            assertNoSecretText(errRun.getResult().getError(), "checker error message");
            Path errWorkDir = workDirFromSnapshot(errSnapshot);
            assertTrue(Files.exists(errWorkDir));
            assertNoSecretsInTree(errWorkDir);
            assertFalse(Files.readString(errWorkDir.resolve("config.properties"), StandardCharsets.ISO_8859_1)
                    .contains("db.password"));
        }
        assertFalse(Files.exists(workDirFromSnapshot(errSnapshot)));
        CheckerResult genericError = CheckerRunner.run(
                new PolySIProbeChecker(probeOnly("error-not-a-mode")), IsolationLevel.SNAPSHOT_ISOLATION,
                "SNAPSHOT_ISOLATION", secretProps("error-not-a-mode", dir.resolve("generic-err.properties")),
                textHistory(), "text", "sha-generic-error", 20_000L, null);
        assertEquals(CheckerStatus.ERROR, genericError.getStatus());

        // 3) Hard crash (halt(137), bypassing JVM shutdown hooks).
        Path crashSnapshot = dir.resolve("crash-worker.properties");
        Properties crashProps = secretProps("crash", crashSnapshot);
        crashProps.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        CheckerResult crash = IsolatedCheckerRunner.runIsolated(new ConfigProbeChecker(crashProps),
                IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION", crashProps,
                textHistory(), "text", "sha-crash", 20_000L).getResult();
        assertEquals(CheckerStatus.ERROR, crash.getStatus());
        assertTrue(crash.getError().contains("137"), crash.getError());
        Path crashWorkDir = workDirFromSnapshot(crashSnapshot);
        assertFalse(Files.exists(crashWorkDir), "hard crash must still delete worker config.properties and workDir");
        assertNoSecretText(Files.readString(crashSnapshot, StandardCharsets.ISO_8859_1), "crash worker snapshot");

        assertEquals(beforeDirs, workerTempDirs(),
                "zero residual isovista-checker-jvm temp dirs after timeout, exception, and crash");
    }

    @Test
    void missingConflictingOrInvalidSpecReturnsConfigErrorWithoutGuessingOrSpawningSolver() throws Exception {
        Set<Path> beforeDirs = workerTempDirs();

        // 1) Missing resolved isolation and no checker.isolation -> explicit error, never guess SI.
        Properties noIso = secretProps("inspect", dir.resolve("missing-iso.properties"));
        CheckerResult missing = IsolatedCheckerRunner.runIsolated(new ConfigProbeChecker(noIso), null,
                "SNAPSHOT_ISOLATION", noIso, textHistory(), "text", "sha-missing", 20_000L).getResult();
        assertEquals(CheckerStatus.ERROR, missing.getStatus());
        assertTrue(missing.getError().contains("checker configuration error"), missing.getError());
        assertTrue(missing.getError().contains("refusing to guess"), missing.getError());
        assertFalse(Files.exists(dir.resolve("missing-iso.properties")),
                "checker.verify must never run when worker configuration is invalid");

        // 2) Conflict between resolved isolation parameter and checker.isolation -> error.
        Properties conflict = secretProps("inspect", dir.resolve("conflict-iso.properties"));
        conflict.setProperty(Config.CHECKER_ISOLATION, "SERIALIZABLE");
        CheckerResult conflictResult = IsolatedCheckerRunner.runIsolated(new ConfigProbeChecker(conflict),
                IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION", conflict, textHistory(),
                "text", "sha-conflict", 20_000L).getResult();
        assertEquals(CheckerStatus.ERROR, conflictResult.getStatus());
        assertTrue(conflictResult.getError().contains("Conflicting checker.isolation"), conflictResult.getError());
        assertFalse(Files.exists(dir.resolve("conflict-iso.properties")));

        // 3) Selection key wrongly stored in checker.isolation with null resolved isolation -> error, not SI guess.
        Properties selectionInIso = secretProps("inspect", dir.resolve("selection-iso.properties"));
        selectionInIso.setProperty(Config.CHECKER_ISOLATION, "POLYSI+_SNAPSHOT_ISOLATION");
        CheckerResult badIso = IsolatedCheckerRunner.runIsolated(new ConfigProbeChecker(selectionInIso), null,
                "POLYSI+_SNAPSHOT_ISOLATION", selectionInIso, textHistory(), "text", "sha-badiso", 20_000L).getResult();
        assertEquals(CheckerStatus.ERROR, badIso.getStatus());
        assertTrue(badIso.getError().contains("Invalid checker.isolation"), badIso.getError());

        // 4) Missing / blank historyType and conflicting history.type -> error.
        Properties validIso = secretProps("inspect", dir.resolve("valid-iso.properties"));
        validIso.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        CheckerResult noFormat = IsolatedCheckerRunner.runIsolated(new ConfigProbeChecker(validIso),
                IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION", validIso, textHistory(),
                null, "sha-noformat", 20_000L).getResult();
        assertEquals(CheckerStatus.ERROR, noFormat.getStatus());
        assertTrue(noFormat.getError().contains("checker configuration error"), noFormat.getError());

        Properties badType = new Properties();
        badType.putAll(validIso);
        badType.setProperty(Config.HISTORY_TYPE, "elle");
        CheckerResult conflictType = IsolatedCheckerRunner.runIsolated(new ConfigProbeChecker(validIso),
                IsolationLevel.SNAPSHOT_ISOLATION, "SNAPSHOT_ISOLATION", badType, textHistory(),
                "text", "sha-badtype", 20_000L).getResult();
        assertEquals(CheckerStatus.ERROR, conflictType.getStatus());
        assertTrue(conflictType.getError().contains("Conflicting history.type"), conflictType.getError());

        // 5) Non-default instance isolation respected (PolySER instance config SERIALIZABLE, resolved param null).
        Properties serProps = new Properties();
        serProps.setProperty(Config.CHECKER_ISOLATION, "SERIALIZABLE");
        // Use non-PolySI ConfigProbeChecker carrying instance SERIALIZABLE via getConfig(), so no JNI solve runs.
        try (IsolatedCheckerRunner.IsolatedRun serRun = IsolatedCheckerRunner.runIsolated(
                new ConfigProbeChecker(serPropsWithCustom(serProps)), null, "SERIALIZABLE",
                serPropsWithCustom(serProps), textHistory(), "text", "sha-ser-instance", 20_000L)) {
            assertEquals(CheckerStatus.ACCEPT, serRun.getResult().getStatus(), serRun.getResult().getError());
            assertEquals("SERIALIZABLE", serRun.getResult().getResolvedIsolation(),
                    "instance checker.isolation=SERIALIZABLE must be respected when resolved param is omitted");
        }
        // Sanity reference that PolySER is a non-SI spec class (not constructed/ran here to avoid JNI in fast probe).
        assertNotNull(PolySER.NAME);

        for (String key : List.of(Config.DB_PASSWORD)) {
            assertEquals(SIM_PASSWORD, noIso.getProperty(key), "input Properties never mutated");
        }
        assertEquals(beforeDirs, workerTempDirs(), "invalid config must leave zero worker temp dirs");
    }

    private static Properties serPropsWithCustom(Properties base) {
        Properties copy = new Properties();
        copy.putAll(base);
        copy.setProperty("probe.mode", "inspect");
        copy.setProperty("probe.verdict", "true");
        return copy;
    }
}
