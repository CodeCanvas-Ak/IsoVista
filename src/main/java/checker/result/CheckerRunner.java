package checker.result;

import checker.Checker;
import checker.IsolationLevel;
import exceptions.NotImplementedException;
import history.History;
import history.RangeHistory;
import history.PredicateHistory;
import workload.PredicateType;
import lombok.extern.slf4j.Slf4j;
import util.Profiler;
import util.RuntimeInfoRecorder;

import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Runs one checker and always produces a unified result. Verification failures that
 * are not semantic verdicts (timeout, out of memory, crash, incompatible input) are
 * kept as explicit statuses instead of being reported as accept or reject.
 */
@Slf4j
public final class CheckerRunner {

    public static CheckerResult constructionFailure(Class<? extends Checker> checkerClass, IsolationLevel isolation,
                                                     String isolationConfig, String historySha256, Throwable e) {
        CheckerResult failed = new CheckerResult();
        failed.setChecker(checkerName(checkerClass));
        failed.setIsolation(isolationConfig);
        failed.setResolvedIsolation(isolation == null ? isolationConfig : isolation.toString());
        failed.setTag(failed.getChecker() + "-" + failed.getResolvedIsolation());
        failed.setHistorySha256(historySha256);
        failed.setCounterexampleFormat("none");
        return fail(failed, unwrap(e), "Cannot instantiate checker " + failed.getChecker());
    }

    private CheckerRunner() {
    }

    public static CheckerResult run(Class<? extends Checker> checkerClass, IsolationLevel isolation,
                                    String isolationConfig, Properties config, History history,
                                    String historyType, String historySha256, long timeoutMs) {
        Checker checker;
        try {
            checker = checkerClass.getDeclaredConstructor(Properties.class).newInstance(config);
        } catch (ReflectiveOperationException | LinkageError e) {
            return constructionFailure(checkerClass, isolation, isolationConfig, historySha256, e);
        }
        return run(checker, isolation, isolationConfig, config, history, historyType, historySha256, timeoutMs, null);
    }

    public static CheckerResult run(Checker checker, IsolationLevel isolation,
                                    String isolationConfig, History history,
                                    String historyType, String historySha256, long timeoutMs) {
        return run(checker, isolation, isolationConfig, null, history, historyType, historySha256, timeoutMs, null);
    }

    /**
     * Generic register run. JNI checkers (MonoSAT / SMT native) with a positive timeout run inside a
     * dedicated worker JVM so an uninterruptible native solve can be hard-killed; non-JNI checkers and
     * timeoutMs=0 runs keep the existing in-process execution. When historySource is non-null its raw
     * file bytes are supplied to the worker (preserving elle :fail/abortedWrites).
     */
    public static CheckerResult run(Checker checker, IsolationLevel isolation,
                                    String isolationConfig, Properties config, History history,
                                    String historyType, String historySha256, long timeoutMs,
                                    Path historySource) {
        String limitation = PredicateHistory.handles(historyType) ? "Use a typed predicate history" : null;
        if (limitation == null && checker != null && IsolatedCheckerRunner.shouldIsolate(checker, historyType, timeoutMs)) {
            IsolatedCheckerRunner.IsolatedRun isolated = IsolatedCheckerRunner.runIsolated(checker, isolation,
                    isolationConfig, config, history, historyType, historySha256, timeoutMs, historySource);
            return finishIsolated(isolated);
        }
        return execute(checker, isolation, isolationConfig, historyType, historySha256, timeoutMs,
                limitation, () -> checker.verify(history));
    }

    public static CheckerResult runRange(Checker<?, ?> checker, IsolationLevel isolation, String selection,
                                         RangeHistory history, String sha, long timeoutMs) {
        return runRange(checker, isolation, selection, history, sha, timeoutMs, null);
    }

    public static CheckerResult runRange(Checker<?, ?> checker, IsolationLevel isolation, String selection,
                                         RangeHistory history, String sha, long timeoutMs, Path archive) {
        return runPredicate(checker, isolation, selection, history, sha, timeoutMs, archive);
    }

    public static CheckerResult runPredicate(Checker<?, ?> checker, IsolationLevel isolation, String selection,
                                             PredicateHistory<?> history, String sha, long timeoutMs, Path archive) {
        return runPredicate(checker, isolation, selection, null, history, sha, timeoutMs, archive);
    }

