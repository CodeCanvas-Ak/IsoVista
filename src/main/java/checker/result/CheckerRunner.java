package checker.result;


import java.util.concurrent.Executors;
import checker.CheckContext;
import checker.Checker;
import checker.CheckerBinding;
import checker.CheckerCatalog;
import checker.CheckerModule;
import checker.HistoryAdapter;
import checker.IsolationLevel;
import checker.ProcessIsolationPolicy;
import config.ConfigSanitizer;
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
import java.util.Locale;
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
 *
 * <p>Generic dispatch uses {@link #runSelected(CheckRequest)}: (selection key, format) ->
 * manifest entry + explicit module factory + stateless HistoryAdapter. It never branches
 * on concrete checker classes. Legacy overloads are retained for existing callers and
 * delegate to the same adapter/execute core.</p>
 */
@Slf4j
public final class CheckerRunner {

    public static CheckerResult constructionFailure(Class<? extends Checker> checkerClass, IsolationLevel isolation,
                                                     String isolationConfig, String historySha256, Throwable e) {
        return constructionFailure(checkerName(checkerClass), isolation, isolationConfig, historySha256, e);
    }

    private static CheckerResult constructionFailure(String checkerLabel, IsolationLevel isolation,
                                                      String isolationConfig, String historySha256, Throwable e) {
        CheckerResult failed = baseMeta(checkerLabel, isolation, isolationConfig, historySha256, "none");
        return fail(failed, unwrap(e), "Cannot instantiate checker " + checkerLabel);
    }

    private CheckerRunner() {
    }

    /**
     * Single catalog-driven verification entry point. Resolves (selectionKey, format) to its manifest
     * entry and exact binding, builds a fresh checker instance via the module factory, checks format
     * and limitation constraints before spawning any worker, and applies processIsolation policy.
     */
    public static CheckOutcome runSelected(CheckRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("CheckRequest must not be null");
        }
        String selectionKey = request.getSelectionKey();
        String rawFormat = request.getFormat();
        String format = rawFormat == null ? "" : rawFormat.trim().toLowerCase(Locale.ROOT);
        String sha = request.getHistorySha256();
        long runStartedAt = System.nanoTime();

        CheckerCatalog.Entry entry = selectionKey == null ? null : CheckerCatalog.find(selectionKey);
        if (entry == null) {
            CheckerResult failed = baseMeta(selectionKey, null, selectionKey, sha, "none");
            failed.setError("Unknown isolation config: " + selectionKey);
            return new CheckOutcome(failed, null, null);
        }
        IsolationLevel isolation = entry.getIsolation();
        String checkerLabel = entry.getChecker();

        if (!entry.getFormats().contains(format)) {
            CheckerResult skipped = baseMeta(checkerLabel, isolation, selectionKey, sha, "none");
            skipped.setStatus(CheckerStatus.SKIPPED);
            skipped.setSkippedReason("checker does not support history type " + rawFormat);
            skipped.setDurationMs(elapsedMs(runStartedAt));
            ModelAssumptions.addTo(skipped, format, null);
            return new CheckOutcome(skipped, null, null);
        }

        CheckerBinding binding = CheckerCatalog.findBinding(entry.getConfig(), format);
        if (binding == null) {
            // Declared in manifest but no runnable binding: must be ERROR, never disguised as skipped.
            CheckerResult failed = baseMeta(checkerLabel, isolation, selectionKey, sha, "none");
            failed.setError("Missing checker binding for declared selection " + entry.getConfig()
                    + " and format " + format);
            return new CheckOutcome(failed, null, null);
        }

        Object input = request.getInput();
        if (input == null || !binding.getAdapter().getInputType().isInstance(input)) {
            CheckerResult failed = baseMeta(checkerLabel, isolation, selectionKey, sha, "none");
            failed.setError("Input type mismatch for format " + format + ": expected "
                    + binding.getAdapter().getInputType().getSimpleName() + ", got "
                    + (input == null ? "null" : input.getClass().getName()));
            return new CheckOutcome(failed, null, null);
        }

        Properties effectiveConfig;
        try {
            effectiveConfig = IsolatedCheckerConfig.forChecker(request.getConfig(), isolation, format);
        } catch (RuntimeException e) {
            CheckerResult failed = baseMeta(checkerLabel, isolation, selectionKey, sha, "none");
            return new CheckOutcome(fail(failed, unwrap(e), "checker configuration failed"), null, null);
        }

        Checker<?, ?> checker;
        try {
            checker = binding.getModule().getFactory().create(effectiveConfig);
            if (checker == null) {
                throw new IllegalStateException("Factory returned null checker instance");
            }
        } catch (OutOfMemoryError e) {
            return new CheckOutcome(constructionFailure(checkerLabel, isolation, selectionKey, sha, e), null, null);
        } catch (RuntimeException | LinkageError e) {
            return new CheckOutcome(constructionFailure(checkerLabel, isolation, selectionKey, sha, e), null, null);
        }

        // Limitation / observation completeness is computed in caller BEFORE spawning any worker.
        CheckContext ctx = contextOf(selectionKey, isolation, format, effectiveConfig,
                request.getArchive(), request.getHistorySource(), sha);
        String limitation;
        try {
            limitation = computeLimitation(binding.getAdapter(), checker, input, ctx);
        } catch (RuntimeException | Error e) {
            CheckerResult failed = baseMeta(checkerLabel, isolation, selectionKey, sha, "none");
            ModelAssumptions.addTo(failed, format, binding.getModule().getCheckerClass());
            return new CheckOutcome(fail(failed, unwrap(e), "checker limitation failed for " + format), null, null);
        }
        if (limitation != null) {
            CheckerResult skipped = baseMeta(checkerLabel, isolation, selectionKey, sha, "none");
            skipped.setStatus(CheckerStatus.SKIPPED);
            skipped.setSkippedReason(ConfigSanitizer.redactCredentials(limitation));
            skipped.setDurationMs(elapsedMs(runStartedAt));
            ModelAssumptions.addTo(skipped, format, binding.getModule().getCheckerClass());
            return new CheckOutcome(skipped, null, null);
        }

        long timeoutMs = request.getTimeoutMs();
        ProcessIsolationPolicy policy = entry.getProcessIsolation();
        boolean isolate = policy != null
                && policy.shouldIsolate(timeoutMs, Boolean.getBoolean(IsolatedCheckerRunner.DEDICATED_JVM_PROPERTY));
        if (isolate) {
            long workerTimeoutMs = timeoutMs > 0 ? timeoutMs : IsolatedCheckerRunner.DEFAULT_WORKER_TIMEOUT_MS;
            IsolatedCheckerRunner.IsolatedRun isolated = IsolatedCheckerRunner.runBindingIsolated(
                    entry, binding, isolation, selectionKey, effectiveConfig, input, format, sha,
                    workerTimeoutMs, request.getHistorySource(), request.getArchive());
            CheckerResult result = isolated.getResult();
            if (result != null) {
                ModelAssumptions.addTo(result, format, binding.getModule().getCheckerClass());
            }
            if (result != null && result.getStatus() == CheckerStatus.REJECT) {
                return new CheckOutcome(result, null, isolated);
            }
            isolated.close();
            if (result == null) {
                result = baseMeta(checkerLabel, isolation, selectionKey, sha, "none");
                result.setError("isolated worker returned no result");
            }
            return new CheckOutcome(result, null, null);
        }

        CheckerResult result = runBindingExecute(binding, checker, input, isolation, selectionKey, checkerLabel,
                sha, timeoutMs, ctx, null);
        ModelAssumptions.addTo(result, format, binding.getModule().getCheckerClass());
        return new CheckOutcome(result, result.getStatus() == CheckerStatus.REJECT ? checker : null, null);
    }

    /**
     * In-process execution core for catalog bindings, also invoked directly by isolated worker JVMs
     * (with timeoutMs=0 so it never nests another worker).
     */
    static CheckerResult runCatalogBindingInProcess(CheckerBinding binding, Checker<?, ?> checker, Object input,
                                                     IsolationLevel isolation, String selectionKey,
                                                     Properties checkerConfig, String historyType,
                                                     String historySha256, Path historySource, Path archive) {
        String checkerLabel = binding.getEntry().getChecker();
        CheckContext ctx = contextOf(selectionKey, isolation, historyType, checkerConfig, archive, historySource, historySha256);
        String limitation;
        try {
            limitation = computeLimitation(binding.getAdapter(), checker, input, ctx);
        } catch (RuntimeException | Error e) {
            CheckerResult failed = baseMeta(checkerLabel, isolation, selectionKey, historySha256, "none");
            ModelAssumptions.addTo(failed, historyType, binding.getModule().getCheckerClass());
            return fail(failed, unwrap(e), "checker limitation failed for " + historyType);
        }
        CheckerResult result = runBindingExecute(binding, checker, input, isolation, selectionKey, checkerLabel,
                historySha256, 0L, ctx, limitation);
        ModelAssumptions.addTo(result, historyType, binding.getModule().getCheckerClass());
        return result;
    }

    private static CheckerResult runBindingExecute(CheckerBinding binding, Checker<?, ?> checker, Object input,
                                                    IsolationLevel isolation, String selectionKey,
                                                    String checkerLabel, String sha, long timeoutMs,
                                                    CheckContext ctx, String limitation) {
        HistoryAdapter<?, ?> adapter = binding.getAdapter();
        return execute(checker, isolation, selectionKey, ctx.getFormat(), sha, timeoutMs, limitation,
                () -> adapter.verifyWith(checker, input, ctx), checkerLabel);
    }

    private static String computeLimitation(HistoryAdapter<?, ?> adapter, Checker<?, ?> checker, Object input, CheckContext ctx) {
        String reason = input instanceof PredicateHistory<?> ? ((PredicateHistory<?>) input).incompleteReason() : null;
        return reason != null ? reason : adapter.limitFor(checker, input, ctx);
    }

    private static void addAssumptionOnce(CheckerResult result, String assumption) {
        if (result != null && assumption != null && !result.getAssumptions().contains(assumption)) {
            result.getAssumptions().add(assumption);
        }
    }

    private static CheckContext contextOf(String selectionKey, IsolationLevel isolation, String format,
                                          Properties config, Path archive, Path historySource, String sha) {
        Properties safeConfig = IsolatedCheckerConfig.pinFiltered(config, isolation, format);
        return new CheckContext(selectionKey, isolation, format, safeConfig, archive, historySource, sha);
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

    public static CheckerResult run(Checker checker, IsolationLevel isolation,
                                    String isolationConfig, Properties config, History history,
                                    String historyType, String historySha256, long timeoutMs) {
        return run(checker, isolation, isolationConfig, config, history, historyType, historySha256, timeoutMs, null);
    }

    public static CheckerResult run(Class<? extends Checker> checkerClass, IsolationLevel isolation,
                                    String isolationConfig, Properties config, History history,
                                    String historyType, String historySha256, long timeoutMs, Path historySource) {
        Checker checker;
        try {
            checker = checkerClass.getDeclaredConstructor(Properties.class).newInstance(config);
        } catch (ReflectiveOperationException | LinkageError e) {
            return constructionFailure(checkerClass, isolation, isolationConfig, historySha256, e);
        }
        return run(checker, isolation, isolationConfig, config, history, historyType, historySha256, timeoutMs, historySource);
    }

    /** Legacy instance-based register run; resolves the adapter from the checker's module when known. */
    public static CheckerResult run(Checker checker, IsolationLevel isolation,
                                    String isolationConfig, Properties config, History history,
                                    String historyType, String historySha256, long timeoutMs,
                                    Path historySource) {
        if (checker == null) {
            return constructionFailure("null", isolation, isolationConfig, historySha256,
                    new IllegalArgumentException("checker must not be null"));
        }
        String format = historyType == null ? "" : historyType;
        String normalized = format.trim().toLowerCase(Locale.ROOT);
        CheckerModule module = CheckerCatalog.findModuleForClass(checker.getClass());
        String limitation = null;
        if (workload.PredicateType.handles(format)) {
            limitation = "Use a typed predicate history";
        } else if (module != null && !module.getFormats().containsKey(normalized)) {
            limitation = "checker does not support history type " + historyType;
        }
        if (limitation == null && IsolatedCheckerRunner.shouldIsolate(checker, historyType, timeoutMs)) {
            IsolatedCheckerRunner.IsolatedRun isolated = IsolatedCheckerRunner.runIsolated(checker, isolation,
                    isolationConfig, config, history, historyType, historySha256, timeoutMs, historySource);
            return finishIsolated(isolated);
        }
        final HistoryAdapter<?, ?> adapter = limitation == null
                ? CheckerCatalog.adapterForInstance(checker, format) : null;
        final CheckContext ctx = contextOf(isolationConfig, isolation, normalized, config, null, historySource, historySha256);
        if (limitation == null && adapter != null) {
            try {
                limitation = adapter.limitFor(checker, history, ctx);
            } catch (RuntimeException | Error e) {
                CheckerResult failed = baseMeta(checkerName(checker.getClass()), isolation, isolationConfig,
                        historySha256, "none");
                return fail(failed, unwrap(e), "checker limitation failed for " + format);
            }
        }
        final String limit = limitation;
        return execute(checker, isolation, isolationConfig, historyType, historySha256, timeoutMs,
                limit, () -> adapter != null ? adapter.verifyWith(checker, history, ctx) : checker.verify(history), null);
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

    /** Legacy instance-based predicate run delegating to module adapters instead of Checker hooks. */
    public static CheckerResult runPredicate(Checker<?, ?> checker, IsolationLevel isolation, String selection,
                                             Properties config, PredicateHistory<?> history, String sha,
                                             long timeoutMs, Path archive) {
        try {
            if (checker == null) {
                throw new IllegalArgumentException("checker must not be null");
            }
            var type = PredicateType.of(history);
            final HistoryAdapter<?, ?> adapter = CheckerCatalog.adapterForInstance(checker, type.id);
            final CheckContext ctx = contextOf(selection, isolation, type.id, config, archive, null, sha);
            String limitation;
            if (history.incompleteReason() != null) {
                limitation = history.incompleteReason();
            } else if (adapter == null) {
                limitation = "checker does not support history type " + type.id;
            } else {
                limitation = adapter.limitFor(checker, history, ctx);
            }
            if (limitation == null && IsolatedCheckerRunner.shouldIsolate(checker, type.id, timeoutMs)) {
                IsolatedCheckerRunner.IsolatedRun isolated = IsolatedCheckerRunner.runIsolatedPredicate(
                        checker, isolation, selection, config, history, type.id, sha, timeoutMs, archive);
                CheckerResult result = finishIsolated(isolated);
                addAssumptionOnce(result, type.assumption);
                return result;
            }
            final String limit = limitation;
            var result = execute(checker, isolation, selection, type.id, sha, timeoutMs,
                    limit, () -> adapter != null && adapter.verifyWith(checker, history, ctx), null);
            addAssumptionOnce(result, type.assumption);
            return result;
        } catch (RuntimeException e) {
            // PredicateType.of and adapter.limitFor run before execute(): keep their failures inside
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
                                         String limitation, Callable<Boolean> verify, String checkerLabel) {
        String resolvedLabel = checkerLabel != null ? checkerLabel : checkerName(checker.getClass());
        String isolationName = isolation == null ? isolationConfig : isolation.toString();
        CheckerResult result = new CheckerResult();
        result.setChecker(resolvedLabel);
        result.setIsolation(isolationConfig);
        result.setResolvedIsolation(isolationName);
        result.setTag(resolvedLabel + "-" + isolationName);
        result.setHistorySha256(historySha256);
        result.setCounterexampleFormat("none");

        if (limitation != null) {
            long limitationStartedAt = System.nanoTime();
            result.setStatus(CheckerStatus.SKIPPED);
            result.setSkippedReason(ConfigSanitizer.redactCredentials(limitation));
            result.setDurationMs(elapsedMs(limitationStartedAt));
            return result;
        }
        result.setCounterexampleFormat(safeCounterexampleFormat(checker));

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

    private static String safeCounterexampleFormat(Checker<?, ?> checker) {
        try {
            String format = checker.counterexampleFormat();
            return format == null ? "none" : format;
        } catch (RuntimeException | Error e) {
            return "none";
        }
    }

    /**
     * Archives the counterexample produced by a rejected verification. Only REJECT results may
     * archive a counterexample. When verification ran in an isolated worker JVM, copies the
     * artifact already produced by the worker's own checker instance.
     */
    public static String archiveCounterexample(CheckerResult result, Checker checker, Path bugDirectory) {
        IsolatedCheckerRunner.IsolatedRun isolated = takeRetainedIsolatedRun(result);
        if (isolated != null) {
            try {
                if (result != null && result.getStatus() == CheckerStatus.REJECT) {
                    return isolated.copyCounterexampleTo(bugDirectory);
                }
                return null;
            } finally {
                isolated.close();
            }
        }
        if (result == null || result.getStatus() != CheckerStatus.REJECT) {
            return null;
        }
        if (checker == null) {
            result.setCounterexampleNote("no checker instance available for counterexample output");
            return null;
        }
        try {
            result.setCounterexampleRef(null);
            if ("dot".equals(result.getCounterexampleFormat())) {
                java.nio.file.Files.deleteIfExists(bugDirectory.resolve("conflict.dot"));
            }
            checker.outputCounterexample(bugDirectory.toString());
            return archivedReference(result, bugDirectory);
        } catch (NotImplementedException e) {
            cleanupPartialDot(bugDirectory);
            result.setCounterexampleFormat("none");
            result.setCounterexampleNote("checker does not implement counterexample output");
            return null;
        } catch (Throwable e) {
            cleanupPartialDot(bugDirectory);
            log.warn("Failed to archive counterexample for {}: {}", result.getTag(), ConfigSanitizer.redactCredentials(e.toString()));
            result.setCounterexampleNote("counterexample output failed: " + e);
            return null;
        }
    }

    private static void cleanupPartialDot(Path bugDirectory) {
        if (bugDirectory == null) {
            return;
        }
        try {
            java.nio.file.Files.deleteIfExists(bugDirectory.resolve("conflict.dot"));
        } catch (Exception ignored) {
            // Best-effort removal of partial DOT artifacts on archive failure.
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

    private static final String RETAINED_TTL_MS_PROPERTY = "isovista.checker.retainedTtlMs";
    private static final long DEFAULT_RETAINED_TTL_MS = 60_000L;
    private static final int MAX_RETAINED_ISOLATED = 64;
    private static final List<RetainedIsolatedRun> RETAINED_ISOLATED = new ArrayList<>();

    /** Lazy daemon sweeper so skipped counterexample archives never depend on GC to free worker dirs. */
    private static final class RetainedSweeper {
        static final java.util.concurrent.ScheduledExecutorService EXECUTOR = start();

        private static java.util.concurrent.ScheduledExecutorService start() {
            java.util.concurrent.ScheduledExecutorService svc = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "isolated-retained-sweeper");
                thread.setDaemon(true);
                return thread;
            });
            svc.scheduleWithFixedDelay(() -> {
                try {
                    sweepRetainedIsolated(System.nanoTime(), retainedTtlNanos());
                } catch (Throwable ignored) {
                    // Sweeper must keep running even if one cleanup fails.
                }
            }, 1L, 1L, TimeUnit.SECONDS);
            return svc;
        }
    }

    private static final class RetainedIsolatedRun {
        final WeakReference<CheckerResult> resultRef;
        final IsolatedCheckerRunner.IsolatedRun isolated;
        final long retainedAtNanos;

        RetainedIsolatedRun(CheckerResult result, IsolatedCheckerRunner.IsolatedRun isolated) {
            this.resultRef = new WeakReference<>(result);
            this.isolated = isolated;
            this.retainedAtNanos = System.nanoTime();
        }
    }

    static long retainedTtlNanos() {
        long millis = DEFAULT_RETAINED_TTL_MS;
        try {
            String raw = System.getProperty(RETAINED_TTL_MS_PROPERTY);
            if (raw != null) {
                long parsed = Long.parseLong(raw.trim());
                if (parsed > 0L) millis = parsed;
            }
        } catch (NumberFormatException ignored) {
            // Use default TTL for malformed override.
        }
        return TimeUnit.MILLISECONDS.toNanos(millis);
    }

    static CheckerResult finishIsolated(IsolatedCheckerRunner.IsolatedRun isolated) {
        CheckerResult result = isolated.getResult();
        if (result != null && result.getStatus() == CheckerStatus.REJECT) {
            List<IsolatedCheckerRunner.IsolatedRun> evicted = new ArrayList<>();
            synchronized (RETAINED_ISOLATED) {
                RetainedSweeper.EXECUTOR.toString();
                RETAINED_ISOLATED.add(new RetainedIsolatedRun(result, isolated));
                while (RETAINED_ISOLATED.size() > MAX_RETAINED_ISOLATED) {
                    evicted.add(RETAINED_ISOLATED.remove(0).isolated);
                }
            }
            for (var old : evicted) old.close();
        } else {
            isolated.close();
        }
        return result;
    }

    private static IsolatedCheckerRunner.IsolatedRun takeRetainedIsolatedRun(CheckerResult result) {
        if (result == null) {
            return null;
        }
        sweepRetainedIsolated(System.nanoTime(), retainedTtlNanos());
        synchronized (RETAINED_ISOLATED) {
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

    /** Explicitly releases a retained isolated counterexample handle without archiving it. */
    public static void releaseIsolatedResources(CheckerResult result) {
        IsolatedCheckerRunner.IsolatedRun retained = takeRetainedIsolatedRun(result);
        if (retained != null) {
            retained.close();
        }
    }

    static int sweepRetainedIsolated() {
        return sweepRetainedIsolated(System.nanoTime(), retainedTtlNanos());
    }

    static int sweepRetainedIsolated(long nowNanos, long ttlNanos) {
        List<IsolatedCheckerRunner.IsolatedRun> toClose = new ArrayList<>();
        synchronized (RETAINED_ISOLATED) {
            for (Iterator<RetainedIsolatedRun> it = RETAINED_ISOLATED.iterator(); it.hasNext(); ) {
                RetainedIsolatedRun entry = it.next();
                if (entry.resultRef.get() == null || nowNanos - entry.retainedAtNanos >= ttlNanos) {
                    toClose.add(entry.isolated);
                    it.remove();
                }
            }
        }
        for (var run : toClose) {
            run.close();
        }
        return toClose.size();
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

    private static CheckerResult baseMeta(String checkerLabel, IsolationLevel isolation, String isolationConfig,
                                          String historySha256, String counterexampleFormat) {
        CheckerResult result = new CheckerResult();
        String resolved = isolation == null ? isolationConfig : isolation.toString();
        result.setChecker(checkerLabel);
        result.setIsolation(isolationConfig);
        result.setResolvedIsolation(resolved);
        result.setTag(checkerLabel + "-" + resolved);
        result.setHistorySha256(historySha256);
        result.setCounterexampleFormat(counterexampleFormat);
        return result;
    }

    private static CheckerResult fail(CheckerResult result, Throwable cause, String message) {
        OutOfMemoryError oom = findOutOfMemoryError(cause);
        if (oom != null) {
            result.setStatus(CheckerStatus.OOM);
            result.setError(ConfigSanitizer.redactCredentials(
                    "out of memory: " + (oom.getMessage() != null ? oom.getMessage() : oom.getClass().getSimpleName())));
            log.warn("Checker {} ran out of memory: {}", result.getTag(), ConfigSanitizer.redactCredentials(oom.getMessage()));
            return result;
        }
        result.setStatus(CheckerStatus.ERROR);
        result.setError(ConfigSanitizer.redactCredentials(message + ": " + cause));
        log.warn("Checker {} failed: {}", result.getTag(), ConfigSanitizer.redactCredentials(cause.toString()));
        return result;
    }

    static OutOfMemoryError findOutOfMemoryError(Throwable cause) {
        Throwable current = cause;
        for (int depth = 0; current != null && depth < 32; depth++) {
            if (current instanceof OutOfMemoryError) {
                return (OutOfMemoryError) current;
            }
            Throwable next = current.getCause();
            if (next == current) {
                break;
            }
            current = next;
        }
        return null;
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
