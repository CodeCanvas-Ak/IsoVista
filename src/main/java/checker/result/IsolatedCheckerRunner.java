package checker.result;

import checker.Checker;
import checker.CheckerBinding;
import checker.CheckerCatalog;
import checker.CheckerModule;
import checker.CheckerRuntime;
import checker.HistoryAdapter;
import checker.IsolationLevel;
import checker.ProcessIsolationPolicy;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import config.Config;
import history.History;
import history.PredicateHistory;
import history.serializer.ElleMemoryTransport;
import history.serializer.HistorySerializer;
import lombok.extern.slf4j.Slf4j;
import util.HistoryLoaderFactory;
import util.HistorySerializerFactory;
import util.RuntimeInfoRecorder;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Runs checkers that opt into process isolation in a dedicated worker JVM so an
 * uninterruptible native solve or hung external tool can be hard-killed together with
 * its process tree without touching the caller JVM. Runtime kind (jvm/native/external)
 * and process isolation policy (never/on_timeout/always) are independent.
 *
 * Cross-JVM contract:
 * <ul>
 *   <li>text: canonical TextHistorySerializer input (or verbatim source file bytes when supplied).</li>
 *   <li>elle: verbatim source snapshot bytes when supplied (reloaded by ElleHistoryLoader);
 *       otherwise lossless internal ElleMemoryTransport (isovista-elle-memory/v1) preserving
 *       session/transaction ids, success flags, full list values and abortedWrites.</li>
 *   <li>predicate: PredicateHistory.JSON serialization reloaded via PredicateHistory.load(type.id, path),
 *       keeping type.id, assumption, limitation and projection archive side files (*_versions.txt).</li>
 *   <li>catalog binding: worker constructs the checker via module factory (no reflection), loads input
 *       via adapter workerLoader or standard history/predicate loaders, and runs the shared in-process core.</li>
 * </ul>
 */
@Slf4j
public final class IsolatedCheckerRunner {

    /** Set on worker/check-executor JVMs that are already dedicated isolated processes. */
    public static final String DEDICATED_JVM_PROPERTY = "isovista.checker.dedicatedJvm";

    /** Explicit JDK 25 native access opt-in for classpath JVMs that may load JNI/JNA libraries. */
    public static final String ENABLE_NATIVE_ACCESS_ARG = "--enable-native-access=ALL-UNNAMED";

    /** Default worker process budget when policy is ALWAYS and caller set no positive timeout. */
    public static final long DEFAULT_WORKER_TIMEOUT_MS = 300_000L;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COUNTEREXAMPLE_DIR = "counterexample";
    private static final String ARCHIVE_DIR = "archive";
    private static final String RESULT_FILE = "result.json";
    private static final String META_FILE = "meta.properties";
    private static final String CONFIG_FILE = "config.properties";
    private static final long KILL_CONFIRM_TIMEOUT_MS = 5000L;

    /** All live worker temp directories; removed on close and cleaned on normal JVM shutdown. */
    private static final Set<Path> LIVE_WORK_DIRS = ConcurrentHashMap.newKeySet();

