import checker.Checker;
import checker.CheckerCatalog;
import checker.IsolationLevel;
import checker.result.CheckerResult;
import checker.result.CheckerRunner;
import collector.Collector;
import collector.Capture;
import collector.DutyCollector;
import config.Config;
import generator.ExecutionPlan;
import generator.PredicatePlan;
import generator.general.GeneralGenerator;
import generator.general.PlanBatch;
import generator.literature.DutyPlan;
import generator.smallbank.SmallBankPlan;
import history.History;
import history.PredicateHistory;
import workload.PredicateType;
import history.serializer.HistorySerializer;
import lombok.SneakyThrows;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.tuple.Triple;
import org.reflections.Reflections;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import util.*;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.InputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

@Command(name = "DBTest", mixinStandardHelpOptions = true, version = "DBTest 0.1", description = "Test database isolation level.")
public class Main implements Callable<Integer> {

    @Parameters(index = "0", arity = "0..1", description = "Config file (omit for --load-plan or --list-checkers)")
    private String configFile;
    private Properties webConfig;

    static Properties readWebConfig(InputStream pipe) throws IOException {
        var input = new DataInputStream(pipe);
        int length = input.readInt();
        if (length <= 0) throw new IOException("Invalid Web configuration length");
        byte[] bytes = input.readNBytes(length);
        if (bytes.length != length) throw new IOException("Incomplete Web configuration");
        var config = new Properties();
        config.load(new ByteArrayInputStream(bytes));
        return config;
    }

    @Option(names = "--list-checkers", description = "Print the checker catalog as JSON without starting a run")
    private boolean listCheckers;

    @Option(names = "--save-plans", description = "Generate plans in a new directory without JDBC")
    private Path savePlans;

    @Option(names = "--load-plan", description = "Validate one plan and reconstruct pending transactions offline")
    private Path loadPlan;

    @Option(names = "--execute-plan", description = "Collect and check one saved plan with the supplied database config")
    private Path executePlan;

    @Option(names = "--sha256", description = "Require this SHA-256 when loading or executing a plan")
    private String expectedHash;

    @Option(names = "--collect-only", description = "Archive observed histories without starting checkers")
    private boolean collectOnly;

    @Option(names = "--schedule", description = "Cross-session wait rules for --execute-plan")
    private Path schedule;

    @Option(names = "--no-trace", description = "Omit per-attempt events for overhead measurements")
    private boolean noTrace;

