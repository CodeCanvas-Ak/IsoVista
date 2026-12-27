package checker.Viper;

import checker.Checker;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import config.Config;
import exceptions.NotImplementedException;
import history.History;
import history.RangeHistory;
import history.serializer.ViperHistorySerializer;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.io.FileUtils;
import org.yaml.snakeyaml.Yaml;
import util.Profiler;
import util.RuntimeInfoRecorder;
import util.RuntimePaths;
import util.utils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

@Slf4j
public class Viper<VarType, ValType> implements Checker<VarType, ValType> {

    public static final String NAME = "Viper";
    private static final String PYTHON_MAIN_SCRIPT = "third_party/Viper/src/main_allcases.py";
    private static final String TEST_RUN = "test_run";
    private static final ObjectMapper RESULT_MAPPER = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final Properties config;
    private final List<String> commandPrefix;
    private volatile Map<String, Long> profile = Map.of();

    public Viper(Properties config) {
        this(config, List.of("python3", "-B", RuntimePaths.resolve(PYTHON_MAIN_SCRIPT).toString()));
    }

    Viper(Properties config, List<String> commandPrefix) {
        this.config = config;
        this.commandPrefix = List.copyOf(commandPrefix);
    }

    @Override
    @SneakyThrows
    public boolean verify(History<VarType, ValType> history) {
        if (!"text".equalsIgnoreCase(config.getProperty(Config.HISTORY_TYPE, Config.DEFAULT_HISTORY_TYPE))) {
            throw new NotImplementedException();
        }

        return verifyLogs(dir -> new ViperHistorySerializer().serializeHistory((History<Long, Long>) history,
                dir.toString()));
    }

    @Override
    public String rangeLimitation(RangeHistory history) {
        return history.viperLimitation();
    }

    @Override
    @SneakyThrows
    public boolean verifyRange(RangeHistory history, Path archive) {
        return verifyLogs(dir -> {
            ViperHistorySerializer.serializeRange(history, dir);
            if (archive != null) {
                FileUtils.copyDirectory(dir.toFile(), archive.resolve("viper_range").toFile());
            }
        });
    }

    @FunctionalInterface
    private interface LogWriter {
        void write(Path directory) throws IOException;
    }

    private boolean verifyLogs(LogWriter writer) throws Exception {
        profile = Map.of();
        Path scratch = Files.createDirectories(Path.of("viper_tmp"));
        Path directory = Files.createTempDirectory(scratch, "check-").toAbsolutePath();
        try {
            Path logDirectory = directory.resolve("logs");
            Path configFile = directory.resolve("config.yaml");
            Path resultFile = directory.resolve("test_perf.txt");
            writer.write(logDirectory.resolve("json"));
            writeConfig(directory, logDirectory, configFile);

            runPython(directory, configFile, resultFile);
            JsonNode result = readResult(resultFile);
            profile = stageTimes(result);
            return result.path("sat").booleanValue();
        } finally {
            if (!FileUtils.deleteQuietly(directory.toFile())) {
                log.warn("Could not clean Viper workspace {}", directory);
            }
        }
    }

    private static void writeConfig(Path directory, Path logDirectory, Path configFile) throws IOException {
        var config = Map.of(
                "PREFIX", directory.toString(),
                "LOG_DIR", logDirectory.toString(),
                "GRAPH_DIR", directory.resolve("graphs").toString(),
                "ANALYSIS_DIR", directory.resolve("Analysis_logs").toString(),
                "DEBUG", false,
                "REGENERATE", true,
                "HASFINAL", false,
                "ALGO", 6);
        try (var writer = Files.newBufferedWriter(configFile)) {
            new Yaml().dump(config, writer);
        }
    }

    private void runPython(Path directory, Path configFile, Path resultFile) throws IOException, InterruptedException {
        var command = new ArrayList<>(commandPrefix);
        command.addAll(List.of("--config_file", configFile.toString(), "--sub_dir", "json",
                "--perf_file", resultFile.toString(), "--strong-session", "--exp_name", TEST_RUN));
        Path outputFile = directory.resolve("process.log");
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true)
                .redirectOutput(outputFile.toFile()).start();

        Thread monitor = memoryMonitor(process);
        RuntimeInfoRecorder.addPid(process.pid());
        try {
            monitor.start();
            int exitCode = process.waitFor();
            String lastLine = logOutput(outputFile);
            if (exitCode != 0) {
                throw new IllegalStateException("Viper exited with code " + exitCode + lastLine);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            monitor.interrupt();
            try {
                if (process.isAlive()) {
                    process.destroyForcibly().onExit().join();
                }
            } finally {
                RuntimeInfoRecorder.removePid(process.pid());
            }
        }
    }

    private static Thread memoryMonitor(Process process) {
        var samples = Profiler.getInstance().memorySampler();
        Thread monitor = new Thread(() -> {
            try {
                while (process.isAlive()) {
                    samples.accept(utils.getProcessMemoryUsage(process.pid()) * 1024);
                    Thread.sleep(100);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                log.debug("Viper memory sampling unavailable", e);
            }
        }, "viper-memory-monitor");
        monitor.setDaemon(true);
        return monitor;
    }

    private static String logOutput(Path outputFile) throws IOException {
        String lastLine = "";
        try (var reader = Files.newBufferedReader(outputFile)) {
            String line;
            while ((line = reader.readLine()) != null) {
                log.info(line);
                if (!line.isBlank()) {
                    lastLine = ": " + line;
                }
            }
        }
        return lastLine;
    }

    private static JsonNode readResult(Path resultFile) throws IOException {
        if (!Files.isRegularFile(resultFile)) {
            throw new IllegalStateException("Viper did not write a result file");
        }
        JsonNode root = RESULT_MAPPER.readTree(resultFile.toFile());
        JsonNode result = root == null ? null : root.path(TEST_RUN);
        if (result == null || !result.path("sat").isBoolean()) {
            throw new IllegalStateException("Viper result must contain a boolean " + TEST_RUN + ".sat");
        }
        return result;
    }

    private static Map<String, Long> stageTimes(JsonNode result) {
        Map<String, Long> stages = new LinkedHashMap<>();
        addStage(result, "constructing_graph", "Construction", stages);
        addStage(result, "encoding", "Encoding", stages);
        addStage(result, "solving", "Solving", stages);
        return Map.copyOf(stages);
    }

    private static void addStage(JsonNode result, String field, String stage, Map<String, Long> stages) {
        JsonNode duration = result.path(field);
        if (duration.isNumber()) {
            double seconds = duration.doubleValue();
            if (Double.isFinite(seconds) && seconds >= 0) {
                stages.put(stage, (long) (seconds * 1000));
            }
        }
    }

    @Override
    public boolean supportsHistoryType(String historyType) {
        return "text".equalsIgnoreCase(historyType) || RangeHistory.TYPE.equals(historyType);
    }

    @Override
    public String counterexampleFormat() {
        return "none";
    }

    @Override
    public void outputDotFile(String path) {
        throw new NotImplementedException();
    }

    @Override
    public Map<String, Long> getProfileInfo() {
        return profile;
    }
}
