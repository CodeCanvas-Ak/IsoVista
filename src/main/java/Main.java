import checker.Checker;
import checker.IsolationLevel;
import checker.result.CheckerResult;
import checker.result.CheckerRunner;
import collector.Collector;
import config.Config;
import exceptions.NotImplementedException;
import generator.general.GeneralGenerator;
import history.History;
import history.serializer.HistorySerializer;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.tuple.Triple;
import org.reflections.Reflections;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;
import util.*;

import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

@Slf4j
@Command(name = "DBTest", mixinStandardHelpOptions = true, version = "DBTest 0.1", description = "Test database isolation level.")
public class Main implements Callable<Integer> {

    @Parameters(index = "0", description = "Config file")
    private String configFile;

    @Override
    @SneakyThrows
    public Integer call() {
        log.info("DBTest start");
        var config = new Properties();
        try (var fileInputStream = new FileInputStream(configFile)) {
            config.load(fileInputStream);
        }
        // Archived imports keep a path relative to their archived configuration.
        var historyPath = config.getProperty(Config.HISTORY_PATH);
        if ("history_source.txt".equals(historyPath) || "history_source.edn".equals(historyPath)) {
            Path sibling = Path.of(configFile).toAbsolutePath().getParent().resolve(historyPath);
            if (Files.isRegularFile(sibling)) {
                config.setProperty(Config.HISTORY_PATH, sibling.toString());
            }
        }
        run(config);
        return 0;
    }

    @SneakyThrows
    public void run(Properties config) {
        var startedAt = java.time.Instant.now();
        var collectorReflections = new Reflections("collector");
        Set<Class<? extends Collector>> collectorSubClasses = collectorReflections.getSubTypesOf(Collector.class);
        Map<String, Class<? extends Collector>> collectors = new HashMap<>();
        for (var collectorImplClass : collectorSubClasses) {
            log.info("Find collector {}", collectorImplClass.getName());
            var name = (String) collectorImplClass.getDeclaredField("NAME").get(null);
            collectors.put(name.toLowerCase(Locale.ROOT), collectorImplClass);
        }

        var databaseType = config.getProperty(Config.DB_TYPE);
        if (databaseType == null) {
            throw new IllegalArgumentException("Missing required configuration: " + Config.DB_TYPE);
        }
        var collector = collectors.get(databaseType.toLowerCase(Locale.ROOT));
        if (collector == null && !("NONE".equalsIgnoreCase(databaseType)
                && Boolean.parseBoolean(config.getProperty(Config.WORKLOAD_SKIP_GENERATION)))) {
            throw new IllegalArgumentException("Unknown database type: " + databaseType);
        }

        var checkerReflections = new Reflections("checker");
        Set<Class<? extends Checker>> checkerImpls = checkerReflections.getSubTypesOf(Checker.class);
        Map<String, Class<? extends Checker>> checkers = new HashMap<>();
        for (var checkerImplClass : checkerImpls) {
            log.info("Find checker {}", checkerImplClass.getName());
            var name = (String) checkerImplClass.getDeclaredField("NAME").get(null);
            checkers.put(name.toLowerCase(Locale.ROOT), checkerImplClass);
        }

        var currentDirectory = Files.createDirectories(Paths.get(Config.DEFAULT_CURRENT_PATH));
        preservePreviousArtifacts(currentDirectory);
        try {
            RuntimeInfoRecorder.start();
            RuntimeStageRecorder.createCSV();
            runPrepared(config, startedAt, collector, checkers, currentDirectory);
        } finally {
            stopRecording();
        }
    }