    @Override
    @SneakyThrows
    public Integer call() {
        if (listCheckers) {
            if (configFile != null || savePlans != null || loadPlan != null || executePlan != null
                    || expectedHash != null || collectOnly || schedule != null || noTrace) {
                throw new IllegalArgumentException("Use --list-checkers by itself");
            }
            System.out.println(CheckerCatalog.toJson());
            return 0;
        }
        if ((savePlans != null ? 1 : 0) + (loadPlan != null ? 1 : 0) + (executePlan != null ? 1 : 0) > 1
                || (expectedHash != null && loadPlan == null && executePlan == null)
                || (schedule != null && executePlan == null)
                || ((collectOnly || noTrace) && (savePlans != null || loadPlan != null))
                || (loadPlan == null) != (configFile != null)) {
            throw new IllegalArgumentException("Use CONFIG, --save-plans DIR CONFIG, --load-plan FILE or --execute-plan FILE CONFIG");
        }
        if (loadPlan != null) {
            var plan = ExecutionPlan.load(loadPlan, expectedHash);
            if (plan instanceof PredicatePlan) {
                System.out.printf("plan_sha256=%s sessions=2 pending_transactions=2 operations=3%n", plan.instanceId());
                return 0;
            }
            var pending = ((ExecutionPlan.Registers) plan).newHistory();
            System.out.printf(Locale.ROOT, "plan_sha256=%s sessions=%d pending_transactions=%d operations=%d%n",
                    HistoryFingerprint.sha256(plan.bytes()), pending.getSessions().size(),
                    pending.getTransactions().size(), pending.getOperations().size());
            return 0;
        }
        var config = webConfig == null ? new Properties() : webConfig;
        if (webConfig == null) {
            try (var input = new FileInputStream(configFile)) {
                config.load(input);
            }
        }
        if (savePlans != null) {
            new PlanBatch(config).saveAll(savePlans);
            return 0;
        }
        if ((collectOnly || noTrace) && Boolean.parseBoolean(config.getProperty(Config.WORKLOAD_SKIP_GENERATION))) {
            throw new IllegalArgumentException("Collection requires workload.skipgeneration=false");
        }
        if (collectOnly) config.remove(Config.CHECKER_ISOLATION);
        if (executePlan != null) {
            var plan = ExecutionPlan.load(executePlan, expectedHash);
            boolean predicate = plan instanceof PredicatePlan;
            String format = predicate ? ((PredicatePlan) plan).historyType() : "text";
            if (Boolean.parseBoolean(config.getProperty(Config.WORKLOAD_SKIP_GENERATION))
                    || !format.equalsIgnoreCase(config.getProperty(Config.HISTORY_TYPE, format))) {
                throw new IllegalArgumentException("Plan execution requires workload.skipgeneration=false and history.type=" + format);
            }
            if (predicate && (schedule != null || noTrace)) {
                throw new IllegalArgumentException("Predicate plans use a fixed interleaving and require tracing");
            }
            plan.applyTo(config);
            if (plan instanceof SmallBankPlan && (!Set.of("H2", "POSTGRES-SAVE").contains(
                    config.getProperty(Config.DB_TYPE, "").toUpperCase(Locale.ROOT)) || noTrace || schedule != null)) {
                throw new IllegalArgumentException("SmallBank requires H2 or POSTGRES-SAVE with trace and free execution");
            }
            config.setProperty(Config.WORKLOAD_HISTORY, "1");
            config.setProperty(Config.WORKLOAD_VARIABLE, "");
            run(config, plan);
            return 0;
        }
        // Archived imports keep a path relative to their archived configuration.
        var historyPath = config.getProperty(Config.HISTORY_PATH);
        if ("history_source.txt".equals(historyPath) || "history_source.edn".equals(historyPath)
                || "history_source.json".equals(historyPath)) {
            Path sibling = Path.of(configFile).toAbsolutePath().getParent().resolve(historyPath);
            if (Files.isRegularFile(sibling)) {
                config.setProperty(Config.HISTORY_PATH, sibling.toString());
            }
        }
        run(config);
        return 0;
    }

    public void run(Properties config) {
        run(config, null);
    }

    @SneakyThrows
    private void run(Properties config, ExecutionPlan replay) {
        var log = LoggerFactory.getLogger(Main.class);
        log.info("DBTest start");
        var startedAt = java.time.Instant.now();
        var collectorReflections = new Reflections("collector");
        Set<Class<? extends Collector>> collectorSubClasses = collectorReflections.getSubTypesOf(Collector.class);
        Map<String, Class<? extends Collector>> collectors = new HashMap<>();
        for (var collectorImplClass : collectorSubClasses) {
            if (Modifier.isAbstract(collectorImplClass.getModifiers())) continue;
            log.info("Find collector {}", collectorImplClass.getName());
            var name = (String) collectorImplClass.getDeclaredField("NAME").get(null);
            collectors.put(name.toLowerCase(Locale.ROOT), collectorImplClass);
        }

        var databaseType = config.getProperty(Config.DB_TYPE);
        if (databaseType == null) {
            throw new IllegalArgumentException("Missing required configuration: " + Config.DB_TYPE);
        }
        var collector = collectors.get(databaseType.toLowerCase(Locale.ROOT));
        boolean dutyOnly = replay instanceof DutyPlan && DutyCollector.dutyOnly(databaseType);
        if (collector == null && !dutyOnly && !("NONE".equalsIgnoreCase(databaseType)
                && Boolean.parseBoolean(config.getProperty(Config.WORKLOAD_SKIP_GENERATION)))) {
            throw new IllegalArgumentException("Unknown database type: " + databaseType);
        }

        var currentDirectory = Files.createDirectories(Paths.get(Config.DEFAULT_CURRENT_PATH));
        preservePreviousArtifacts(currentDirectory);
        try {
            RuntimeInfoRecorder.start();
            RuntimeStageRecorder.createCSV();
            runPrepared(config, startedAt, collector, currentDirectory, replay);
        } finally {
            stopRecording();
        }
    }

