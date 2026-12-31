package regression;

import checker.CheckerCatalog;
import checker.result.CheckerResult;
import checker.result.CheckerRunner;
import checker.result.IsolatedCheckerRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import config.Config;
import history.History;
import history.RangeHistory;
import history.PredicateHistory;
import history.TimelineHistory;
import history.DutyHistory;
import history.AuctionHistory;
import history.BalanceHistory;
import history.ScanHistory;
import history.StockLevelHistory;
import lombok.extern.slf4j.Slf4j;
import org.yaml.snakeyaml.Yaml;
import util.HistoryFingerprint;
import util.HistoryLoaderFactory;
import util.RuntimePaths;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Runs the regression suite declared under {@code benchmarks/regression/}. Each case is a
 * directory with a {@code case.yaml} and its history; every declared check is executed
 * against the current implementation and compared with the expected verdict.
 *
 * <p>Checks whose runtime requirements are missing are reported as {@code skipped}, never as
 * a failure, so a partial environment still produces a usable result.</p>
 */
@Slf4j
public final class RegressionSuite {

    private static final Map<String, Boolean> REQUIREMENTS = new ConcurrentHashMap<>();
    private static final ObjectMapper CASE_JSON = new ObjectMapper();
    private static final String REQUIREMENTS_ENV = "ISOVISTA_REGRESSION_REQUIREMENTS";
    private static final java.util.regex.Pattern SAFE_REQUIREMENT_KEY = java.util.regex.Pattern.compile("[A-Za-z0-9_.-]+");
    private static final Map<String, Boolean> ENV_REQUIREMENTS = parseRequirementEnv(System.getenv(REQUIREMENTS_ENV));
    private static final String QUIET_LOGBACK_XML = "<configuration><appender name=\"CONSOLE\" class=\"ch.qos.logback.core.ConsoleAppender\"><encoder><pattern>%m%n</pattern></encoder></appender><root level=\"WARN\"><appender-ref ref=\"CONSOLE\"/></root></configuration>";

    private RegressionSuite() {
    }

