package run;

import checker.result.CheckerResult;
import collector.Collector;
import generator.ExecutionPlan;
import util.Profiler;
import util.RuntimeStageRecorder;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Coordinates a prepared run through four explicit stages:
 * preparation, collection and freezing, checker orchestration and archive publication.
 */
public final class RunOrchestrator {

    @lombok.SneakyThrows
    public void run(RunConfig baseConfig, ExecutionPlan replay, Class<? extends Collector> collectorClass,
                    Path currentDirectory, Instant startedAt, boolean closeLogBeforeArchive) {
        RuntimeStageRecorder.configureProgress(currentDirectory.resolve("progress.json"), 0L);
        RuntimeStageRecorder.updateStage("Preparation");
        RunPreparer.PreparedRun prepared = new RunPreparer().prepare(baseConfig, replay, currentDirectory);
        int checkerUnits = prepared.config().isCollectOnly() ? 0 : prepared.checkers().size();
        long totalUnits = (long) prepared.nBatch() * prepared.historyNum() * (1L + checkerUnits) + 1L;
        RuntimeStageRecorder.setProgressPlan(totalUnits);
        Profiler profiler = Profiler.getInstance();
        boolean enableProfile = prepared.config().isEnableProfile();
        if (enableProfile) {
            profiler.startTick("run_total_time");
        }

        RunRecord runRecord = new RunRecord();
        List<CheckerResult> checkerResults = new ArrayList<>();
        Map<String, Map<String, Long>> profileInfo = new HashMap<>();
        RunCollector collector = new RunCollector();
        CheckOrchestrator checks = new CheckOrchestrator();
        int bugCount = 0;

        for (int point = 0; point < prepared.nBatch(); point++) {
            Properties pointConfig = prepared.config().copyProperties();
            if (prepared.batch() != null) {
                prepared.batch().spec(point).applyTo(pointConfig);
            }
            for (int i = 0; i < prepared.historyNum(); i++) {
                RunCollector.CapturedInput captured = collector.captureOrImport(
                        prepared, point, i, pointConfig, collectorClass, replay, currentDirectory, runRecord);
                RuntimeStageRecorder.advanceProgress(1);
                bugCount = checks.verifyHistory(prepared, captured, currentDirectory, checkerResults, profileInfo, bugCount);
            }
            boolean scanning = prepared.batch() != null && !prepared.batch().getVariable().isEmpty();
            if (!prepared.config().isCollectOnly()) {
                checks.writePointProfile(prepared.checkers(), profileInfo,
                        scanning ? prepared.batch().getVariable() : null,
                        scanning ? prepared.batch().value(point) : "0");
            }
        }

        new RunArchiver().publish(prepared, currentDirectory, runRecord, checkerResults, bugCount,
                startedAt, closeLogBeforeArchive);
    }
}