    @SneakyThrows
    private void runPrepared(Properties config, java.time.Instant startedAt,
                             Class<? extends Collector> collector,
                             Path currentDirectory,
                             ExecutionPlan replay) {
        var log = LoggerFactory.getLogger(Main.class);
        var isolationStr = config.getProperty(Config.CHECKER_ISOLATION);
        List<Triple<Class<? extends Checker>, IsolationLevel, String>> checkerIsoList = new ArrayList<>();
        if (!collectOnly) {
            if (isolationStr == null) throw new IllegalArgumentException("Missing checker.isolation");
            var names = isolationStr.startsWith("[") ? ConfigParser.parseListString(isolationStr) : new String[]{isolationStr};
            for (var isolation : names) {
                var entry = CheckerCatalog.require(isolation);
                checkerIsoList.add(Triple.of(CheckerCatalog.implementation(isolation), entry.getIsolation(), isolation));
            }
        }

        // TODO: remove ENABLE_PROFILER
        var enableProfile = Boolean.parseBoolean(config.getProperty(Config.PROFILER_ENABLE));
        var profiler = Profiler.getInstance();
        var skipGeneration = Boolean.parseBoolean(config.getProperty(Config.WORKLOAD_SKIP_GENERATION));
        if (!skipGeneration && replay == null && PredicateHistory.handles(readHistoryType(config))) {
            throw new IllegalArgumentException("Use --execute-plan with a predicate plan");
        }
        var batch = skipGeneration || replay != null ? null : new PlanBatch(config);
        if (!skipGeneration && "ycsb".equalsIgnoreCase(config.getProperty(Config.WORKLOAD_TYPE))
                && "POSTGRES".equalsIgnoreCase(config.getProperty(Config.DB_TYPE))) {
            throw new IllegalArgumentException("YCSB requires preloaded keys. Use POSTGRES-SAVE instead of POSTGRES");
        }
        int historyNum = batch == null ? 1 : batch.getHistories();
        if (skipGeneration) {
            log.info("Skip workload generation");
            // disable some config
            config.setProperty(Config.DB_TYPE, "NONE");
            config.setProperty(Config.DB_ISOLATION, "NONE");
            config.setProperty(Config.WORKLOAD_HISTORY, "1");
            config.setProperty(Config.WORKLOAD_VARIABLE, "");
        }
        var historyType = readHistoryType(config);
        if (!skipGeneration && !(replay instanceof PredicatePlan) && !"text".equals(historyType)) {
            throw new IllegalArgumentException("Register plans require history.type=text");
        }
        var historySource = skipGeneration ? snapshotHistory(config, currentDirectory) : null;
        var historySourceSha256 = historySource == null ? null : HistoryFingerprint.sha256(historySource);
        var checkerTimeoutMs = collectOnly ? 0L : Long.parseLong(config.getProperty(Config.CHECKER_TIMEOUT_MS, "0"));
        int nBatch = batch == null ? 1 : batch.size();
        int bugCount = 0;
        RunRecord runRecord = new RunRecord();
        List<CheckerResult> checkerResults = new ArrayList<>();
        if (enableProfile) {
            profiler.startTick("run_total_time");
        }
        Map<String, Map<String, Long>> profileInfo = new HashMap<>();
        BiConsumer<String, String> outputProfileInfo = (String var, String val) -> {
            var stages = profileInfo.values().stream()
                    .map(Map::keySet)
                    .flatMap(Set::stream)
                    .distinct()
                    .collect(Collectors.toList());
            Profiler.createCSV(var, checkerIsoList.stream().map(Triple::getRight).collect(Collectors.toList()), stages);
            for (var triple : checkerIsoList) {
                var checkerIsolation = triple.getLeft().getName() + "-" + triple.getMiddle();
                var avgTime = profiler.getAvgTime(checkerIsolation);
                var maxMemory = profiler.getMemory(checkerIsolation);
                var profileMap = profileInfo.getOrDefault(checkerIsolation, new HashMap<String, Long>());
                var stageTimeList = new ArrayList<Long>();
                stages.forEach(stage -> stageTimeList.add(profileMap.getOrDefault(stage, 0L)));
                Profiler.appendToCSV(val, avgTime, maxMemory, triple.getRight(), stageTimeList);
                profiler.removeTag(checkerIsolation);
            }
        };
        for (int point = 0; point < nBatch; point++) {
            var pointConfig = (Properties) config.clone();
            if (batch != null) batch.spec(point).applyTo(pointConfig);
            for (int i = 0; i < historyNum; i++) {
                var verificationConfig = (Properties) pointConfig.clone();
                verificationConfig.setProperty(Config.HISTORY_TYPE, historyType);
                if (historySource != null) {
                    verificationConfig.setProperty(Config.HISTORY_PATH, historySource.toString());
                }
                History history = null;
                PredicateHistory<?> predicate = null;
                Path predicateSource = null;
                String historySha256;
                if (PredicateHistory.handles(historyType)) {
                    predicateSource = historySource;
                    if (!skipGeneration) {
                        RuntimeStageRecorder.updateStage("Predicate Collection");
                        PlanBatch.save(currentDirectory.resolve("plans"), point, replay);
                        String file = "plans/" + PlanBatch.filename(point, replay);
                        var record = PredicateType.collect(currentDirectory, pointConfig, (PredicatePlan) replay, file);
                        runRecord.getCaptures().add(record);
                        predicateSource = currentDirectory.resolve((String) record.get("history_path"));
                    }
                    predicate = PredicateHistory.load(historyType, predicateSource);
                    historySha256 = HistoryFingerprint.sha256(predicateSource);
                    if (predicate.incompleteReason() == null) {
                        PredicateHistory.JSON.writerWithDefaultPrettyPrinter()
                                .writeValue(currentDirectory.resolve(predicate.diffFile()).toFile(), predicate.difference());
                    }
                } else if (!skipGeneration) {
                    log.info("Prepare transaction plan {} of {}", i + 1 + historyNum * point, historyNum * nBatch);
                    RuntimeStageRecorder.updateStage("History Collection");
                    var plan = replay != null ? replay : new GeneralGenerator(batch.spec(point)).plan(i + 1);
                    PlanBatch.save(currentDirectory.resolve("plans"), point, plan);
                    var pending = ((ExecutionPlan.Registers) plan).newHistory();
                    String id = "capture-" + (1 + i + historyNum * point);
                    String file = "plans/" + PlanBatch.filename(point, plan);
                    String hash = HistoryFingerprint.sha256(currentDirectory.resolve(file));
                    try (var capture = new Capture(currentDirectory, id, file, hash, pointConfig, pending, schedule, !noTrace)) {
                        var instance = collector.getDeclaredConstructor(Properties.class).newInstance(pointConfig);
                        try {
                            instance.setCapture(capture);
                            if (plan instanceof SmallBankPlan) instance.setBank((SmallBankPlan) plan);
                            history = instance.collect(pending);
                        } finally {
                            instance.close();
                        }
                        var record = capture.publish(history);
                        runRecord.getCaptures().add(record);
                        historySha256 = (String) record.get("history_sha256");
                    }
                } else {
                    history = loadHistory(verificationConfig);
                    // EDN includes events the in-memory model cannot reconstruct.
                    historySha256 = "elle".equals(historyType) ? historySourceSha256
                            : HistoryFingerprint.ofHistory(history, historyType);
                }
                log.info("History sha256: {}", historySha256);

                // verify history
                for (var checkerAndIsolation : checkerIsoList) {
                    var checker = checkerAndIsolation.getLeft();
                    var isolation = checkerAndIsolation.getMiddle();
                    var checkerConfig = (Properties) verificationConfig.clone();
                    checkerConfig.setProperty(Config.CHECKER_ISOLATION, isolation.toString());
                    log.info("Start history verification using checker {}", checker.getName() + "-" + isolation);
                    String tag = checker.getName() + "-" + isolation;
                    if (enableProfile) {
                        profiler.startTick(tag);
                    }
                    RuntimeStageRecorder.updateStage(ConfigParser.getCheckerIsolationAbbreviation(checkerAndIsolation.getRight()) + " Verification");
                    Checker checkerInstance = null;
                    CheckerResult result;
                    try {
                        checkerInstance = checker.getDeclaredConstructor(Properties.class).newInstance(checkerConfig);
                        result = predicate == null
                                ? CheckerRunner.run(checkerInstance, isolation, checkerAndIsolation.getRight(),
                                        checkerConfig, history, historyType, historySha256, checkerTimeoutMs,
                                        historySource)
                                : CheckerRunner.runPredicate(checkerInstance, isolation, checkerAndIsolation.getRight(),
                                        predicate, historySha256, checkerTimeoutMs, currentDirectory);
                    } catch (ReflectiveOperationException | LinkageError e) {
                        result = CheckerRunner.constructionFailure(checker, isolation, checkerAndIsolation.getRight(),
                                historySha256, e);
                    }
                    checkerResults.add(result);
                    if (enableProfile) {
                        profiler.endTick(tag);
                        profileInfo.put(tag, result.getStagesMs());
                        System.gc();
                    }
                    switch (result.getStatus()) {
                        case REJECT:
                            log.info("FIND BUG!");
                            // serialize history and output the counterexample
                            var bugDir = currentDirectory.resolve("bug_" + bugCount++);
                            try {
                                Files.createDirectories(bugDir);
                            } catch (IOException e) {
                                throw new RuntimeException("Failed to create bug directory " + bugDir, e);
                            }
                            String counterexample;
                            if (predicate != null) {
                                Files.copy(predicateSource, bugDir.resolve("bug_hist.json"));
                                Files.copy(currentDirectory.resolve(predicate.diffFile()), bugDir.resolve(predicate.diffFile()));
                                if ("none".equals(result.getCounterexampleFormat())) {
                                    counterexample = null;
                                    result.setCounterexampleNote("See " + predicate.diffFile() + " for complete row-set differences");
                                } else {
                                    counterexample = CheckerRunner.archiveCounterexample(result, checkerInstance, bugDir);
                                }
                            } else {
                                outputBugHistory(history, checkerConfig, bugDir);
                                counterexample = CheckerRunner.archiveCounterexample(result, checkerInstance, bugDir);
                            }
                            writeBugMetadata(bugDir, result, counterexample, historySha256);
                            break;
                        case ACCEPT:
                            log.info("NO BUG");
                            break;
                        case SKIPPED:
                            log.warn("SKIP checker {}: {}", tag, result.getSkippedReason());
                            break;
                        default:
                            log.warn("Checker {} ended with status {}: {}", tag, result.getStatus(), result.getError());
                    }
                }
            }
            boolean scanning = batch != null && !batch.getVariable().isEmpty();
            if (!collectOnly) outputProfileInfo.accept(scanning ? batch.getVariable() : null, scanning ? batch.value(point) : "0");
        }

        if (enableProfile) {
            profiler.endTick("run_total_time");
        }

        // collect runtime data
        if (enableProfile) {
            for (var tag : profiler.getTags()) {
                log.info("Tag {} run {} times", tag, profiler.getCounter(tag));
                log.info("Total time: {}ms", profiler.getTotalTime(tag));
                log.info("Avg time: {}ms", profiler.getAvgTime(tag));
                log.info("Max memory: {}B", profiler.getMemory(tag));
            }
        }

        stopRecording();

        // output to the specific dir
        var outputPath = config.getProperty(Config.OUTPUT_PATH, Config.DEFAULT_OUTPUT_PATH);

        runRecord.setStartedAt(startedAt.toString());
        runRecord.setEndedAt(java.time.Instant.now().toString());
        runRecord.setCodeRevision(BuildInfo.revision());
        runRecord.setCodeVersion(BuildInfo.version());
        var archivedConfig = (Properties) config.clone();
        if (historySource != null) {
            archivedConfig.setProperty(Config.HISTORY_PATH, historySource.getFileName().toString());
        } else {
            archivedConfig.remove(Config.HISTORY_PATH);
        }
        runRecord.setConfigSha256(HistoryFingerprint.ofProperties(archivedConfig));
        runRecord.setHistoryType(historyType);
        runRecord.setHistoryPath(archivedConfig.getProperty(Config.HISTORY_PATH));
        List<String> hashes = runRecord.getCaptures().isEmpty()
                ? checkerResults.stream().map(CheckerResult::getHistorySha256).distinct().collect(Collectors.toList())
                : runRecord.getCaptures().stream().map(row -> (String) row.get("history_sha256")).distinct().collect(Collectors.toList());
        runRecord.setHistorySha256(hashes.isEmpty() ? null : hashes.get(0));
        runRecord.setHistoryHashes(hashes);
        runRecord.setHistorySourceSha256(historySourceSha256);
        runRecord.setEnvironment(RunRecord.environment());
        runRecord.setCheckerResults(checkerResults);
        runRecord.setStatus(collectOnly ? "collected" : "completed");
        if (configFile != null) closeCliLog();
        RuntimeDataSerializer.getInstance(outputPath, config.getProperty(Config.OUTPUT_RUN_ID))
                .outputToPath(historyNum * nBatch, bugCount, archivedConfig, enableProfile,
                        currentDirectory, checkerResults, runRecord);
    }

