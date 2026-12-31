package checker.result;

import checker.CheckContext;
import checker.IsolationLevel;
import config.Config;
import config.ConfigSanitizer;
import history.History;
import history.Operation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

/** R0 evidence-chain contracts: secret redaction sharing, conflict reachability, fail-closed context, assumptions. */
class R0EvidenceContractTest {

    @TempDir
    Path dir;

    private static Properties richSecretProps() {
        Properties p = new Properties();
        p.setProperty(Config.DB_PASSWORD, "DbSecret_991827");
        p.setProperty(Config.DB_URL, "jdbc:mysql://u:UrlPass_123@localhost:3306/db?password=QuerySecret_456&useSSL=false");
        p.setProperty("service.token", "SvcToken_778899");
        p.setProperty("custom.pwd", "CustomPwd_112233");
        p.setProperty("extra.credentialed_url", "https://svc:UrlUserInfo_445566@api.internal/v1");
        p.setProperty("service.endpoint", "https://svc:UrlUserInfo_445566@api.internal/v2");
        p.setProperty("custom.alpha", "alpha-keep-42");
        return p;
    }

    private static void assertSecretFree(String text) {
        assertNotNull(text);
        for (String secret : new String[]{"DbSecret_991827", "UrlPass_123", "QuerySecret_456", "SvcToken_778899",
                "CustomPwd_112233", "UrlUserInfo_445566"}) {
            assertFalse(text.contains(secret), "secret leaked: " + secret + " in " + text);
        }
    }

    private static String propsText(Properties p) {
        StringBuilder sb = new StringBuilder();
        for (String k : p.stringPropertyNames()) {
            sb.append(k).append('=').append(p.getProperty(k)).append('\n');
        }
        return sb.toString();
    }

    @Test
    void archiveLogAndWorkerShareSecretFilteringWithoutMutatingCaller() throws Exception {
        Properties source = richSecretProps();
        Properties archived = ConfigSanitizer.withoutSecrets(source);
        assertSecretFree(propsText(archived));
        assertNull(archived.getProperty("service.token"));
        assertNull(archived.getProperty("custom.pwd"));
        assertNull(archived.getProperty(Config.DB_PASSWORD));
        assertNull(archived.getProperty("extra.credentialed_url"));
        assertEquals("https://svc:<redacted>@api.internal/v2", archived.getProperty("service.endpoint"));
        assertEquals("alpha-keep-42", archived.getProperty("custom.alpha"));
        assertEquals("DbSecret_991827", source.getProperty(Config.DB_PASSWORD));

        Properties worker = IsolatedCheckerConfig.forChecker(source, IsolationLevel.SNAPSHOT_ISOLATION, "text");
        assertSecretFree(propsText(worker));
        assertNull(worker.getProperty("extra.credentialed_url"));
        assertNull(worker.getProperty(Config.DB_URL));
        assertEquals("alpha-keep-42", worker.getProperty("custom.alpha"));

        String logLine = ConfigSanitizer.redactCredentials("connect failed jdbc:mysql://u:UrlPass_123@h/db?password=QuerySecret_456");
        assertSecretFree(logLine);
        assertTrue(logLine.contains("<redacted>"));

        CheckerResult failed = invokeFailForRedaction("jdbc:postgresql://u:UrlPass_123@db:5432/x?token=SvcToken_778899");
        assertSecretFree(failed.getError());
    }

    private static CheckerResult invokeFailForRedaction(String message) throws Exception {
        Method m = CheckerRunner.class.getDeclaredMethod("fail", CheckerResult.class, Throwable.class, String.class);
        m.setAccessible(true);
        return (CheckerResult) m.invoke(null, new CheckerResult(), new IllegalStateException(message), "check failed");
    }