    static {
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                for (Path dir : LIVE_WORK_DIRS) {
                    deleteQuietly(dir);
                }
            }, "isolated-checker-cleanup"));
        } catch (IllegalStateException ignored) {
            // JVM already shutting down
        }
    }

    private IsolatedCheckerRunner() {
    }

    /** True for checkers whose module runtime is native (JNI/JNA in-process libraries). */
    public static boolean isJniChecker(Checker<?, ?> checker) {
        return checker != null && isJniCheckerClass(checker.getClass());
    }

    public static boolean isJniCheckerClass(Class<?> type) {
        CheckerModule module = CheckerCatalog.findModuleForClass(type);
        return module != null
                && CheckerCatalog.runtimeForModuleName(module.getName()) == CheckerRuntime.NATIVE;
    }

    /** Isolate a checker when its module policy isolates this format with the given timeout budget. */
    public static boolean shouldIsolate(Checker<?, ?> checker, String historyType, long timeoutMs) {
        if (timeoutMs <= 0 || Boolean.getBoolean(DEDICATED_JVM_PROPERTY)
                || checker == null || historyType == null || historyType.isBlank()) {
            return false;
        }
        try {
            CheckerModule module = CheckerCatalog.findModuleForClass(checker.getClass());
            if (module == null) {
                return false;
            }
            String normalized = historyType.trim().toLowerCase(Locale.ROOT);
            if (!module.getFormats().containsKey(normalized)) {
                return false;
            }
            ProcessIsolationPolicy policy = CheckerCatalog.policyForModuleName(module.getName());
            return policy != null && policy.shouldIsolate(timeoutMs, false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    public static IsolatedRun runIsolated(Checker checker, IsolationLevel isolation,
                                          String isolationConfig, Properties config, History history,
                                          String historyType, String historySha256, long timeoutMs) {
        return runIsolated(checker, isolation, isolationConfig, config, history, historyType,
                historySha256, timeoutMs, null);
    }

    /** Non-predicate isolated run; historySource (if non-null) supplies verbatim source file bytes. */
    public static IsolatedRun runIsolated(Checker checker, IsolationLevel isolation,
                                          String isolationConfig, Properties config, History history,
                                          String historyType, String historySha256, long timeoutMs,
                                          Path historySource) {
        String format = safeCounterexampleFormat(checker);
        Class<? extends Checker> checkerClass = checker.getClass().asSubclass(Checker.class);
        return runIsolatedCore(checkerClass, checker, isolation, isolationConfig, config, history, null,
                historyType, historySha256, timeoutMs, format, historySource, null, null, null);
    }

    public static IsolatedRun runIsolated(Class<? extends Checker> checkerClass, IsolationLevel isolation,
                                          String isolationConfig, Properties config, History history,
                                          String historyType, String historySha256, long timeoutMs) {
        return runIsolatedCore(checkerClass, null, isolation, isolationConfig, config, history, null,
                historyType, historySha256, timeoutMs, "dot", null, null, null, null);
    }

    /** Predicate isolated run preserving type.id, assumption, limitation and archive side files. */
    public static IsolatedRun runIsolatedPredicate(Checker checker, IsolationLevel isolation,
                                                   String selection, PredicateHistory<?> history,
                                                   String historyType, String historySha256,
                                                   long timeoutMs, Path archive) {
        return runIsolatedPredicate(checker, isolation, selection, null, history, historyType,
                historySha256, timeoutMs, archive);
    }

    public static IsolatedRun runIsolatedPredicate(Checker checker, IsolationLevel isolation,
                                                   String selection, Properties config,
                                                   PredicateHistory<?> history,
                                                   String historyType, String historySha256,
                                                   long timeoutMs, Path archive) {
        Class<? extends Checker> checkerClass = checker.getClass().asSubclass(Checker.class);
        String format = safeCounterexampleFormat(checker);
        return runIsolatedCore(checkerClass, checker, isolation, selection, config, null, history,
                historyType, historySha256, timeoutMs, format, null, archive, null, null);
    }

    /** Catalog-driven isolated run: worker uses module factory and adapter, never checker_class reflection. */
    static IsolatedRun runBindingIsolated(CheckerCatalog.Entry entry, CheckerBinding binding,
                                          IsolationLevel isolation, String selectionKey, Properties config,
                                          Object input, String historyType, String historySha256,
                                          long timeoutMs, Path historySource, Path archive) {
        History history = input instanceof History<?, ?> ? (History<?, ?>) input : null;
        PredicateHistory<?> predicate = input instanceof PredicateHistory<?>
                ? (PredicateHistory<?>) input : null;
        String timeoutFormat = entry.getCounterexamples().contains("dot")
                ? "dot" : entry.getCounterexamples().get(0);
        return runIsolatedCore(binding.getModule().getCheckerClass(), null, isolation, selectionKey, config,
                history, predicate, historyType, historySha256, timeoutMs, timeoutFormat, historySource,
                archive, entry.getConfig(), entry.getChecker());
    }

    private static IsolatedRun runIsolatedCore(Class<? extends Checker> checkerClass, Checker<?, ?> checkerInstance,
                                               IsolationLevel isolation,
                                               String isolationConfig, Properties config, History history,
                                               PredicateHistory<?> predicate, String historyType,
                                               String historySha256, long timeoutMs,
                                               String timeoutCounterexampleFormat, Path historySource,
                                               Path archive, String catalogSelectionKey,
                                               String catalogCheckerLabel) {
        long startedAt = System.nanoTime();
        Path workDir;
        try {
            workDir = Files.createTempDirectory("isovista-checker-jvm-");
            LIVE_WORK_DIRS.add(workDir);
        } catch (IOException e) {
            CheckerResult failed = baseResult(checkerClass, catalogCheckerLabel, isolation, isolationConfig,
                    historySha256, timeoutCounterexampleFormat, startedAt);
            failed.setStatus(CheckerStatus.ERROR);
            failed.setError("cannot create isolated worker directory: " + e);
            return new IsolatedRun(failed, null);
        }

        Path workDirForCleanup = workDir;
        try {
            Path tmpDir = Files.createDirectories(workDir.resolve("tmp"));
            Path resultDir = Files.createDirectories(workDir.resolve("result"));
            Path ceDir = Files.createDirectories(resultDir.resolve(COUNTEREXAMPLE_DIR));
            Path workerArchiveDir = Files.createDirectories(resultDir.resolve(ARCHIVE_DIR));

            boolean predicateMode = predicate != null;
            boolean sourceSnapshot = historySource != null && Files.isRegularFile(historySource);
            boolean elleMemoryTransport = !predicateMode && "elle".equalsIgnoreCase(historyType) && !sourceSnapshot;
            String inputFileName = predicateMode ? "history_input.json"
                    : (elleMemoryTransport ? "history_input.elle.json"
                        : ("elle".equalsIgnoreCase(historyType) ? "history_input.edn" : "history_input.txt"));
            Path workerInputFile = workDir.resolve(inputFileName);
            Properties workerConfig = IsolatedCheckerConfig.forWorker(config,
                    IsolatedCheckerConfig.instanceProperties(checkerInstance), isolation, historyType,
                    workerInputFile.toAbsolutePath().toString());
            try (OutputStream out = Files.newOutputStream(workDir.resolve(CONFIG_FILE))) {
                workerConfig.store(out, "isolated checker config");
            }

            Properties meta = new Properties();
            if (predicateMode) {
                PredicateHistory.JSON.writeValue(workerInputFile.toFile(), predicate);
                meta.setProperty("input_file", inputFileName);
                meta.setProperty("is_predicate", "true");
            } else {
                if (sourceSnapshot) {
                    Files.copy(historySource, workerInputFile, StandardCopyOption.REPLACE_EXISTING);
                } else if (elleMemoryTransport) {
                    ElleMemoryTransport.write(history, workerInputFile);
                } else if (history != null) {
                    HistorySerializer serializer = HistorySerializerFactory.getHistorySerializer("text");
                    serializer.serializeHistory(history, workerInputFile.toString());
                } else if (catalogSelectionKey == null) {
                    throw new IllegalArgumentException("Missing register history for non-predicate isolated run");
                } else {
                    // Custom catalog DTO payload: rehydrated inside worker by adapter.getWorkerLoader().
                    Files.writeString(workerInputFile, "catalog-payload\n", StandardCharsets.UTF_8);
                }
                meta.setProperty("input_file", inputFileName);
                meta.setProperty("is_predicate", "false");
                if (elleMemoryTransport) {
                    meta.setProperty("input_encoding", ElleMemoryTransport.FORMAT);
                }
            }

            meta.setProperty("checker_class", checkerClass.getName());
            meta.setProperty("isolation", isolation == null ? "" : isolation.name());
            meta.setProperty("isolation_config", isolationConfig == null ? "" : isolationConfig);
            meta.setProperty("history_type", historyType);
            meta.setProperty("history_sha256", historySha256 == null ? "" : historySha256);
            if (catalogSelectionKey != null) {
                meta.setProperty("binding_mode", "catalog");
                meta.setProperty("selection_key", catalogSelectionKey);
            }
            try (OutputStream out = Files.newOutputStream(workDir.resolve(META_FILE))) {
                meta.store(out, "isolated checker meta");
            }

            String libraryPath = System.getProperty("java.library.path");
            List<String> command = workerJavaCommand(workDir, tmpDir, libraryPath, effectiveClasspath());

            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            builder.redirectOutput(workDir.resolve("worker.log").toFile());
            Process process = builder.start();

            boolean finished = process.waitFor(Math.max(1L, timeoutMs), TimeUnit.MILLISECONDS);
            if (!finished) {
                RuntimeInfoRecorder.destroyProcessTree(process.toHandle());
                boolean exited = process.waitFor(KILL_CONFIRM_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                if (!exited) {
                    process.destroyForcibly();
                    process.waitFor(KILL_CONFIRM_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                }
                // Projection side files are written before solving; keep them like in-process runs do.
                syncArchiveBestEffort(workerArchiveDir, archive);
                CheckerResult timeout = baseResult(checkerClass, catalogCheckerLabel, isolation, isolationConfig,
                        historySha256, timeoutCounterexampleFormat, startedAt);
                timeout.setStatus(CheckerStatus.TIMEOUT);
                timeout.setError("verification exceeded " + timeoutMs + " ms");
                deleteQuietly(workDirForCleanup);
                return new IsolatedRun(timeout, null);
            }

            Path resultFile = resultDir.resolve(RESULT_FILE);
            if (process.exitValue() == 0 && Files.isRegularFile(resultFile)) {
                try {
                    Map<String, Object> map = JSON.readValue(resultFile.toFile(),
                            new TypeReference<Map<String, Object>>() {});
                    CheckerResult restored = fromMap(map);
                    if (restored.getChecker() == null || restored.getStatus() == null) {
                        throw new IOException("incomplete result.json from isolated worker");
                    }
                    copyArchiveFiles(workerArchiveDir, archive);
                    return new IsolatedRun(restored, workDirForCleanup);
                } catch (Exception e) {
                    log.warn("Cannot restore isolated worker result.json: {}", e.toString());
                }
            }

            String logTail = tailOfLog(workDir.resolve("worker.log"));
            syncArchiveBestEffort(workerArchiveDir, archive);
            CheckerResult failed = baseResult(checkerClass, catalogCheckerLabel, isolation, isolationConfig,
                    historySha256, timeoutCounterexampleFormat, startedAt);
            failed.setStatus(CheckerStatus.ERROR);
            failed.setError("isolated worker JVM exited with code " + process.exitValue()
                    + " without a valid result" + (logTail.isEmpty() ? "" : ": " + logTail));
            deleteQuietly(workDirForCleanup);
            return new IsolatedRun(failed, null);
        } catch (IllegalArgumentException e) {
            deleteQuietly(workDirForCleanup);
            CheckerResult failed = baseResult(checkerClass, catalogCheckerLabel, isolation, isolationConfig,
                    historySha256, timeoutCounterexampleFormat, startedAt);
            failed.setStatus(CheckerStatus.ERROR);
            failed.setError("checker configuration error: " + e.getMessage());
            return new IsolatedRun(failed, null);
        } catch (Exception e) {
            deleteQuietly(workDirForCleanup);
            CheckerResult failed = baseResult(checkerClass, catalogCheckerLabel, isolation, isolationConfig,
                    historySha256, timeoutCounterexampleFormat, startedAt);
            failed.setStatus(CheckerStatus.ERROR);
            failed.setError("isolated worker execution failed: " + unwrap(e));
            return new IsolatedRun(failed, null);
        }
    }

    /** Builds the isolated worker JVM command; never copies parent JVM input arguments wholesale. */
    static List<String> workerJavaCommand(Path workDir, Path tmpDir, String libraryPath, String classpath) {
        List<String> command = new ArrayList<>();
        boolean windows = isWindows();
        command.add(Paths.get(System.getProperty("java.home"), "bin",
                windows ? "java.exe" : "java").toString());
        command.add("-Dfile.encoding=UTF-8");
        command.add("-D" + DEDICATED_JVM_PROPERTY + "=true");
        command.add("-Djava.io.tmpdir=" + tmpDir);
        if (libraryPath != null && !libraryPath.isEmpty()) {
            command.add("-Djava.library.path=" + libraryPath);
        }
        command.add(ENABLE_NATIVE_ACCESS_ARG);
        command.add("-cp");
        command.add(classpath);
        command.add(IsolatedCheckerRunner.class.getName());
        command.add(workDir.toString());
        return command;
    }

    /** Entry point executed inside the dedicated worker JVM. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void main(String[] args) {
        if (args.length < 1) {
            System.err.println("usage: IsolatedCheckerRunner <workDir>");
            System.exit(2);
        }
        Path workDir = Paths.get(args[0]);
        int exitCode = 0;
        try {
            Properties meta = new Properties();
            try (InputStream in = Files.newInputStream(workDir.resolve(META_FILE))) {
                meta.load(in);
            }
            Properties config = new Properties();
            try (InputStream in = Files.newInputStream(workDir.resolve(CONFIG_FILE))) {
                config.load(in);
            }
            String historyType = meta.getProperty("history_type", "text");
            config.setProperty(Config.HISTORY_TYPE, historyType);
            String isolationConfig = emptyToNull(meta.getProperty("isolation_config"));
            String isolationName = emptyToNull(meta.getProperty("isolation"));
            IsolationLevel isolation = isolationName == null ? null : IsolationLevel.valueOf(isolationName);
            String historySha256 = emptyToNull(meta.getProperty("history_sha256"));
            Path inputPath = workDir.resolve(meta.getProperty("input_file", "history_input.txt"));
            config.setProperty(Config.HISTORY_PATH, inputPath.toString());
            Path workerArchive = workDir.resolve("result").resolve(ARCHIVE_DIR);
            Files.createDirectories(workerArchive);
            boolean predicateMode = Boolean.parseBoolean(meta.getProperty("is_predicate", "false"));

            CheckerResult result;
            if ("catalog".equals(meta.getProperty("binding_mode"))) {
                String selectionKey = emptyToNull(meta.getProperty("selection_key"));
                if (selectionKey == null) selectionKey = isolationConfig;
                CheckerBinding binding = CheckerCatalog.findBinding(selectionKey, historyType);
                Checker<?, ?> checker = null;
                if (binding == null) {
                    result = baseResult(null, CheckerCatalog.find(selectionKey) == null
                            ? selectionKey : CheckerCatalog.find(selectionKey).getChecker(),
                            isolation, isolationConfig, historySha256, "none", System.nanoTime());
                    result.setError("No checker binding for selection " + selectionKey + " and format " + historyType);
                } else {
                    try {
                        checker = binding.getModule().getFactory().create(config);
                        if (checker == null) {
                            throw new IllegalStateException("Module factory returned null checker");
                        }
                        Object input = loadWorkerInput(binding.getAdapter(), historyType, inputPath,
                                meta.getProperty("input_encoding"), predicateMode);
                        result = CheckerRunner.runCatalogBindingInProcess(binding, checker, input, isolation,
                                selectionKey, config, historyType, historySha256, inputPath, workerArchive);
                    } catch (RuntimeException | LinkageError e) {
                        result = CheckerRunner.constructionFailure(binding.getModule().getCheckerClass(), isolation,
                                isolationConfig, historySha256, e);
                    }
                    if (result != null && result.getStatus() == CheckerStatus.REJECT && checker != null) {
                        Path ceDir = workDir.resolve("result").resolve(COUNTEREXAMPLE_DIR);
                        Files.createDirectories(ceDir);
                        CheckerRunner.archiveCounterexample(result, checker, ceDir);
                    }
                }
            } else {
                Class<?> rawClass = Class.forName(meta.getProperty("checker_class"));
                Class<? extends Checker> checkerClass = (Class<? extends Checker>) rawClass;
                result = null;
                try {
                    Checker checker = checkerClass.getDeclaredConstructor(Properties.class).newInstance(config);
                    if (predicateMode) {
                        PredicateHistory<?> history = PredicateHistory.load(historyType, inputPath);
                        if (!historyType.equalsIgnoreCase(workload.PredicateType.of(history).id)) {
                            throw new IOException("Loaded predicate type does not match requested type " + historyType);
                        }
                        result = CheckerRunner.runPredicate(checker, isolation, isolationConfig, history,
                                historySha256, 0L, workerArchive);
                    } else {
                        History history = loadWorkerRegisterHistory(historyType, inputPath, meta.getProperty("input_encoding"));
                        result = CheckerRunner.run(checker, isolation, isolationConfig, history,
                                historyType, historySha256, 0L);
                    }
                    if (result.getStatus() == CheckerStatus.REJECT) {
                        Path ceDir = workDir.resolve("result").resolve(COUNTEREXAMPLE_DIR);
                        Files.createDirectories(ceDir);
                        CheckerRunner.archiveCounterexample(result, checker, ceDir);
                    }
                } catch (ReflectiveOperationException | LinkageError e) {
                    result = CheckerRunner.constructionFailure(checkerClass, isolation, isolationConfig,
                            historySha256, e);
                }
            }

            Path resultFile = workDir.resolve("result").resolve(RESULT_FILE);
            Files.createDirectories(resultFile.getParent());
            JSON.writeValue(resultFile.toFile(), result.toMap());
        } catch (Throwable t) {
            t.printStackTrace(System.err);
            exitCode = 2;
        }
        System.out.flush();
        System.err.flush();
        System.exit(exitCode);
    }

    private static Object loadWorkerInput(HistoryAdapter<?, ?> adapter, String historyType, Path inputPath,
                                          String inputEncoding, boolean predicateMode) throws IOException {
        if (adapter.getWorkerLoader() != null) {
            return adapter.getWorkerLoader().apply(inputPath);
        }
        if (predicateMode) {
            PredicateHistory<?> history = PredicateHistory.load(historyType, inputPath);
            if (!historyType.equalsIgnoreCase(workload.PredicateType.of(history).id)) {
                throw new IOException("Loaded predicate type does not match requested type " + historyType);
            }
            return history;
        }
        return loadWorkerRegisterHistory(historyType, inputPath, inputEncoding);
    }

    private static History loadWorkerRegisterHistory(String historyType, Path inputPath, String inputEncoding)
            throws IOException {
        if (ElleMemoryTransport.FORMAT.equals(inputEncoding)) {
            return ElleMemoryTransport.read(inputPath);
        }
        return HistoryLoaderFactory.getHistoryLoader(historyType.toLowerCase(Locale.ROOT))
                .loadHistory(inputPath.toString());
    }

    /** Handle to an isolated run result; close() releases any retained worker temporary directory. */
    public static final class IsolatedRun implements AutoCloseable {
        public final CheckerResult result;
        private final Path workDir;
        private boolean closed;

        private IsolatedRun(CheckerResult result, Path workDir) {
            this.result = result;
            this.workDir = workDir;
        }

        public CheckerResult getResult() {
            return result;
        }

        /**
         * Copies the counterexample archived inside the worker JVM into bugDirectory.
         * Returns the relative file reference, or null when no usable artifact exists.
         */
        public String copyCounterexampleTo(Path bugDirectory) {
            String ref = result.getCounterexampleRef();
            if (ref == null || workDir == null) {
                return null;
            }
            if (ref.contains("/") || ref.contains("\\") || ref.equals("..")) {
                result.setCounterexampleRef(null);
                result.setCounterexampleNote("invalid counterexample reference from isolated worker");
                return null;
            }
            Path source = workDir.resolve("result").resolve(COUNTEREXAMPLE_DIR).resolve(ref);
            try {
                if (!Files.isRegularFile(source) || Files.size(source) == 0L) {
                    result.setCounterexampleRef(null);
                    result.setCounterexampleNote("isolated worker produced no usable counterexample file");
                    return null;
                }
                Files.createDirectories(bugDirectory);
                Files.copy(source, bugDirectory.resolve(ref), StandardCopyOption.REPLACE_EXISTING);
                result.setCounterexampleRef(ref);
                return ref;
            } catch (IOException e) {
                result.setCounterexampleRef(null);
                result.setCounterexampleNote("copying isolated counterexample failed: " + e);
                return null;
            }
        }

        @Override
        public synchronized void close() {
            if (!closed) {
                closed = true;
                deleteQuietly(workDir);
            }
        }
    }

    private static void copyArchiveFiles(Path workerArchive, Path callerArchive) throws IOException {
        if (callerArchive == null || !Files.isDirectory(workerArchive)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(workerArchive)) {
            for (Path source : paths.filter(Files::isRegularFile).collect(Collectors.toList())) {
                Path target = callerArchive.resolve(workerArchive.relativize(source));
                Files.createDirectories(target.getParent());
                Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new IOException("copying isolated predicate archive files failed: " + e, e);
        }
    }

    private static void syncArchiveBestEffort(Path workerArchive, Path callerArchive) {
        if (callerArchive == null) {
            return;
        }
        try {
            copyArchiveFiles(workerArchive, callerArchive);
        } catch (Exception e) {
            log.warn("Could not copy isolated timeout archive side files: {}", e.toString());
        }
    }

    private static String safeCounterexampleFormat(Checker<?, ?> checker) {
        try {
            String format = checker.counterexampleFormat();
            return format == null ? "dot" : format;
        } catch (RuntimeException | Error e) {
            return "dot";
        }
    }

    private static CheckerResult baseResult(Class<? extends Checker> checkerClass, String labelOverride,
                                            IsolationLevel isolation, String isolationConfig, String historySha256,
                                            String counterexampleFormat, long startedAt) {
        CheckerResult result = new CheckerResult();
        String name = labelOverride != null ? labelOverride : checkerName(checkerClass);
        String resolved = isolation == null ? isolationConfig : isolation.toString();
        result.setChecker(name);
        result.setIsolation(isolationConfig);
        result.setResolvedIsolation(resolved);
        result.setTag(name + "-" + resolved);
        result.setHistorySha256(historySha256);
        result.setStatus(CheckerStatus.ERROR);
        result.setCounterexampleFormat(counterexampleFormat);
        result.setDurationMs(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
        result.setStagesMs(new LinkedHashMap<>());
        return result;
    }

    @SuppressWarnings("unchecked")
    private static CheckerResult fromMap(Map<String, Object> map) {
        CheckerResult result = new CheckerResult();
        Object schemaVersion = map.get("schema_version");
        if (schemaVersion instanceof Number) {
            result.setSchemaVersion(((Number) schemaVersion).intValue());
        }
        result.setChecker((String) map.get("checker"));
        result.setIsolation((String) map.get("isolation"));
        result.setResolvedIsolation((String) map.get("resolved_isolation"));
        String name = result.getChecker();
        String resolved = result.getResolvedIsolation();
        result.setTag(name + "-" + resolved);
        result.setHistorySha256((String) map.get("history_sha256"));
        result.setStatus(statusFromValue((String) map.get("status")));
        result.setCounterexampleRef((String) map.get("counterexample_ref"));
        result.setCounterexampleFormat((String) map.get("counterexample_format"));
        result.setCounterexampleNote((String) map.get("counterexample_note"));
        Object stages = map.get("stages_ms");
        Map<String, Long> stageMap = new LinkedHashMap<>();
        if (stages instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) stages).entrySet()) {
                if (entry.getValue() instanceof Number) {
                    stageMap.put(String.valueOf(entry.getKey()), ((Number) entry.getValue()).longValue());
                }
            }
        }
        result.setStagesMs(stageMap);
        Object assumptions = map.get("assumptions");
        List<String> assumptionList = new ArrayList<>();
        if (assumptions instanceof List) {
            for (Object item : (List<?>) assumptions) {
                if (item != null) {
                    assumptionList.add(String.valueOf(item));
                }
            }
        }
        result.setAssumptions(assumptionList);
        result.setError((String) map.get("error"));
        result.setSkippedReason((String) map.get("skipped_reason"));
        Object duration = map.get("duration_ms");
        result.setDurationMs(duration instanceof Number ? ((Number) duration).longValue() : 0L);
        return result;
    }

    private static CheckerStatus statusFromValue(String value) {
        if (value != null) {
            for (CheckerStatus status : CheckerStatus.values()) {
                if (status.value().equalsIgnoreCase(value)) {
                    return status;
                }
            }
        }
        return CheckerStatus.ERROR;
    }

    private static String effectiveClasspath() {
        Set<String> entries = new LinkedHashSet<>();
        String classPath = System.getProperty("java.class.path", "");
        for (String entry : classPath.split(Pattern.quote(File.pathSeparator))) {
            if (!entry.isEmpty()) {
                addWithManifestClasspath(Paths.get(entry).toAbsolutePath().normalize(), entries);
            }
        }
        try {
            Path codeLocation = Paths.get(IsolatedCheckerRunner.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI()).toAbsolutePath().normalize();
            addUnique(codeLocation, entries);
            Path sibling = codeLocation.resolveSibling("classes");
            if (Files.isDirectory(codeLocation) && Files.isDirectory(sibling)) {
                addUnique(sibling, entries);
            }
        } catch (URISyntaxException | SecurityException ignored) {
            // fallback to java.class.path entries already collected
        }
        return String.join(File.pathSeparator, entries);
    }

    private static void addWithManifestClasspath(Path entry, Set<String> entries) {
        boolean added = addUnique(entry, entries);
        if (!added || !entry.toString().toLowerCase(Locale.ROOT).endsWith(".jar")
                || !Files.isRegularFile(entry)) {
            return;
        }
        try (JarFile jar = new JarFile(entry.toFile())) {
            if (jar.getManifest() == null) {
                return;
            }
            String classPathAttr = jar.getManifest().getMainAttributes().getValue("Class-Path");
            if (classPathAttr == null) {
                return;
            }
            Path parent = entry.getParent() == null ? Paths.get(".").toAbsolutePath() : entry.getParent();
            for (String part : classPathAttr.trim().split("\\s+")) {
                if (!part.isEmpty() && !part.contains("://")) {
                    addWithManifestClasspath(parent.resolve(part).normalize(), entries);
                }
            }
        } catch (IOException ignored) {
            // jar may not be readable; keep plain entry
        }
    }

    private static boolean addUnique(Path path, Set<String> entries) {
        String str = path.toAbsolutePath().normalize().toString();
        if (entries.contains(str)) {
            return false;
        }
        entries.add(str);
        return true;
    }

    private static String tailOfLog(Path logFile) {
        try {
            if (!Files.isRegularFile(logFile)) {
                return "";
            }
            String content = Files.readString(logFile, StandardCharsets.UTF_8).trim();
            if (content.length() > 600) {
                content = content.substring(content.length() - 600);
            }
            return content.replace('\n', ' ').replace('\r', ' ').trim();
        } catch (IOException e) {
            return "";
        }
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null) {
            return;
        }
        LIVE_WORK_DIRS.remove(dir);
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).collect(Collectors.toList());
            for (Path path : paths) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    log.debug("Could not delete isolated worker path {}: {}", path, e.toString());
                }
            }
        } catch (IOException e) {
            log.debug("Could not walk isolated worker directory {}: {}", dir, e.toString());
        }
    }

    private static Throwable unwrap(Throwable error) {
        Throwable cause = error;
        while ((cause instanceof InvocationTargetException || cause instanceof java.util.concurrent.ExecutionException)
                && cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause;
    }

    private static String checkerName(Class<? extends Checker> checkerClass) {
        if (checkerClass == null) return "unknown";
        try {
            return (String) checkerClass.getDeclaredField("NAME").get(null);
        } catch (ReflectiveOperationException e) {
            return checkerClass.getSimpleName();
        }
    }

    private static String emptyToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
