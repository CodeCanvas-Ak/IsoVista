import checker.CheckerCatalog;
import collector.Collector;
import collector.CollectorRegistry;
import collector.DutyCollector;
import config.Config;
import generator.ExecutionPlan;
import generator.PredicatePlan;
import generator.general.PlanBatch;
import generator.literature.DutyPlan;
import generator.smallbank.SmallBankPlan;
import history.History;
import org.apache.commons.io.FileUtils;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import run.RunArtifacts;
import run.RunConfig;
import run.RunOrchestrator;
import util.BuildInfo;
import util.RuntimeInfoRecorder;
import util.RuntimeStageRecorder;
import checker.result.CheckerResult;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Callable;

@Command(name = "DBTest", mixinStandardHelpOptions = true, versionProvider = Main.VersionProvider.class, description = "Test database isolation level.")
public class Main implements Callable<Integer> {

    public static class VersionProvider implements CommandLine.IVersionProvider {
        @Override
        public String[] getVersion() {
            return new String[]{"DBTest " + BuildInfo.version()};
        }
    }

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
    @lombok.SneakyThrows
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
            System.out.println(ExecutionPlan.load(loadPlan, expectedHash).summary());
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

    @lombok.SneakyThrows
    private void run(Properties config, ExecutionPlan replay) {
        var log = LoggerFactory.getLogger(Main.class);
        log.info("DBTest start");
        var startedAt = java.time.Instant.now();
        Map<String, Class<? extends Collector>> collectors = CollectorRegistry.byName();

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
        RunArtifacts.preservePreviousArtifacts(currentDirectory);
        try {
            RuntimeInfoRecorder.start();
            RuntimeStageRecorder.createCSV();
            RunConfig experiment = RunConfig.from(config, collectOnly, schedule, noTrace);
            new RunOrchestrator().run(experiment, replay, collector, currentDirectory, startedAt, configFile != null);
        } finally {
            RunArtifacts.stopRecording();
        }
    }

    @lombok.SneakyThrows
    static void writeBugMetadata(Path bugDir, CheckerResult result, String counterexample, String historySha256) {
        RunArtifacts.writeBugMetadata(bugDir, result, counterexample, historySha256);
    }

    static History loadHistory(Properties config) {
        return RunArtifacts.loadHistory(config);
    }

    @lombok.SneakyThrows
    static Path snapshotHistory(Properties config, Path directory) {
        return RunArtifacts.snapshotHistory(config, directory);
    }

    @lombok.SneakyThrows
    static void outputBugHistory(History history, Properties config, Path bugDir) {
        RunArtifacts.outputBugHistory(history, config, bugDir);
    }

    @lombok.SneakyThrows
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
