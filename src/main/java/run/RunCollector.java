package run;

import collector.Capture;
import collector.Collector;
import config.Config;
import generator.ExecutionPlan;
import generator.general.GeneralGenerator;
import generator.general.PlanBatch;
import generator.smallbank.SmallBankPlan;
import history.History;
import history.PredicateHistory;
import lombok.SneakyThrows;
import org.slf4j.LoggerFactory;
import util.HistoryFingerprint;
import util.RuntimeStageRecorder;
import workload.PredicateType;

import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

/** Stage 2: collection and freezing (produces immutable history input plus content fingerprint). */
public final class RunCollector {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger("Main");

    /** One frozen history input with its verified fingerprint and scoped verification config. */
    public static final class CapturedInput {
        private final History history;
        private final PredicateHistory<?> predicate;
        private final Path predicateSource;
        private final String historySha256;
        private final Properties verificationConfig;

        CapturedInput(History history, PredicateHistory<?> predicate, Path predicateSource,
                      String historySha256, Properties verificationConfig) {
            this.history = history;
            this.predicate = predicate;
            this.predicateSource = predicateSource;
            this.historySha256 = historySha256;
            this.verificationConfig = verificationConfig;
        }

        public History getHistory() {
            return history;
        }

        public PredicateHistory<?> getPredicate() {
            return predicate;
        }

        public Path getPredicateSource() {
            return predicateSource;
        }

        public String getHistorySha256() {
            return historySha256;
        }

        /** Independent view of verification parameters; the frozen input itself never changes. */
        public Properties copyVerificationConfig() {
            Properties copy = new Properties();
            copy.putAll(verificationConfig);
            return copy;
        }
    }

    @SneakyThrows
    public CapturedInput captureOrImport(RunPreparer.PreparedRun prepared, int point, int i,
                                         Properties pointConfig, Class<? extends Collector> collectorClass,
                                         ExecutionPlan replay, Path currentDirectory, RunRecord runRecord) {
        Properties verificationConfig = (Properties) pointConfig.clone();
        verificationConfig.setProperty(Config.HISTORY_TYPE, prepared.historyType());
        if (prepared.historySource() != null) {
            verificationConfig.setProperty(Config.HISTORY_PATH, prepared.historySource().toString());
        }
        History history = null;
        PredicateHistory<?> predicate = null;
        Path predicateSource = null;
        String historySha256;
        String historyType = prepared.historyType();
        boolean skipGeneration = prepared.config().isSkipGeneration();

        if (PredicateType.handles(historyType)) {
            predicateSource = prepared.historySource();
            if (!skipGeneration) {
                RuntimeStageRecorder.updateStage("Predicate Collection");
                PlanBatch.save(currentDirectory.resolve("plans"), point, replay);
                String file = "plans/" + PlanBatch.filename(point, replay);
                var record = PredicateType.collect(currentDirectory, pointConfig, (generator.PredicatePlan) replay, file);
                runRecord.getCaptures().add(record);
                predicateSource = currentDirectory.resolve((String) record.get("history_path"));
            }
            predicate = PredicateType.load(historyType, predicateSource);
            historySha256 = HistoryFingerprint.sha256(predicateSource);
            if (predicate.incompleteReason() == null) {
                writePredicateDifference(currentDirectory, predicate);
            }
        } else if (!skipGeneration) {
            LOG.info("Prepare transaction plan {} of {}", i + 1 + prepared.historyNum() * point,
                    prepared.historyNum() * prepared.nBatch());
            RuntimeStageRecorder.updateStage("History Collection");
            var plan = replay != null ? replay : new GeneralGenerator(prepared.batch().spec(point)).plan(i + 1);
            PlanBatch.save(currentDirectory.resolve("plans"), point, plan);
            var pending = ((ExecutionPlan.Registers) plan).newHistory();
            String id = "capture-" + (1 + i + prepared.historyNum() * point);
            String file = "plans/" + PlanBatch.filename(point, plan);
            String hash = HistoryFingerprint.sha256(currentDirectory.resolve(file));
            try (var capture = new Capture(currentDirectory, id, file, hash, pointConfig, pending,
                    prepared.config().getSchedule(), !prepared.config().isNoTrace())) {
                var instance = collectorClass.getDeclaredConstructor(Properties.class).newInstance(pointConfig);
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
            history = RunArtifacts.loadHistory(verificationConfig);
            // Source EDN includes events the in-memory model cannot reconstruct.
            historySha256 = "elle".equals(historyType) ? prepared.historySourceSha256()
                    : HistoryFingerprint.ofHistory(history, historyType);
        }
        LOG.info("History sha256: {}", historySha256);
        return new CapturedInput(history, predicate, predicateSource, historySha256, verificationConfig);
    }

    private static void writePredicateDifference(Path currentDirectory, PredicateHistory<?> predicate)
            throws java.io.IOException {
        if (predicate == null) {
            return;
        }
        PredicateHistory.JSON.writerWithDefaultPrettyPrinter()
                .writeValue(currentDirectory.resolve(predicate.diffFile()).toFile(), predicate.difference());
    }
}
