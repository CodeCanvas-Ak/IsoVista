package run;

import config.Config;
import util.ConfigParser;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;

/**
 * Immutable typed experiment parameters captured at entry from an independent configuration snapshot.
 * Fields never change during execution; legacy consumers obtain fresh independent copies via
 * {@link #copyProperties()}.
 */
public final class RunConfig {
    private final Properties properties;
    private final String databaseType;
    private final String historyType;
    private final boolean collectOnly;
    private final boolean skipGeneration;
    private final boolean enableProfile;
    private final boolean noTrace;
    private final Path schedule;
    private final long checkerTimeoutMs;
    private final String outputPath;
    private final String outputRunId;
    private final List<String> checkerSelections;

    private RunConfig(Properties snapshot, boolean collectOnly, Path schedule, boolean noTrace) {
        this.properties = copyOf(snapshot);
        this.collectOnly = collectOnly;
        this.schedule = schedule;
        this.noTrace = noTrace;
        this.databaseType = this.properties.getProperty(Config.DB_TYPE);
        this.historyType = this.properties.getProperty(Config.HISTORY_TYPE, Config.DEFAULT_HISTORY_TYPE)
                .toLowerCase(Locale.ROOT);
        this.skipGeneration = Boolean.parseBoolean(this.properties.getProperty(Config.WORKLOAD_SKIP_GENERATION));
        this.enableProfile = Boolean.parseBoolean(this.properties.getProperty(Config.PROFILER_ENABLE));
        String isolationStr = this.properties.getProperty(Config.CHECKER_ISOLATION);
        List<String> selections = new ArrayList<>();
        if (isolationStr != null && !collectOnly) {
            String[] names = isolationStr.startsWith("[")
                    ? ConfigParser.parseListString(isolationStr) : new String[]{isolationStr};
            selections.addAll(List.of(names));
        }
        this.checkerSelections = List.copyOf(selections);
        this.checkerTimeoutMs = collectOnly ? 0L
                : Long.parseLong(this.properties.getProperty(Config.CHECKER_TIMEOUT_MS, "0"));
        this.outputPath = this.properties.getProperty(Config.OUTPUT_PATH, Config.DEFAULT_OUTPUT_PATH);
        this.outputRunId = this.properties.getProperty(Config.OUTPUT_RUN_ID);
    }

    /** Builds an immutable snapshot; validates only entry-level presence of checker selection. */
    public static RunConfig from(Properties config, boolean collectOnly, Path schedule, boolean noTrace) {
        Objects.requireNonNull(config, "config must not be null");
        Properties snapshot = copyOf(config);
        if (!collectOnly && snapshot.getProperty(Config.CHECKER_ISOLATION) == null) {
            throw new IllegalArgumentException("Missing checker.isolation");
        }
        return new RunConfig(snapshot, collectOnly, schedule, noTrace);
    }

    /** Returns an independent mutable Properties copy for legacy collectors and helpers. */
    public Properties copyProperties() {
        return copyOf(properties);
    }

    /** Returns a new immutable snapshot derived from an updated property set. */
    public RunConfig withOverrides(Properties updated) {
        return from(updated, collectOnly, schedule, noTrace);
    }

    private static Properties copyOf(Properties source) {
        Properties copy = new Properties();
        copy.putAll(source);
        return copy;
    }

    public String getDatabaseType() {
        return databaseType;
    }

    public String getHistoryType() {
        return historyType;
    }

    public boolean isCollectOnly() {
        return collectOnly;
    }

    public boolean isSkipGeneration() {
        return skipGeneration;
    }

    public boolean isEnableProfile() {
        return enableProfile;
    }

    public boolean isNoTrace() {
        return noTrace;
    }

    public Path getSchedule() {
        return schedule;
    }

    public long getCheckerTimeoutMs() {
        return checkerTimeoutMs;
    }

    public String getOutputPath() {
        return outputPath;
    }

    public String getOutputRunId() {
        return outputRunId;
    }

    public List<String> getCheckerSelections() {
        return checkerSelections;
    }
}