    @Test
    void conflictingIsolationAndHistoryTypeRejectedAtEntryAndNeverRunChecker() {
        Properties badIso = new Properties();
        badIso.setProperty(Config.CHECKER_ISOLATION, "SNAPSHOT_ISOLATION");
        IllegalArgumentException isoEx = assertThrows(IllegalArgumentException.class,
                () -> IsolatedCheckerConfig.forChecker(badIso, IsolationLevel.READ_COMMITTED, "text"));
        assertTrue(isoEx.getMessage().contains("Conflicting checker.isolation"));

        Properties consistentKey = new Properties();
        consistentKey.setProperty(Config.CHECKER_ISOLATION, "POLYSI+_SNAPSHOT_ISOLATION");
        Properties pinned = IsolatedCheckerConfig.forChecker(consistentKey, IsolationLevel.SNAPSHOT_ISOLATION, "text");
        assertEquals("SNAPSHOT_ISOLATION", pinned.getProperty(Config.CHECKER_ISOLATION));

        Properties multi = new Properties();
        multi.setProperty(Config.CHECKER_ISOLATION, "[READ_COMMITTED, SNAPSHOT_ISOLATION]");
        assertEquals("SNAPSHOT_ISOLATION",
                IsolatedCheckerConfig.forChecker(multi, IsolationLevel.SNAPSHOT_ISOLATION, "text")
                        .getProperty(Config.CHECKER_ISOLATION));

        try (CheckOutcome outcome = CheckerRunner.runSelected(CheckRequest.builder()
                .selectionKey("READ_COMMITTED").format("text").input(sampleHistory()).config(badIso)
                .timeoutMs(0L).archive(dir).build())) {
            CheckerResult r = outcome.getResult();
            assertEquals(CheckerStatus.ERROR, r.getStatus(), r.getError());
            assertTrue(r.getError().contains("Conflicting checker.isolation"), r.getError());
            assertTrue(r.getError().contains("checker configuration failed"), r.getError());
            assertFalse(r.isVerdict());
        }

        Properties badType = new Properties();
        badType.setProperty(Config.HISTORY_TYPE, "elle");
        IllegalArgumentException typeEx = assertThrows(IllegalArgumentException.class,
                () -> IsolatedCheckerConfig.forChecker(badType, IsolationLevel.READ_COMMITTED, "text"));
        assertTrue(typeEx.getMessage().contains("Conflicting history.type"));
        try (CheckOutcome outcome = CheckerRunner.runSelected(CheckRequest.builder()
                .selectionKey("READ_COMMITTED").format("text").input(sampleHistory()).config(badType)
                .timeoutMs(0L).archive(dir).build())) {
            CheckerResult r = outcome.getResult();
            assertEquals(CheckerStatus.ERROR, r.getStatus(), r.getError());
            assertTrue(r.getError().contains("Conflicting history.type"), r.getError());
        }
    }

    @Test
    void contextOfNeverFallsBackToUnfilteredCallerConfig() throws Exception {
        Method m = CheckerRunner.class.getDeclaredMethod("contextOf", String.class, IsolationLevel.class, String.class,
                Properties.class, Path.class, Path.class, String.class);
        m.setAccessible(true);
        Properties source = richSecretProps();

        CheckContext nullIso = (CheckContext) m.invoke(null, "SEL", null, "text", source, null, null, "sha");
        assertSecretFree(propsText(nullIso.getConfig()));
        assertNull(nullIso.getConfig().getProperty(Config.DB_PASSWORD));

        CheckContext normal = (CheckContext) m.invoke(null, "SEL", IsolationLevel.SNAPSHOT_ISOLATION, "text", source, null, null, "sha");
        assertSecretFree(propsText(normal.getConfig()));
        assertNull(normal.getConfig().getProperty("service.token"));

        source.setProperty(Config.CHECKER_ISOLATION, "SERIALIZABLE");
        CheckContext conflicting = (CheckContext) m.invoke(null, "SEL", IsolationLevel.SNAPSHOT_ISOLATION, "text", source, null, null, "sha");
        assertSecretFree(propsText(conflicting.getConfig()));
        assertEquals("SNAPSHOT_ISOLATION", conflicting.getConfig().getProperty(Config.CHECKER_ISOLATION));
    }