    public static void main(String[] args) {
        Path root = Paths.get("benchmarks", "regression");
        boolean probe = false;
        boolean strict = false;
        String only = null;
        int jobs = defaultJobs();
        for (int i = 0; i < args.length; i++) {
            String argument = args[i];
            if ("--strict".equals(argument)) {
                strict = true;
            } else if ("--probe".equals(argument)) {
                probe = true;
            } else if ("--only".equals(argument) && i + 1 < args.length) {
                only = args[++i];
            } else if ("--jobs".equals(argument)) {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("--jobs requires a positive integer argument");
                }
                jobs = Integer.parseInt(args[++i]);
            } else {
                root = Paths.get(argument);
            }
        }
        List<CaseResult> results = run(root, probe, only, jobs);
        System.out.print(render(results));
        long bad = results.stream().filter(result -> !CaseResult.OK.equals(result.getOutcome())
                && !CaseResult.SKIPPED.equals(result.getOutcome())).count();
        if (bad > 0 || strict && (results.isEmpty() || results.stream().anyMatch(r -> !r.isConclusive()))) {
            System.exit(1);
        }
    }

    public static List<CaseResult> run(Path root) {
        return run(root, false, null);
    }

    public static List<CaseResult> run(Path root, boolean probe) {
        return run(root, probe, null);
    }

    public static List<CaseResult> run(Path root, boolean probe, String only) {
        return run(root, probe, only, defaultJobs());
    }

    /**
     * Runs all selected checks with bounded concurrency. Every check still runs in its own
     * dedicated JVM, so a native crash or hang stays isolated from the suite and other checks.
     */
    public static List<CaseResult> run(Path root, boolean probe, String only, int jobs) {
        if (jobs < 1) {
            throw new IllegalArgumentException("Regression jobs must be positive: " + jobs);
        }
        List<CheckTask> tasks = new ArrayList<>();
        List<Path> caseDirectories;
        try (var directories = Files.list(root)) {
            caseDirectories = directories.filter(Files::isDirectory).sorted().collect(Collectors.toList());
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read regression suite at " + root, e);
        }
        for (Path caseDirectory : caseDirectories) {
            if (only != null && !caseDirectory.getFileName().toString().contains(only)) {
                continue;
            }
            Path manifest = caseDirectory.resolve("case.yaml");
            if (!Files.isRegularFile(manifest)) {
                continue;
            }
            RegressionCase regressionCase = loadCase(manifest);
            for (int index = 0; index < regressionCase.getChecks().size(); index++) {
                tasks.add(new CheckTask(caseDirectory, regressionCase, index));
            }
        }

        List<CaseResult> results = new ArrayList<>();
        Path snapshotDir = null;
        Map<String, String> caseSnapshots = new HashMap<>();
        String forkRequirements = null;
        String forkLogbackConfig = null;
        try {
            if (!tasks.isEmpty() && javaExecutable() != null
                    && System.getProperty("java.class.path") != null && !System.getProperty("java.class.path").isBlank()) {
                snapshotDir = Files.createTempDirectory("isovista-regression-snapshots-");
                for (CheckTask task : tasks) {
                    String dirName = task.caseDirectory.getFileName().toString();
                    if (!caseSnapshots.containsKey(dirName)) {
                        Path json = snapshotDir.resolve(caseSnapshots.size() + ".json");
                        CASE_JSON.writeValue(json.toFile(), task.regressionCase);
                        caseSnapshots.put(dirName, json.toString());
                    }
                }
                Path logback = snapshotDir.resolve("logback-child.xml");
                Files.writeString(logback, QUIET_LOGBACK_XML, StandardCharsets.UTF_8);
                forkLogbackConfig = logback.toAbsolutePath().toString();
                Set<String> required = new TreeSet<>();
                for (CheckTask task : tasks) {
                    required.addAll(task.regressionCase.getChecks().get(task.index).requiresOrEmpty());
                }
                Map<String, Boolean> availability = new LinkedHashMap<>();
                for (String requirement : required) {
                    availability.put(requirement, available(requirement));
                }
                forkRequirements = encodeRequirements(availability);
            }
            final String envRequirements = forkRequirements;
            final String childLogback = forkLogbackConfig;
            List<CheckTask> orderedTasks = interleaveByGroup(tasks, RegressionSuite::checkerName);
            if (jobs == 1 || tasks.size() <= 1) {
                for (CheckTask task : orderedTasks) {
                    results.add(forkCheck(task.caseDirectory, task.regressionCase, task.index, probe,
                            caseSnapshots.get(task.caseDirectory.getFileName().toString()), envRequirements, childLogback));
                }
            } else {
                ExecutorService pool = Executors.newFixedThreadPool(Math.min(jobs, tasks.size()), runnable -> {
                    Thread thread = new Thread(runnable, "isovista-regression-dispatch");
                    thread.setDaemon(true);
                    return thread;
                });
                List<Future<CaseResult>> futures = new ArrayList<>();
                try {
                    for (CheckTask task : orderedTasks) {
                        String caseSnapshot = caseSnapshots.get(task.caseDirectory.getFileName().toString());
                        futures.add(pool.submit(() ->
                                forkCheck(task.caseDirectory, task.regressionCase, task.index, probe,
                                        caseSnapshot, envRequirements, childLogback)));
                    }
                    for (Future<CaseResult> future : futures) {
                        try {
                            results.add(future.get());
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("Interrupted while waiting for regression checks", e);
                        } catch (ExecutionException e) {
                            Throwable cause = e.getCause() == null ? e : e.getCause();
                            throw new IllegalStateException("Regression check task failed: " + cause, cause);
                        }
                    }
                } finally {
                    for (Future<CaseResult> future : futures) {
                        if (!future.isDone()) {
                            future.cancel(true);
                        }
                    }
                    pool.shutdownNow();
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot prepare regression fork snapshots", e);
        } finally {
            if (snapshotDir != null) {
                deleteTreeQuietly(snapshotDir);
            }
        }
        results.sort(Comparator.comparing(CaseResult::getCaseId)
                .thenComparing(CaseResult::getChecker)
                .thenComparing(CaseResult::getIsolation));
        return results;
    }

    static int defaultJobs() {
        String configured = System.getProperty("isovista.regression.jobs");
        if (configured != null && !configured.isBlank()) {
            try {
                return Math.max(1, Integer.parseInt(configured.trim()));
            } catch (NumberFormatException ignored) {
                // fall back to processor-based default
            }
        }
        return Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
    }

    private static final class CheckTask {
        private final Path caseDirectory;
        private final RegressionCase regressionCase;
        private final int index;

        private CheckTask(Path caseDirectory, RegressionCase regressionCase, int index) {
            this.caseDirectory = caseDirectory;
            this.regressionCase = regressionCase;
            this.index = index;
        }
    }

    static RegressionCase loadCaseJson(Path jsonFile) {
        try {
            return CASE_JSON.readValue(jsonFile.toFile(), RegressionCase.class);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read regression case snapshot " + jsonFile, e);
        }
    }

    static String encodeRequirements(Map<String, Boolean> availability) {
        StringBuilder encoded = new StringBuilder();
        for (Map.Entry<String, Boolean> entry : availability.entrySet()) {
            String key = entry.getKey();
            if (key == null || !SAFE_REQUIREMENT_KEY.matcher(key).matches() || entry.getValue() == null) {
                return null;
            }
            if (encoded.length() > 0) encoded.append(';');
            encoded.append(key).append(entry.getValue() ? "=1" : "=0");
        }
        return encoded.toString();
    }

    static Map<String, Boolean> parseRequirementEnv(String encoded) {
        if (encoded == null || encoded.isBlank()) return Map.of();
        Map<String, Boolean> parsed = new LinkedHashMap<>();
        for (String entry : encoded.split(";")) {
            int eq = entry.indexOf('=');
            if (eq <= 0 || eq == entry.length() - 1) continue;
            String key = entry.substring(0, eq);
            String value = entry.substring(eq + 1);
            if (SAFE_REQUIREMENT_KEY.matcher(key).matches() && ("0".equals(value) || "1".equals(value))) {
                parsed.put(key, "1".equals(value));
            }
        }
        return Map.copyOf(parsed);
    }

    public static RegressionCase loadCase(Path manifest) {
        try (InputStream in = Files.newInputStream(manifest)) {
            Map<String, Object> raw = new Yaml().load(in);
            RegressionCase regressionCase = new RegressionCase();
            regressionCase.setId(String.valueOf(raw.get("id")));
            regressionCase.setKind(String.valueOf(raw.get("kind")));
            regressionCase.setModel(String.valueOf(raw.get("model")));
            regressionCase.setHistory(String.valueOf(raw.get("history")));
            regressionCase.setNotes(raw.get("notes") == null ? null : String.valueOf(raw.get("notes")));
            Object anomalies = raw.get("anomalies");
            if (anomalies instanceof List) {
                regressionCase.setAnomalies(((List<?>) anomalies).stream().map(String::valueOf).collect(Collectors.toList()));
            }
            Object assumptions = raw.get("assumptions");
            if (assumptions instanceof List) {
                regressionCase.setAssumptions(((List<?>) assumptions).stream().map(String::valueOf).collect(Collectors.toList()));
            }
            Object source = raw.get("source");
            if (source instanceof Map) {
                Map<String, Object> sourceMap = new HashMap<>();
                ((Map<?, ?>) source).forEach((key, value) -> sourceMap.put(String.valueOf(key), value));
                regressionCase.setSource(sourceMap);
            }
            Object checks = raw.get("checks");
            if (!(checks instanceof List)) {
                throw new IllegalStateException("Regression case " + manifest + " declares no checks");
            }
            for (Object entry : (List<?>) checks) {
                Map<?, ?> checkMap = (Map<?, ?>) entry;
                RegressionCheck check = new RegressionCheck();
                check.setChecker(String.valueOf(checkMap.get("checker")));
                check.setIsolation(String.valueOf(checkMap.get("isolation")));
                check.setVerdict(checkMap.get("verdict") == null ? null : String.valueOf(checkMap.get("verdict")));
                Object requires = checkMap.get("requires");
                if (requires instanceof List) {
                    check.setRequires(((List<?>) requires).stream().map(String::valueOf).collect(Collectors.toList()));
                }
                Object timeout = checkMap.get("timeout_ms");
                check.setTimeoutMs(timeout == null ? 0L : Long.parseLong(String.valueOf(timeout)));
                regressionCase.getChecks().add(check);
            }
            return regressionCase;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read regression case " + manifest, e);
        }
    }

    private static final long DEFAULT_TIMEOUT_MS = 300_000;
    private static final long STARTUP_GRACE_MS = 15_000;

    /**
     * Runs one check in a forked JVM. The native solvers used by the SMT checkers keep
     * process wide state and are not safe to run twice in one JVM, and a native crash would
     * otherwise kill the whole suite. A check that cannot be forked falls back to the
     * current JVM (serialized so parallel tasks never execute checkers in-process concurrently).
     */
    static String effectivePythonHashSeed(Map<String, String> environment) {
        String value = environment.get("PYTHONHASHSEED");
        return value == null || value.isBlank() ? "1" : value;
    }

    /** Round-robin across groups so slow external-tool checks do not pile up in one alphabetical tail. */
    static <T> List<T> interleaveByGroup(List<T> items, Function<T, String> groupKey) {
        TreeMap<String, ArrayDeque<T>> groups = new TreeMap<>();
        for (T item : items) {
            String key = groupKey.apply(item);
            groups.computeIfAbsent(key == null ? "" : key, k -> new ArrayDeque<>()).addLast(item);
        }
        List<T> ordered = new ArrayList<>(items.size());
        while (!groups.isEmpty()) {
            Iterator<Map.Entry<String, ArrayDeque<T>>> iterator = groups.entrySet().iterator();
            while (iterator.hasNext()) {
                ArrayDeque<T> queue = iterator.next().getValue();
                ordered.add(queue.pollFirst());
                if (queue.isEmpty()) {
                    iterator.remove();
                }
            }
        }
        return ordered;
    }

    private static String checkerName(CheckTask task) {
        String checker = task.regressionCase.getChecks().get(task.index).getChecker();
        return checker == null ? "" : checker;
    }

    private static CaseResult forkCheck(Path caseDirectory, RegressionCase regressionCase, int index, boolean probe,
                                        String caseSnapshot, String encodedRequirements, String logbackConfigPath) {
        RegressionCheck check = regressionCase.getChecks().get(index);
        CaseResult result = new CaseResult();
        result.setCaseId(regressionCase.getId());
        result.setChecker(check.getChecker());
        result.setIsolation(check.getIsolation());
        result.setExpected(probe ? "-" : check.getVerdict());
        long timeoutMs = check.getTimeoutMs() > 0 ? check.getTimeoutMs() : DEFAULT_TIMEOUT_MS;

        String javaExecutable = javaExecutable();
        String rawClasspath = System.getProperty("java.class.path");
        if (javaExecutable == null || rawClasspath == null || rawClasspath.isBlank()) {
            synchronized (RegressionSuite.class) {
                return executeCheck(caseDirectory, regressionCase, check, probe);
            }
        }
        String classpath = absoluteClasspath(rawClasspath);

        Path output = null;
        Path errors = null;
        Path workDir = null;
        Process process = null;
        try {
            output = Files.createTempFile("isovista-regression-", ".out");
            errors = Files.createTempFile("isovista-regression-", ".err");
            workDir = Files.createTempDirectory("isovista-regression-cwd-");
            List<String> command = new ArrayList<>();
            command.add(javaExecutable);
            command.add(IsolatedCheckerRunner.ENABLE_NATIVE_ACCESS_ARG);
            command.add("-D" + IsolatedCheckerRunner.DEDICATED_JVM_PROPERTY + "=true");
            if (logbackConfigPath != null) command.add("-Dlogback.configurationFile=" + logbackConfigPath);
            command.add("-cp");
            command.add(classpath);
            command.add(CheckExecutor.class.getName());
            command.add(caseDirectory.toAbsolutePath().toString());
            command.add(String.valueOf(index));
            command.add(probe ? "--probe" : "--run");
            if (caseSnapshot != null) command.add(caseSnapshot);
            ProcessBuilder builder = new ProcessBuilder(command)
                    .directory(workDir.toFile())
                    .redirectOutput(output.toFile())
                    .redirectError(errors.toFile());
            // Each check runs in its own scratch cwd; keep third_party/ lookups anchored at the caller's root.
            String rootEnv = builder.environment().get("ISOVISTA_ROOT");
            if (rootEnv == null || rootEnv.isBlank()) {
                builder.environment().put("ISOVISTA_ROOT", Paths.get("").toAbsolutePath().normalize().toString());
            }
            if (encodedRequirements != null) {
                builder.environment().put(REQUIREMENTS_ENV, encodedRequirements);
            }
            builder.environment().put("PYTHONHASHSEED", effectivePythonHashSeed(System.getenv()));
            process = builder.start();
            long startedAt = System.nanoTime();
            boolean finished = process.waitFor(timeoutMs + STARTUP_GRACE_MS, TimeUnit.MILLISECONDS);
            result.setDurationMs((System.nanoTime() - startedAt) / 1_000_000L);
            if (!finished) {
                destroyForkedProcess(process);
                result.setActual("timeout");
                result.setOutcome(CaseResult.ERROR);
                result.setDetail("checker process did not finish within " + timeoutMs + " ms");
                return result;
            }
            CaseResult parsed = parseResult(output);
            if (parsed != null) {
                parsed.setDurationMs(result.getDurationMs());
                return parsed;
            }
            result.setActual("error");
            result.setOutcome(CaseResult.ERROR);
            result.setDetail("checker process exited with code " + process.exitValue()
                    + tailOf(errors));
            return result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for regression check " + result.getCaseId(), e);
        } catch (IOException e) {
            log.warn("Cannot fork a regression check, running it in process: {}", e.toString());
            synchronized (RegressionSuite.class) {
                return executeCheck(caseDirectory, regressionCase, check, probe);
            }
        } finally {
            if (process != null && process.isAlive()) {
                destroyForkedProcess(process);
            }
            deleteQuietly(output);
            deleteQuietly(errors);
            deleteTreeQuietly(workDir);
        }
    }

    static String absoluteClasspath(String classpath) {
        Path originalCwd = Paths.get("").toAbsolutePath().normalize();
        String[] entries = classpath.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator), -1);
        StringBuilder joined = new StringBuilder();
        for (String entry : entries) {
            if (joined.length() > 0) {
                joined.append(java.io.File.pathSeparator);
            }
            Path path = entry.isEmpty() ? originalCwd : Paths.get(entry);
            if (!path.isAbsolute()) {
                path = originalCwd.resolve(path);
            }
            joined.append(path.normalize());
        }
        return joined.toString();
    }

    private static void deleteTreeQuietly(Path directory) {
        if (directory == null) {
            return;
        }
        try (var paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // best-effort cleanup of per-check scratch directory
                }
            });
        } catch (IOException ignored) {
            // best-effort cleanup of per-check scratch directory
        }
    }

    private static void destroyForkedProcess(Process process) {
        util.RuntimeInfoRecorder.destroyProcessTree(process.toHandle());
        try {
            process.waitFor(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static CaseResult parseResult(Path output) throws IOException {
        if (!Files.isRegularFile(output)) {
            return null;
        }
        String content = Files.readString(output);
        int marker = content.lastIndexOf(CheckExecutor.RESULT_PREFIX);
        if (marker < 0) {
            return null;
        }
        String json = content.substring(marker + CheckExecutor.RESULT_PREFIX.length()).trim();
        int endOfLine = json.indexOf('\n');
        if (endOfLine >= 0) {
            json = json.substring(0, endOfLine);
        }
        return new com.fasterxml.jackson.databind.ObjectMapper().readValue(json, CaseResult.class);
    }

    private static String tailOf(Path errors) throws IOException {
        if (errors == null || !Files.isRegularFile(errors)) {
            return "";
        }
        List<String> lines = Files.readAllLines(errors);
        if (lines.isEmpty()) {
            return "";
        }
        return " | " + String.join(" / ", lines.subList(Math.max(0, lines.size() - 3), lines.size()));
    }

    private static void deleteQuietly(Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // temporary output of a forked check
        }
    }

    private static String javaExecutable() {
        String javaHome = System.getProperty("java.home");
        if (javaHome == null || javaHome.isBlank()) {
            return null;
        }
        String executable = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")
                ? "java.exe" : "java";
        return Paths.get(javaHome, "bin", executable).toString();
    }

    static CaseResult executeCheck(Path caseDirectory, RegressionCase regressionCase, RegressionCheck check,
                                   boolean probe) {
        Path historyPath = caseDirectory.resolve(regressionCase.getHistory());
        CaseResult result = new CaseResult();
        result.setCaseId(regressionCase.getId());
        result.setChecker(check.getChecker());
        result.setIsolation(check.getIsolation());
        result.setExpected(probe ? "-" : check.getVerdict());

        if (!Files.isRegularFile(historyPath)) {
            result.setActual("error");
            result.setOutcome(CaseResult.ERROR);
            result.setDetail("missing history " + historyPath);
            return result;
        }
        String historyType = historyPath.toString().toLowerCase(Locale.ROOT).endsWith(".edn") ? "elle" : Config.DEFAULT_HISTORY_TYPE;
        History history = null;
        PredicateHistory<?> predicate = null;
        try {
            if ("sql-range-insert".equals(regressionCase.getModel())) {
                historyType = RangeHistory.TYPE;
                predicate = RangeHistory.load(historyPath);
            } else if (DutyHistory.TYPE.equals(regressionCase.getModel())) {
                historyType = DutyHistory.TYPE;
                predicate = DutyHistory.load(historyPath);
            } else if ("twitter-timeline".equals(regressionCase.getModel())) {
                historyType = TimelineHistory.TYPE;
                predicate = TimelineHistory.load(historyPath);
            } else if ("rubis-bid".equals(regressionCase.getModel())) {
                historyType = AuctionHistory.TYPE;
                predicate = AuctionHistory.load(historyPath);
            } else if ("smallbank-balance".equals(regressionCase.getModel())) {
                historyType = BalanceHistory.TYPE;
                predicate = BalanceHistory.load(historyPath);
            } else if ("ycsb-scan".equals(regressionCase.getModel())) {
                historyType = ScanHistory.TYPE;
                predicate = ScanHistory.load(historyPath);
            } else if ("tpcc-stock-level".equals(regressionCase.getModel())) {
                historyType = StockLevelHistory.TYPE;
                predicate = StockLevelHistory.load(historyPath);
            } else {
                history = HistoryLoaderFactory.getHistoryLoader(historyType).loadHistory(historyPath.toString());
            }
        } catch (IOException | RuntimeException e) {
            result.setActual("error");
            result.setOutcome(CaseResult.ERROR);
            result.setDetail("cannot load history: " + e.getMessage());
            return result;
        }
        String historySha256 = predicate != null || "elle".equals(historyType) ? HistoryFingerprint.sha256(historyPath)
                : HistoryFingerprint.ofHistory(history, historyType);
        result.setHistorySha256(historySha256);

        List<String> missing = check.requiresOrEmpty().stream()
                .filter(requirement -> !available(requirement)).collect(Collectors.toList());
        if (!missing.isEmpty()) {
            result.setActual("-");
            result.setOutcome(CaseResult.SKIPPED);
            result.setDetail("requires " + String.join(", ", missing) + " (unavailable)");
            return result;
        }

        var resolved = CheckerCatalog.require(check.getIsolation());
        if (!resolved.getChecker().equalsIgnoreCase(check.getChecker())) {
            result.setActual("-");
            result.setOutcome(CaseResult.ERROR);
            result.setDetail("isolation " + check.getIsolation() + " resolves to checker " + resolved.getChecker()
                    + ", not " + check.getChecker());
            return result;
        }
        var checkerClass = CheckerCatalog.implementation(check.getIsolation());

        Properties config = new Properties();
        config.setProperty(Config.HISTORY_TYPE, historyType);
        config.setProperty(Config.HISTORY_PATH, historyPath.toString());
        config.setProperty(Config.WORKLOAD_SKIP_GENERATION, "true");
        config.setProperty(Config.CHECKER_ISOLATION, resolved.getIsolation().toString());

        CheckerResult checkerResult;
        try {
            if (predicate != null) {
                var checker = checkerClass.getConstructor(Properties.class).newInstance(config);
                checkerResult = CheckerRunner.runPredicate(checker, resolved.getIsolation(), check.getIsolation(),
                        config, predicate, historySha256, check.getTimeoutMs(), null);
            } else {
                checkerResult = CheckerRunner.run(checkerClass, resolved.getIsolation(), check.getIsolation(),
                        config, history, historyType, historySha256, check.getTimeoutMs());
            }
        } catch (ReflectiveOperationException e) {
            result.setActual("error");
            result.setOutcome(CaseResult.ERROR);
            result.setDetail("Cannot create checker: " + e.getMessage());
            return result;
        }
        result.setVerificationMs(checkerResult.getDurationMs());
        result.setDurationMs(checkerResult.getDurationMs());
        result.setActual(checkerResult.getStatus().value());
        result.setDetail(checkerResult.getError() != null ? checkerResult.getError() : checkerResult.getSkippedReason());

        if (!checkerResult.getStatus().isVerdict()) {
            result.setOutcome(CaseResult.ERROR);
            return result;
        }
        if (probe) {
            result.setOutcome(CaseResult.OK);
            return result;
        }
        result.setOutcome(check.getVerdict().equalsIgnoreCase(result.getActual()) ? CaseResult.OK : CaseResult.MISMATCH);
        return result;
    }

    public static String render(List<CaseResult> results) {
        StringBuilder builder = new StringBuilder();
        builder.append(String.format("%-26s %-32s %-8s %-8s %-9s %8s %10s%n",
                "case", "checker", "expect", "actual", "outcome", "total_ms", "verify_ms"));
        for (CaseResult result : results) {
            builder.append(String.format("%-26s %-32s %-8s %-8s %-9s %8d %10s",
                    result.getCaseId(), result.getChecker() + "-" + result.getIsolation(),
                    result.getExpected(), result.getActual(), result.getOutcome(), result.getDurationMs(),
                    result.getVerificationMs() == null ? "-" : result.getVerificationMs()));
            if (result.getDetail() != null && !CaseResult.OK.equals(result.getOutcome())) {
                builder.append("  ").append(result.getDetail());
            }
            builder.append('\n');
        }
        long ok = results.stream().filter(result -> CaseResult.OK.equals(result.getOutcome())).count();
        long skipped = results.stream().filter(result -> CaseResult.SKIPPED.equals(result.getOutcome())).count();
        long mismatch = results.stream().filter(result -> CaseResult.MISMATCH.equals(result.getOutcome())).count();
        long error = results.stream().filter(result -> CaseResult.ERROR.equals(result.getOutcome())).count();
        builder.append(String.format("total=%d ok=%d skipped=%d mismatch=%d error=%d%n",
                results.size(), ok, skipped, mismatch, error));
        return builder.toString();
    }

    /**
     * Runtime requirement of a check. Unknown requirements are treated as unavailable, so a
     * typo cannot silently turn a required dependency into a passing check.
     */
    static boolean available(String requirement) {
        Boolean preResolved = ENV_REQUIREMENTS.get(requirement);
        if (preResolved != null) return preResolved;
        return REQUIREMENTS.computeIfAbsent(requirement, RegressionSuite::checkRequirement);
    }

    private static boolean checkRequirement(String requirement) {
        switch (requirement) {
            case "native-monosat":
                try {
                    System.loadLibrary("monosat");
                    return true;
                } catch (UnsatisfiedLinkError | RuntimeException e) {
                    log.info("Requirement {} unavailable: {}", requirement, e.toString());
                    return false;
                }
            case "python3":
                return commandSucceeds("python3", "--version");
            case "viper":
                return commandSucceeds("python3", "-c", "import networkx, numpy, yaml");
            case "elle-cli":
                return Files.isRegularFile(RuntimePaths.resolve("third_party/elle-cli-0.1.7-standalone.jar"));
            default:
                log.warn("Unknown regression requirement {}", requirement);
                return false;
        }
    }

    private static boolean commandSucceeds(String... command) {
        try {
            Process process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .start();
            boolean finished = process.waitFor(15, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                log.info("Requirement probe timed out (15s): {}", String.join(" ", command));
                return false;
            }
            boolean ok = process.exitValue() == 0;
            if (!ok) {
                log.info("Requirement probe {} exited with {}", String.join(" ", command), process.exitValue());
            }
            return ok;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
    }
}