    @SneakyThrows
    private static void runPrepared(Properties config, java.time.Instant startedAt,
                                    Class<? extends Collector> collector,
                                    Map<String, Class<? extends Checker>> checkers, Path currentDirectory) {
        var isolationStr = config.getProperty(Config.CHECKER_ISOLATION);
        List<Triple<Class<? extends Checker>, IsolationLevel, String>> checkerIsoList = new ArrayList<>();
        if (isolationStr.startsWith("[")) {
            var isolationList = ConfigParser.parseListString(isolationStr);
            for (var isolation : isolationList) {
                var checkerIso = ConfigParser.parseIsolationConfig(isolation);
                checkerIsoList.add(Triple.of(checkers.get(checkerIso.getKey().toLowerCase(Locale.ROOT)), checkerIso.getRight(), isolation));
            }
        } else {
            var checkerIso = ConfigParser.parseIsolationConfig(isolationStr);
            checkerIsoList.add(Triple.of(checkers.get(checkerIso.getKey().toLowerCase(Locale.ROOT)), checkerIso.getRight(), isolationStr));
        }

        // TODO: remove ENABLE_PROFILER
        var enableProfile = Boolean.parseBoolean(config.getProperty(Config.PROFILER_ENABLE));
        var profiler = Profiler.getInstance();
        var skipGeneration = Boolean.parseBoolean(config.getProperty(Config.WORKLOAD_SKIP_GENERATION));
        int historyNum = 1;
        if (!skipGeneration) {
            historyNum = Integer.parseInt(config.getProperty(Config.WORKLOAD_HISTORY));
        } else {
            log.info("Skip workload generation");
            // disable some config
            config.setProperty(Config.DB_TYPE, "NONE");
            config.setProperty(Config.DB_ISOLATION, "NONE");
            config.setProperty(Config.WORKLOAD_HISTORY, "1");
            config.setProperty(Config.WORKLOAD_VARIABLE, "");
        }
        var historyType = readHistoryType(config);
        var historySource = skipGeneration ? snapshotHistory(config, currentDirectory) : null;
        var historySourceSha256 = historySource == null ? null : HistoryFingerprint.sha256(historySource);
        var checkerTimeoutMs = Long.parseLong(config.getProperty(Config.CHECKER_TIMEOUT_MS, "0"));
        int nBatch = 1;
        AtomicInteger bugCount = new AtomicInteger();
        List<CheckerResult> checkerResults = new ArrayList<>();
        if (enableProfile) {
            profiler.startTick("run_total_time");
        }
        Map<String, Map<String, Long>> profileInfo = new HashMap<>();
        TriFunction<Integer, Integer, Integer, Void> runOneShot = (Integer currentBatch, Integer totalBatch, Integer nHist) -> {
            for (int i = 1; i <= nHist; i++) {
                var verificationConfig = (Properties) config.clone();
                verificationConfig.setProperty(Config.HISTORY_TYPE, historyType);
                if (historySource != null) {
                    verificationConfig.setProperty(Config.HISTORY_PATH, historySource.toString());
                }
                History history = null;
                if (!skipGeneration) {
                    // generate history
                    log.info("Start workload generation {} of {}", i + nHist * currentBatch, nHist * totalBatch);
                    RuntimeStageRecorder.updateStage("History Collection");
                    history = new GeneralGenerator(config).generate();

                    // collect result
                    log.info("Start history collection");
                    try {
                        var collectorInstance = collector.getDeclaredConstructor(Properties.class).newInstance(config);
                        try {
                            history = collectorInstance.collect(history);
                        } finally {
                            collectorInstance.close();
                        }
                    } catch (InstantiationException | InvocationTargetException | NoSuchMethodException |
                             IllegalAccessException e) {
                        throw new RuntimeException(e);
                    }
                } else {
                    history = loadHistory(verificationConfig);
                }

                // Imported EDN contains events the in-memory list-append model cannot reconstruct.
                var historySha256 = "elle".equals(historyType) && historySourceSha256 != null
                        ? historySourceSha256 : HistoryFingerprint.ofHistory(history, historyType);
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
                    Checker checkerInstance;
                    try {
                        checkerInstance = checker.getDeclaredConstructor(Properties.class).newInstance(checkerConfig);
                    } catch (InstantiationException | IllegalAccessException | InvocationTargetException |
                             NoSuchMethodException e) {
                        throw new RuntimeException(e);
                    }
                    CheckerResult result = CheckerRunner.run(checkerInstance, isolation,
                            checkerAndIsolation.getRight(), history, historyType, historySha256, checkerTimeoutMs);
                    checkerResults.add(result);
                    if (enableProfile) {
                        profiler.endTick(tag);
                        if (!result.getStagesMs().isEmpty()) {
                            profileInfo.put(tag, result.getStagesMs());
                        }
                        profiler.resetMaxMemory();
                        System.gc();
                    }
                    switch (result.getStatus()) {
                        case REJECT:
                            log.info("FIND BUG!");
                            // serialize history and output the counterexample
                            var bugDir = currentDirectory.resolve("bug_" + bugCount.getAndIncrement());
                            try {
                                Files.createDirectories(bugDir);
                            } catch (IOException e) {
                                throw new RuntimeException("Failed to create bug directory " + bugDir, e);
                            }
                            outputBugHistory(history, checkerConfig, bugDir);
                            var counterexample = CheckerRunner.archiveCounterexample(result, checkerInstance, bugDir);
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
            return null;
        };

        var variable = config.getProperty(Config.WORKLOAD_VARIABLE);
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
                Profiler.appendToCSV(val, Math.min(avgTime, stageTimeList.stream().reduce(0L, Long::sum)), maxMemory, triple.getRight(), stageTimeList);
                profiler.removeTag(checkerIsolation);
            }
        };
        if (variable != null && !variable.isBlank()) {
            var fullVariable = "workload." + variable;
            var valueListString = config.getProperty(fullVariable);
            var valueList = ConfigParser.parseListString(valueListString);
            nBatch = valueList.length;
            for (int i = 0; i < valueList.length; i++) {
                var value = valueList[i];
                config.setProperty(fullVariable, value);
                log.info("Run one shot {} = {}", fullVariable, value);
                runOneShot.apply(i, nBatch, historyNum);
                outputProfileInfo.accept(variable, value);
            }
        } else {
            runOneShot.apply(0, nBatch, historyNum);
            outputProfileInfo.accept(null, "0");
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

        RunRecord runRecord = new RunRecord();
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
        runRecord.setHistorySha256(checkerResults.isEmpty() ? null : checkerResults.get(0).getHistorySha256());
        runRecord.setHistoryHashes(checkerResults.stream().map(CheckerResult::getHistorySha256)
                .distinct().collect(Collectors.toList()));
        runRecord.setHistorySourceSha256(historySourceSha256);
        runRecord.setEnvironment(RunRecord.environment());
        runRecord.setCheckerResults(checkerResults);
        runRecord.setStatus("completed");
        RuntimeDataSerializer.getInstance(outputPath, config.getProperty(Config.OUTPUT_RUN_ID))
                .outputToPath(historyNum * nBatch, bugCount.get(), archivedConfig, enableProfile,
                        currentDirectory, checkerResults, runRecord);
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
                throw new IllegalArgumentException("Unsupported history type: " + historyType);
        }
    }

    @SneakyThrows
    public static void main(String... args) {
        int exitCode = new CommandLine(new Main()).execute(args);
        if (exitCode == 0) {
            FileUtils.deleteDirectory(Paths.get(Config.DEFAULT_CURRENT_PATH).toFile());
        }
        System.exit(exitCode);
    }
}