    // On Windows-backed mounts a renamed open log may be invisible until its handle closes.
    // Leave the console attached for the final metadata and any archive errors.
    private static void closeCliLog() {
        var root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        if (root instanceof ch.qos.logback.classic.Logger) {
            var logger = (ch.qos.logback.classic.Logger) root;
            var file = logger.getAppender("FILE");
            if (file != null && logger.detachAppender(file)) file.stop();
        }
    }

    private static void stopRecording() {
        try {
            RuntimeInfoRecorder.stop();
        } finally {
            RuntimeStageRecorder.close();
        }
    }

    private static void preservePreviousArtifacts(Path currentDirectory) throws IOException {
        // Logback owns the active output.log. Move completed files from an earlier failed CLI run.
        List<Path> previous;
        try (var items = Files.list(currentDirectory)) {
            previous = items.filter(path -> !path.getFileName().toString().startsWith("output.log"))
                    .collect(Collectors.toList());
        }
        if (!previous.isEmpty()) {
            Path archive = Files.createDirectories(Path.of("workspaces", "cli_previous_" + UUID.randomUUID()));
            for (Path item : previous) {
                Files.move(item, archive.resolve(item.getFileName()));
            }
        }
    }

    @SneakyThrows
    static void writeBugMetadata(Path bugDir, CheckerResult result, String counterexample, String historySha256) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("checker", result.getChecker());
        metadata.put("isolation", result.getIsolation());
        metadata.put("status", result.getStatus().value());
        metadata.put("counterexample", counterexample);
        metadata.put("counterexample_format", result.getCounterexampleFormat());
        metadata.put("history_sha256", historySha256);
        if (result.getCounterexampleNote() != null) {
            metadata.put("counterexample_note", result.getCounterexampleNote());
        }
        Files.writeString(bugDir.resolve("bug.json"), new com.fasterxml.jackson.databind.ObjectMapper()
                .writerWithDefaultPrettyPrinter().writeValueAsString(metadata));
    }

    static History loadHistory(Properties config) {
        return HistoryLoaderFactory.getHistoryLoader(readHistoryType(config))
                .loadHistory(config.getProperty(Config.HISTORY_PATH));
    }

    @SneakyThrows
    static Path snapshotHistory(Properties config, Path directory) {
        String source = config.getProperty(Config.HISTORY_PATH);
        if (source == null || source.isBlank()) {
            throw new IllegalArgumentException("Missing required configuration: " + Config.HISTORY_PATH);
        }
        if (PredicateHistory.handles(readHistoryType(config)) && Files.exists(Path.of(source).resolveSibling("incomplete"))) {
            throw new IOException("Cannot import an incomplete predicate capture");
        }
        Path snapshot = directory.resolve("history_source." + historyExtension(readHistoryType(config)));
        return Files.copy(Paths.get(source), snapshot, StandardCopyOption.REPLACE_EXISTING);
    }

    @SneakyThrows
    static void outputBugHistory(History history, Properties config, Path bugDir) {
        var historyType = readHistoryType(config);
        Path destination = bugDir.resolve("bug_hist." + historyExtension(historyType));
        if ("elle".equals(historyType) && Boolean.parseBoolean(config.getProperty(Config.WORKLOAD_SKIP_GENERATION))) {
            Files.copy(Paths.get(config.getProperty(Config.HISTORY_PATH)), destination);
        } else {
            HistorySerializer serializer = HistorySerializerFactory.getHistorySerializer(historyType);
            serializer.serializeHistory(history, destination.toString());
        }
    }

    private static String readHistoryType(Properties config) {
        return config.getProperty(Config.HISTORY_TYPE, Config.DEFAULT_HISTORY_TYPE).toLowerCase(Locale.ROOT);
    }

    private static String historyExtension(String historyType) {
        switch (historyType) {
            case "text":
                return "txt";
            case "elle":
                return "edn";
            default:
                if (PredicateHistory.handles(historyType)) return "json";
                throw new IllegalArgumentException("Unsupported history type: " + historyType);
        }
    }

    @SneakyThrows
    public static void main(String... args) {
        var main = new Main();
        if (args.length == 1 && "--web-config".equals(args[0])) {
            // Read exactly one frame before the stop listener consumes any control bytes.
            main.webConfig = readWebConfig(System.in);
            args = new String[]{"config.properties"}; // logical base for relative history paths
        }
        // The Windows Web worker owns this private pipe. Normal CLI stdin is untouched.
        if ("1".equals(System.getenv("ISOVISTA_STOP_PIPE"))) {
            var stop = new Thread(() -> {
                try {
                    int signal = System.in.read();
                    if (signal == 'T') {
                        // Without a Windows job, taskkill /T still needs the root PID after
                        // JDBC cleanup. Hooks run concurrently. Bound the hold if the worker dies.
                        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                            try {
                                Thread.sleep(15000);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                        }, "web-stop-tree"));
                    }
                    if (signal == 'X' || signal == 'T') System.exit(1);
                } catch (IOException ignored) {
                    // A broken pipe is not a cancellation request.
                }
            }, "web-stop");
            stop.setDaemon(true);
            stop.start();
        }
        var cli = new CommandLine(main);
        int exitCode = cli.execute(args);
        if (exitCode == 0 && !cli.isUsageHelpRequested() && !cli.isVersionHelpRequested()
                && main.configFile != null && main.savePlans == null) {
            FileUtils.deleteDirectory(Paths.get(Config.DEFAULT_CURRENT_PATH).toFile());
        }
        System.exit(exitCode);
    }
}