    public static CheckerResult runPredicate(Checker<?, ?> checker, IsolationLevel isolation, String selection,
                                             Properties config, PredicateHistory<?> history, String sha,
                                             long timeoutMs, Path archive) {
        try {
            var type = PredicateType.of(history);
            String limitation = type.limitation(checker, history);
            if (limitation == null && IsolatedCheckerRunner.shouldIsolate(checker, type.id, timeoutMs)) {
                IsolatedCheckerRunner.IsolatedRun isolated = IsolatedCheckerRunner.runIsolatedPredicate(
                        checker, isolation, selection, config, history, type.id, sha, timeoutMs, archive);
                // Worker's runPredicate already appended type.assumption once.
                return finishIsolated(isolated);
            }
            var result = execute(checker, isolation, selection, type.id, sha, timeoutMs,
                    limitation, () -> type.verify(checker, history, archive));
            result.getAssumptions().add(type.assumption);
            return result;
        } catch (RuntimeException e) {
            // PredicateType.of and limitation() run before execute(): keep their failures inside
            // the unified ERROR result instead of letting exceptions escape to the caller.
            CheckerResult failed = new CheckerResult();
            failed.setChecker(checkerName(checker.getClass()));
            failed.setIsolation(selection);
            failed.setResolvedIsolation(isolation == null ? selection : isolation.toString());
            failed.setTag(failed.getChecker() + "-" + failed.getResolvedIsolation());
            failed.setHistorySha256(sha);
            failed.setCounterexampleFormat("none");
            String historyLabel = history == null ? "null" : history.getClass().getSimpleName();
            return fail(failed, unwrap(e), "predicate check setup failed for " + historyLabel);
        }
    }

    private static CheckerResult execute(Checker checker, IsolationLevel isolation, String isolationConfig,
                                         String historyType, String historySha256, long timeoutMs,
                                         String limitation, Callable<Boolean> verify) {
        String checkerName = checkerName(checker.getClass());
        String isolationName = isolation == null ? isolationConfig : isolation.toString();
        CheckerResult result = new CheckerResult();
        result.setChecker(checkerName);
        result.setIsolation(isolationConfig);
        result.setResolvedIsolation(isolationName);
        result.setTag(checkerName + "-" + isolationName);
        result.setHistorySha256(historySha256);
        result.setCounterexampleFormat("none");

        if (limitation != null || !checker.supportsHistoryType(historyType)) {
            result.setStatus(CheckerStatus.SKIPPED);
            result.setSkippedReason(limitation != null ? limitation : "checker does not support history type " + historyType);
            return result;
        }
        result.setCounterexampleFormat(checker.counterexampleFormat());

        long startedAt = System.nanoTime();
        try {
            Boolean verdict = timeoutMs > 0
                    ? verifyWithTimeout(verify, timeoutMs)
                    : verify.call();
            result.setDurationMs(elapsedMs(startedAt));
            result.setStatus(Boolean.TRUE.equals(verdict) ? CheckerStatus.ACCEPT : CheckerStatus.REJECT);
            if (Boolean.TRUE.equals(verdict)) {
                result.setCounterexampleNote("no counterexample: history accepted");
            }
        } catch (TimeoutException e) {
            result.setDurationMs(elapsedMs(startedAt));
            result.setStatus(CheckerStatus.TIMEOUT);
            result.setError("verification exceeded " + timeoutMs + " ms");
        } catch (OutOfMemoryError e) {
            result.setDurationMs(elapsedMs(startedAt));
            result.setStatus(CheckerStatus.OOM);
            result.setError("out of memory: " + e.getMessage());
        } catch (Throwable e) {
            result.setDurationMs(elapsedMs(startedAt));
            fail(result, unwrap(e), "verification failed");
        } finally {
            if (result.getStatus() != CheckerStatus.TIMEOUT) result.setStagesMs(profileOf(checker));
        }
        return result;
    }

    /**
     * Archives the counterexample produced by a rejected verification. When verification ran in an
     * isolated worker JVM, copies the artifact already produced by the worker's own checker instance,
     * so callers do not need a live in-process verifier on their prototype checker.
     */
    public static String archiveCounterexample(CheckerResult result, Checker checker, Path bugDirectory) {
        IsolatedCheckerRunner.IsolatedRun isolated = takeRetainedIsolatedRun(result);
        if (isolated != null) {
            try {
                return isolated.copyCounterexampleTo(bugDirectory);
            } finally {
                isolated.close();
            }
        }
        try {
            result.setCounterexampleRef(null);
            if ("dot".equals(result.getCounterexampleFormat())) {
                java.nio.file.Files.deleteIfExists(bugDirectory.resolve("conflict.dot"));
            }
            checker.outputCounterexample(bugDirectory.toString());
            return archivedReference(result, bugDirectory);
        } catch (NotImplementedException e) {
            result.setCounterexampleFormat("none");
            result.setCounterexampleNote("checker does not implement counterexample output");
            return null;
        } catch (Throwable e) {
            log.warn("Failed to archive counterexample for {}: {}", result.getTag(), e.toString());
            result.setCounterexampleNote("counterexample output failed: " + e);
            return null;
        }
    }

