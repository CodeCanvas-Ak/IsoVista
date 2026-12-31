package run;

import checker.CheckerCatalog;
import config.Config;
import generator.ExecutionPlan;
import generator.PredicatePlan;
import generator.general.PlanBatch;
import org.slf4j.LoggerFactory;
import util.HistoryFingerprint;
import workload.PredicateType;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/** Stage 1: plan or import preparation (checker selection, batch spec and frozen source snapshot). */
public final class RunPreparer {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger("Main");

    /** Immutable context produced by preparation and passed to later stages. */
    public record PreparedRun(RunConfig config, PlanBatch batch, List<CheckerCatalog.Entry> checkers,
                              Path historySource, String historySourceSha256,
                              int historyNum, int nBatch, String historyType) {
    }

    public PreparedRun prepare(RunConfig base, ExecutionPlan replay, Path currentDirectory) {
        Properties working = base.copyProperties();
        List<CheckerCatalog.Entry> checkerIsoList = new ArrayList<>();
        if (!base.isCollectOnly()) {
            for (String name : base.getCheckerSelections()) {
                checkerIsoList.add(CheckerCatalog.require(name));
            }
            CheckerCatalog.validateStartupBindings();
        }

        boolean skipGeneration = base.isSkipGeneration();
        String historyType = base.getHistoryType();
        if (!skipGeneration && replay == null && PredicateType.handles(historyType)) {
            throw new IllegalArgumentException("Use --execute-plan with a predicate plan");
        }
        PlanBatch batch = skipGeneration || replay != null ? null : new PlanBatch(working);
        if (!skipGeneration && "ycsb".equalsIgnoreCase(working.getProperty(Config.WORKLOAD_TYPE))
                && "POSTGRES".equalsIgnoreCase(working.getProperty(Config.DB_TYPE))) {
            throw new IllegalArgumentException("YCSB requires preloaded keys. Use POSTGRES-SAVE instead of POSTGRES");
        }
        int historyNum = batch == null ? 1 : batch.getHistories();
        if (skipGeneration) {
            LOG.info("Skip workload generation");
            working.setProperty(Config.DB_TYPE, "NONE");
            working.setProperty(Config.DB_ISOLATION, "NONE");
            working.setProperty(Config.WORKLOAD_HISTORY, "1");
            working.setProperty(Config.WORKLOAD_VARIABLE, "");
        }
        historyType = RunArtifacts.readHistoryType(working);
        if (!skipGeneration && !(replay instanceof PredicatePlan) && !"text".equals(historyType)) {
            throw new IllegalArgumentException("Register plans require history.type=text");
        }
        Path historySource = skipGeneration ? RunArtifacts.snapshotHistory(working, currentDirectory) : null;
        String historySourceSha256 = historySource == null ? null : HistoryFingerprint.sha256(historySource);
        int nBatch = batch == null ? 1 : batch.size();
        RunConfig preparedConfig = base.withOverrides(working);
        return new PreparedRun(preparedConfig, batch, List.copyOf(checkerIsoList),
                historySource, historySourceSha256, historyNum, nBatch, historyType);
    }
}
