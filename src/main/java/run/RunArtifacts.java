package run;

import checker.result.CheckerResult;
import config.Config;
import history.History;
import history.serializer.HistorySerializer;
import lombok.SneakyThrows;
import org.slf4j.LoggerFactory;
import util.HistoryLoaderFactory;
import util.HistorySerializerFactory;
import util.RuntimeInfoRecorder;
import util.RuntimeStageRecorder;
import workload.PredicateType;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.stream.Collectors;

/** File and lifecycle helpers shared by compatibility entry points and run stages. */
public final class RunArtifacts {
    private RunArtifacts() {
    }

    public static String readHistoryType(Properties config) {
        return config.getProperty(Config.HISTORY_TYPE, Config.DEFAULT_HISTORY_TYPE).toLowerCase(Locale.ROOT);
    }

    public static String historyExtension(String historyType) {
        switch (historyType) {
            case "text":
                return "txt";
            case "elle":
                return "edn";
            default:
                if (PredicateType.handles(historyType)) return "json";
                throw new IllegalArgumentException("Unsupported history type: " + historyType);
        }
    }

    public static History loadHistory(Properties config) {
        return HistoryLoaderFactory.getHistoryLoader(readHistoryType(config))
                .loadHistory(config.getProperty(Config.HISTORY_PATH));
    }

    @SneakyThrows
    public static Path snapshotHistory(Properties config, Path directory) {
        String source = config.getProperty(Config.HISTORY_PATH);
        if (source == null || source.isBlank()) {
            throw new IllegalArgumentException("Missing required configuration: " + Config.HISTORY_PATH);
        }
        if (PredicateType.handles(readHistoryType(config)) && Files.exists(Path.of(source).resolveSibling("incomplete"))) {
            throw new IOException("Cannot import an incomplete predicate capture");
        }
        Path snapshot = directory.resolve("history_source." + historyExtension(readHistoryType(config)));
        return Files.copy(Paths.get(source), snapshot, StandardCopyOption.REPLACE_EXISTING);
    }

    @SneakyThrows
    public static void outputBugHistory(History history, Properties config, Path bugDir) {
        var historyType = readHistoryType(config);
        Path destination = bugDir.resolve("bug_hist." + historyExtension(historyType));
        if ("elle".equals(historyType) && Boolean.parseBoolean(config.getProperty(Config.WORKLOAD_SKIP_GENERATION))) {
            Files.copy(Paths.get(config.getProperty(Config.HISTORY_PATH)), destination);
        } else {
            HistorySerializer serializer = HistorySerializerFactory.getHistorySerializer(historyType);
            serializer.serializeHistory(history, destination.toString());
        }
    }

    @SneakyThrows
    public static void writeBugMetadata(Path bugDir, CheckerResult result, String counterexample, String historySha256) {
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

    public static void preservePreviousArtifacts(Path currentDirectory) throws IOException {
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

    public static void stopRecording() {
        try {
            RuntimeInfoRecorder.stop();
        } finally {
            RuntimeStageRecorder.close();
        }
    }

    // Leave the console attached for the final metadata and any archive errors.
    public static void closeCliLog() {
        var root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        if (root instanceof ch.qos.logback.classic.Logger) {
            var logger = (ch.qos.logback.classic.Logger) root;
            var file = logger.getAppender("FILE");
            if (file != null && logger.detachAppender(file)) file.stop();
        }
    }
}