    private static String archivedReference(CheckerResult result, Path bugDirectory) throws java.io.IOException {
        String format = result.getCounterexampleFormat();
        if ("svg".equals(format)) {
            var files = bugDirectory.toFile().listFiles((dir, name) -> name.endsWith(".svg"));
            if (files == null || files.length == 0) {
                result.setCounterexampleNote("checker produced no SCC plot");
                return null;
            }
            String reference = files[0].getName();
            result.setCounterexampleRef(reference);
            result.setCounterexampleNote(files.length > 1 ? files.length + " SCC plots archived" : null);
            return reference;
        }
        if ("dot".equals(format)) {
            Path dot = bugDirectory.resolve("conflict.dot");
            if (!java.nio.file.Files.isRegularFile(dot)) {
                result.setCounterexampleNote("checker did not write a DOT file");
                return null;
            }
            if (java.nio.file.Files.size(dot) == 0) {
                java.nio.file.Files.delete(dot);
                result.setCounterexampleNote("checker produced an empty DOT file");
                return null;
            }
            String dotText = new String(java.nio.file.Files.readAllBytes(dot), java.nio.charset.StandardCharsets.UTF_8);
            if (!hasGraphStatements(dotText)) {
                java.nio.file.Files.delete(dot);
                result.setCounterexampleNote("checker produced a non-empty DOT file with no graph statements");
                return null;
            }
            result.setCounterexampleRef("conflict.dot");
            return "conflict.dot";
        }
        result.setCounterexampleNote("checker does not expose a counterexample graph");
        return null;
    }

    private static Boolean verifyWithTimeout(Callable<Boolean> verify, long timeoutMs)
            throws TimeoutException {
        FutureTask<Boolean> task = new FutureTask<>(verify);
        Thread worker = new Thread(Profiler.getInstance().withMemorySampling(task), "checker-timeout-guard");
        worker.setDaemon(true);
        worker.start();
        try {
            return task.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TimeoutException("interrupted while waiting for the checker");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof OutOfMemoryError) {
                throw (OutOfMemoryError) cause;
            }
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new IllegalStateException(cause);
        } finally {
            if (!task.isDone()) {
                task.cancel(true);
                RuntimeInfoRecorder.destroyRegisteredProcesses(worker);
            }
        }
    }

    private static final List<RetainedIsolatedRun> RETAINED_ISOLATED = new ArrayList<>();

    private static final class RetainedIsolatedRun {
        final WeakReference<CheckerResult> resultRef;
        final IsolatedCheckerRunner.IsolatedRun isolated;

        RetainedIsolatedRun(CheckerResult result, IsolatedCheckerRunner.IsolatedRun isolated) {
            this.resultRef = new WeakReference<>(result);
            this.isolated = isolated;
        }
    }

    private static CheckerResult finishIsolated(IsolatedCheckerRunner.IsolatedRun isolated) {
        CheckerResult result = isolated.getResult();
        if (result != null && result.getStatus() == CheckerStatus.REJECT) {
            synchronized (RETAINED_ISOLATED) {
                pruneRetainedLocked();
                RETAINED_ISOLATED.add(new RetainedIsolatedRun(result, isolated));
            }
        } else {
            isolated.close();
        }
        return result;
    }

    private static IsolatedCheckerRunner.IsolatedRun takeRetainedIsolatedRun(CheckerResult result) {
        synchronized (RETAINED_ISOLATED) {
            pruneRetainedLocked();
            for (Iterator<RetainedIsolatedRun> it = RETAINED_ISOLATED.iterator(); it.hasNext(); ) {
                RetainedIsolatedRun entry = it.next();
                if (entry.resultRef.get() == result) {
                    it.remove();
                    return entry.isolated;
                }
            }
            return null;
        }
    }

    private static void pruneRetainedLocked() {
        for (Iterator<RetainedIsolatedRun> it = RETAINED_ISOLATED.iterator(); it.hasNext(); ) {
            RetainedIsolatedRun entry = it.next();
            if (entry.resultRef.get() == null) {
                entry.isolated.close();
                it.remove();
            }
        }
    }

    private static boolean hasGraphStatements(String content) {
        if (content == null) return false;
        String text = content.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("(?m)//.*$", " ");
        int graphIdx = text.indexOf("digraph");
        int open = graphIdx >= 0 ? text.indexOf('{', graphIdx) : -1;
        int close = open >= 0 ? text.lastIndexOf('}') : -1;
        if (open < 0 || close <= open) return false;
        return !text.substring(open + 1, close).replace(";", " ").trim().isEmpty();
    }

    private static CheckerResult fail(CheckerResult result, Throwable cause, String message) {
        result.setStatus(CheckerStatus.ERROR);
        result.setError(message + ": " + cause);
        log.warn("Checker {} failed: {}", result.getTag(), cause.toString());
        return result;
    }

    private static Map<String, Long> profileOf(Checker checker) {
        try {
            Map<String, Long> profile = checker.getProfileInfo();
            return profile == null ? new LinkedHashMap<>() : new LinkedHashMap<>(profile);
        } catch (RuntimeException | Error e) {
            log.debug("Checker {} did not provide a profile: {}", checker.getClass().getSimpleName(), e.toString());
            return new LinkedHashMap<>();
        }
    }

    private static String checkerName(Class<? extends Checker> checkerClass) {
        try {
            return (String) checkerClass.getDeclaredField("NAME").get(null);
        } catch (ReflectiveOperationException e) {
            return checkerClass.getSimpleName();
        }
    }

    private static Throwable unwrap(Throwable error) {
        Throwable cause = error;
        while ((cause instanceof InvocationTargetException || cause instanceof ExecutionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    private static long elapsedMs(long startedAt) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
    }
}