    @Test
    void skippedDurationsAreMeasuredOrExplicitAndAssumptionsCarryCodesAndText() {
        CheckerResult sk = CheckerResult.skipped("checker", "SI", "sha", "unsupported", 17L);
        assertEquals(17L, sk.getDurationMs());
        assertFalse(sk.isVerdict());

        try (CheckOutcome outcome = CheckerRunner.runSelected(CheckRequest.builder()
                .selectionKey("READ_COMMITTED").format("doctor-duty").input(new History<Long, Long>())
                .timeoutMs(0L).build())) {
            CheckerResult r = outcome.getResult();
            assertEquals(CheckerStatus.SKIPPED, r.getStatus(), r.getError());
            assertTrue(r.getDurationMs() >= 0L);
        }

        CheckerResult textResult = new CheckerResult();
        ModelAssumptions.addTo(textResult, "text", checker.VeriStrong_SI.SMTCheckerSI.class);
        assertTrue(textResult.getAssumptions().stream().anyMatch(a ->
                a.startsWith("text_session_id_renumbered: ") && a.contains("first-appearance")),
                textResult.getAssumptions().toString());
        assertTrue(textResult.getAssumptions().stream().anyMatch(a ->
                a.startsWith("native_text_txn_id_renumbered: ") && a.contains("dense 0-based")),
                textResult.getAssumptions().toString());

        CheckerResult elleResult = new CheckerResult();
        ModelAssumptions.addTo(elleResult, "elle", null);
        assertTrue(elleResult.getAssumptions().stream().anyMatch(a ->
                a.startsWith("elle_nonterminal_events_dropped: ") && a.contains(":invoke") && a.contains(":time")),
                elleResult.getAssumptions().toString());

        CheckerResult jvmText = new CheckerResult();
        ModelAssumptions.addTo(jvmText, "text", null);
        assertFalse(jvmText.getAssumptions().stream().anyMatch(a -> a.startsWith("native_text_txn_id_renumbered:")));

        try (CheckOutcome outcome = CheckerRunner.runSelected(CheckRequest.builder()
                .selectionKey("READ_COMMITTED").format("text").input(sampleHistory())
                .config(new Properties()).timeoutMs(0L).build())) {
            assertTrue(outcome.getResult().getAssumptions().stream().anyMatch(a -> a.startsWith("text_session_id_renumbered:")),
                    outcome.getResult().getAssumptions().toString());
        }
    }

    @Test
    void runJsonCarriesRuntimeJarShaFieldAndRevisionIgnoresRuntimeEnvAndCwd() throws Exception {
        Path sourceDir = dir.resolve("src");
        Path outDir = dir.resolve("run_r0");
        Files.createDirectories(sourceDir);
        Files.createDirectories(outDir);
        Files.writeString(sourceDir.resolve("output.log"), "r0 test log");
        run.RunRecord record = new run.RunRecord();
        record.setRunId("run_r0");
        record.setCodeRevision(util.BuildInfo.revision());
        record.setJarSha256("a".repeat(64));
        new run.RuntimeDataSerializer(outDir, 1L, "run_r0")
                .outputToPath(1, 0, new Properties(), false, sourceDir, java.util.List.of(), record);
        String runJson = Files.readString(outDir.resolve("run.json"));
        assertTrue(runJson.contains("\"jar_sha256\""), runJson);
        assertTrue(runJson.contains("a".repeat(64)), runJson);

        Path fakeGitDir = dir.resolve("other-checkout");
        Files.createDirectories(fakeGitDir.resolve(".git"));
        Files.writeString(fakeGitDir.resolve(".git/HEAD"), "1111111111111111111111111111111111111111\n");
        ProcessBuilder pb = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), RevisionPrinter.class.getName());
        pb.directory(fakeGitDir.toFile());
        pb.redirectErrorStream(true);
        pb.environment().put("ISOVISTA_COMMIT", "1111111111111111111111111111111111111111");
        pb.environment().put("GIT_COMMIT", "2222222222222222222222222222222222222222");
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(proc.waitFor(30, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(0, proc.exitValue(), output);
        String childRev = output.lines().filter(l -> l.startsWith("REV="))
                .map(l -> l.substring(4).trim()).reduce((a, b) -> b).orElse("");
        assertEquals(util.BuildInfo.revision(), childRev, output);
        assertFalse("1111111111111111111111111111111111111111".equals(childRev));
        assertFalse("2222222222222222222222222222222222222222".equals(childRev));
    }

    public static class RevisionPrinter {
        public static void main(String[] args) {
            System.out.println("REV=" + util.BuildInfo.revision());
        }
    }

    private static History<Long, Long> sampleHistory() {
        History<Long, Long> history = new History<>();
        var session = history.addSession(1L);
        var txn = history.addTransaction(session, 0L);
        txn.setSuccess(true);
        history.addOperation(txn, Operation.Type.WRITE, 1L, 1L);
        return history;
    }
}
