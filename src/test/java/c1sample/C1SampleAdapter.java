package c1sample;

import checker.Checker;
import checker.CheckerCatalog;
import checker.CheckerModule;
import checker.CheckerRuntime;
import checker.HistoryAdapter;
import checker.IsolationLevel;
import checker.ProcessIsolationPolicy;
import history.History;
import util.HistorySerializerFactory;
import util.RuntimeInfoRecorder;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;

/** C1 external-tool checker adapter (<=200 physical lines together with C1SampleExtension.java). */
public class C1SampleAdapter implements Checker<Object, Object> {
    public static final String NAME = "C1Sample";
    public static final String SELECTION_ON_TIMEOUT = "C1_SAMPLE_ISOLATION";
    public static final String SELECTION_ALWAYS = "C1_SAMPLE_ALWAYS";

    private final Properties config;
    private Map<String, Long> profile = new LinkedHashMap<>();
    private String dotContent;

    public C1SampleAdapter(Properties config) {
        Properties copy = new Properties();
        if (config != null) copy.putAll(config);
        this.config = copy;
    }

    @Override
    public boolean verify(History<Object, Object> history) {
        profile = new LinkedHashMap<>();
        dotContent = null;
        Path scratch = null;
        try {
            scratch = Files.createTempDirectory("c1sample-tool-");
            Path input = scratch.resolve("history.txt");
            Path outDir = Files.createDirectories(scratch.resolve("out"));
            HistorySerializerFactory.getHistorySerializer("text").serializeHistory(history, input.toString());

            List<String> command = new ArrayList<>(List.of(javaBinary(), "-cp", toolClasspath(),
                    C1SampleTool.class.getName(), input.toString(), outDir.toString()));
            if (config.getProperty("c1.sample.sleep_ms") != null) {
                command.add("--sleep-ms");
                command.add(config.getProperty("c1.sample.sleep_ms"));
            }
            if (Boolean.parseBoolean(config.getProperty("c1.sample.fail", "false"))) {
                command.add("--fail");
            }

            Path logFile = scratch.resolve("tool.log");
            Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(logFile.toFile()).start();
            RuntimeInfoRecorder.addPid(process.pid());
            int exitCode;
            try {
                exitCode = process.waitFor();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("C1 tool wait interrupted", e);
            } finally {
                if (process.isAlive()) process.destroyForcibly();
                RuntimeInfoRecorder.removePid(process.pid());
            }
            Path resultFile = outDir.resolve("result.properties");
            if (exitCode != 0 || !Files.isRegularFile(resultFile)) {
                String log = Files.exists(logFile) ? Files.readString(logFile).strip() : "";
                throw new IllegalStateException("C1 tool failed with exit code " + exitCode + ": " + log);
            }
            Properties props = new Properties();
            try (var in = Files.newInputStream(resultFile)) {
                props.load(in);
            }
            String verdict = props.getProperty("verdict");
            if (!"true".equals(verdict) && !"false".equals(verdict)) {
                throw new IllegalStateException("C1 tool produced invalid verdict: " + verdict);
            }
            Map<String, Long> stages = new LinkedHashMap<>();
            for (String key : props.stringPropertyNames()) {
                if (key.startsWith("stage.")) {
                    stages.put(key.substring("stage.".length()), Long.parseLong(props.getProperty(key)));
                }
            }
            stages.put("runner_pid", ProcessHandle.current().pid());
            profile = stages;
            if (Boolean.parseBoolean(verdict)) return true;
            Path dot = outDir.resolve("conflict.dot");
            if (!Files.isRegularFile(dot) || Files.size(dot) == 0L) {
                throw new IllegalStateException("C1 tool reported reject without a DOT counterexample");
            }
            dotContent = Files.readString(dot);
            return false;
        } catch (IOException e) {
            throw new UncheckedIOException("C1 tool I/O failed", e);
        } finally {
            deleteTree(scratch);
        }
    }

    @Override
    public void outputDotFile(String path) {
        if (dotContent == null) throw new IllegalStateException("No C1 counterexample graph available");
        try {
            Files.writeString(Path.of(path), dotContent);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public Map<String, Long> getProfileInfo() {
        return new LinkedHashMap<>(profile);
    }

    static CheckerModule module() {
        var adapter = HistoryAdapter.of(History.class, C1SampleAdapter.class, (c, h, ctx) -> c.verify(h));
        return new CheckerModule(NAME, C1SampleAdapter.class, C1SampleAdapter::new,
                Map.<String, HistoryAdapter<?, ?>>of("text", adapter));
    }

    static CheckerCatalog.Registration registration(String selectionKey, ProcessIsolationPolicy policy,
                                                     CheckerModule module) {
        var entry = new CheckerCatalog.Entry(selectionKey, NAME, IsolationLevel.SNAPSHOT_ISOLATION, "C1Sample",
                CheckerRuntime.EXTERNAL, policy, List.of("text"), List.of("dot"), false);
        return new CheckerCatalog.Registration(entry, module);
    }

    private static String javaBinary() {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        return Paths.get(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
    }

    private static String toolClasspath() {
        String pattern = Pattern.quote(File.pathSeparator);
        Set<String> entries = new LinkedHashSet<>();
        for (String source : List.of(System.getProperty("java.class.path", ""),
                System.getProperty("surefire.test.class.path", ""))) {
            for (String part : source.split(pattern)) {
                if (!part.isEmpty()) entries.add(Paths.get(part).toAbsolutePath().normalize().toString());
            }
        }
        return String.join(File.pathSeparator, entries);
    }

    private static void deleteTree(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) { }
    }
}
