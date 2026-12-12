package generator.general;

import com.fasterxml.jackson.databind.ObjectMapper;
import config.Config;
import generator.ExecutionPlan;
import lombok.Getter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Properties;
import java.util.Set;

/** Expands and validates every point before any plan is written or JDBC connection opened. */
public final class PlanBatch {
    private static final Set<String> AXES = Set.of("session", "transaction", "operation",
            "key", "distribution", "readproportion", "seed");
    private static final ObjectMapper JSON = new ObjectMapper();

    @Getter private final int histories;
    @Getter private final String variable;
    private final List<PlanSpec> specs = new ArrayList<>();
    private final String[] values;

    public PlanBatch(Properties config) {
        histories = Integer.parseInt(config.getProperty(Config.WORKLOAD_HISTORY, "1"));
        if (histories <= 0) throw new IllegalArgumentException("workload.history must be positive");
        variable = config.getProperty(Config.WORKLOAD_VARIABLE, "").trim();
        if (!variable.isEmpty() && !AXES.contains(variable)) {
            throw new IllegalArgumentException("Unsupported workload.variable: " + variable);
        }
        String key = "workload." + variable;
        if (!"seed".equals(variable)) PlanSpec.resolveSeed(config);
        if (variable.isEmpty()) {
            values = new String[]{"0"};
        } else {
            String raw = config.getProperty(key, "").trim();
            if (!raw.startsWith("[") || !raw.endsWith("]")) {
                throw new IllegalArgumentException("Expected a list for " + key);
            }
            values = raw.substring(1, raw.length() - 1).split(",", -1);
            for (int i = 0; i < values.length; i++) {
                String value = values[i].trim();
                if (value.length() >= 2 && value.startsWith("'") && value.endsWith("'")) {
                    value = value.substring(1, value.length() - 1);
                }
                if (value.isBlank()) throw new IllegalArgumentException("Empty value for " + key);
                values[i] = value;
            }
        }
        if ((long) histories * values.length > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Too many plans in batch");
        }
        for (String value : values) {
            var point = (Properties) config.clone();
            if (!variable.isEmpty()) point.setProperty(key, value);
            specs.add(PlanSpec.from(point));
        }
    }

    public int size() { return specs.size(); }
    public String value(int point) { return values[point]; }
    public PlanSpec spec(int point) { return specs.get(point); }

    public void saveAll(Path directory) throws IOException {
        Path parent = directory.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        Files.createDirectory(directory);
        for (int p = 0; p < size(); p++) {
            var generator = new GeneralGenerator(spec(p));
            for (int i = 0; i < histories; i++) {
                System.out.print(save(directory, p, generator.plan(i + 1)));
            }
        }
    }

    public static String filename(int point, ExecutionPlan plan) {
        return "point-" + (point + 1) + "-history-" + plan.historyIndex() + ".json";
    }

    public static String save(Path directory, int point, ExecutionPlan plan) throws IOException {
        Files.createDirectories(directory);
        String file = filename(point, plan);
        var entry = new LinkedHashMap<String, Object>();
        entry.put("file", file);
        entry.put("instance_id", plan.instanceId());
        if (plan.seed() != null) entry.put("seed", plan.seed());
        entry.put("history_index", plan.historyIndex());
        entry.put("plan_sha256", plan.save(directory.resolve(file)));
        String line = JSON.writeValueAsString(entry) + "\n";
        Files.writeString(directory.resolve("manifest.jsonl"), line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        return line;
    }
}
