package run;

import checker.CheckerCatalog;
import checker.result.CheckOutcome;
import checker.result.CheckRequest;
import checker.result.CheckerResult;
import checker.result.CheckerRunner;
import checker.result.IsolatedCheckerConfig;
import config.Config;
import lombok.SneakyThrows;
import org.slf4j.LoggerFactory;
import util.ConfigParser;
import util.Profiler;
import util.RuntimeStageRecorder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

/** Stage 3: checker orchestration over an already frozen input (never runs for collect-only). */
public final class CheckOrchestrator {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger("Main");

    @SneakyThrows
    public int verifyHistory(RunPreparer.PreparedRun prepared, RunCollector.CapturedInput input,
                             Path currentDirectory, List<CheckerResult> checkerResults,
                             Map<String, Map<String, Long>> profileInfo, int bugCount) {
        if (prepared.config().isCollectOnly()) {
            return bugCount;
        }
        Properties config = input.copyVerificationConfig();
        String historyType = prepared.historyType();
        long checkerTimeoutMs = prepared.config().getCheckerTimeoutMs();
        boolean enableProfile = prepared.config().isEnableProfile();
        Profiler profiler = Profiler.getInstance();

        for (var entry : prepared.checkers()) {
            var isolation = entry.getIsolation();
            Properties checkerConfig = IsolatedCheckerConfig.forChecker(config, isolation, historyType);
            String tag = entry.getChecker() + "-" + isolation;
            LOG.info("Start history verification using checker {}", tag);
            if (enableProfile) {
                profiler.startTick(tag);
            }
            RuntimeStageRecorder.updateStage(ConfigParser.getCheckerIsolationAbbreviation(entry.getConfig()) + " Verification");
            try (CheckOutcome outcome = CheckerRunner.runSelected(CheckRequest.builder()
                    .selectionKey(entry.getConfig())
                    .format(historyType)
                    .input(input.getPredicate() != null ? input.getPredicate() : input.getHistory())
                    .config(checkerConfig)
                    .historySha256(input.getHistorySha256())
                    .timeoutMs(checkerTimeoutMs)
                    .historySource(input.getPredicate() != null ? null : prepared.historySource())
                    .archive(currentDirectory)
                    .build())) {
                CheckerResult result = outcome.getResult();
                checkerResults.add(result);
                if (enableProfile) {
                    profiler.endTick(tag);
                    profileInfo.put(tag, result.getStagesMs());
                    System.gc();
                }
                switch (result.getStatus()) {
                    case REJECT:
                        LOG.info("FIND BUG!");
                        bugCount = archiveBug(prepared, input, result, checkerConfig, currentDirectory, bugCount, outcome);
                        break;
                    case ACCEPT:
                        LOG.info("NO BUG");
                        break;
                    case SKIPPED:
                        LOG.warn("SKIP checker {}: {}", tag, result.getSkippedReason());
                        break;
                    default:
                        LOG.warn("Checker {} ended with status {}: {}", tag, result.getStatus(), result.getError());
                }
            }
            RuntimeStageRecorder.advanceProgress(1);
        }
        return bugCount;
    }

    @SneakyThrows
    private static int archiveBug(RunPreparer.PreparedRun prepared, RunCollector.CapturedInput input,
                                  CheckerResult result, Properties checkerConfig, Path currentDirectory,
                                  int bugCount, CheckOutcome outcome) {
        int next = bugCount + 1;
        var bugDir = currentDirectory.resolve("bug_" + bugCount);
        try {
            Files.createDirectories(bugDir);
        } catch (IOException e) {
            throw new RuntimeException("Failed to create bug directory " + bugDir, e);
        }
        String counterexample;
        var predicate = input.getPredicate();
        if (predicate != null) {
            Files.copy(input.getPredicateSource(), bugDir.resolve("bug_hist.json"));
            Files.copy(currentDirectory.resolve(predicate.diffFile()), bugDir.resolve(predicate.diffFile()));
            if ("none".equals(result.getCounterexampleFormat())) {
                counterexample = null;
                result.setCounterexampleNote("See " + predicate.diffFile() + " for complete row-set differences");
            } else {
                counterexample = outcome.archiveCounterexample(bugDir);
            }
        } else {
            RunArtifacts.outputBugHistory(input.getHistory(), checkerConfig, bugDir);
            counterexample = outcome.archiveCounterexample(bugDir);
        }
        RunArtifacts.writeBugMetadata(bugDir, result, counterexample, input.getHistorySha256());
        return next;
    }

    /** Writes point-level profiler CSV rows, preserving original profiler tag/CSV layout. */
    public void writePointProfile(List<CheckerCatalog.Entry> checkerIsoList, Map<String, Map<String, Long>> profileInfo,
                                  String variable, String value) {
        Profiler profiler = Profiler.getInstance();
        List<String> stages = profileInfo.values().stream()
                .map(Map::keySet)
                .flatMap(Set::stream)
                .distinct()
                .collect(Collectors.toList());
        Profiler.createCSV(variable, checkerIsoList.stream().map(CheckerCatalog.Entry::getConfig).collect(Collectors.toList()), stages);
        for (var entry : checkerIsoList) {
            String checkerIsolation = entry.getChecker() + "-" + entry.getIsolation();
            long avgTime = profiler.getAvgTime(checkerIsolation);
            long maxMemory = profiler.getMemory(checkerIsolation);
            Map<String, Long> profileMap = profileInfo.getOrDefault(checkerIsolation, new HashMap<>());
            List<Long> stageTimeList = new ArrayList<>();
            stages.forEach(stage -> stageTimeList.add(profileMap.getOrDefault(stage, 0L)));
            Profiler.appendToCSV(value, avgTime, maxMemory, entry.getConfig(), stageTimeList);
            profiler.removeTag(checkerIsolation);
        }
    }
}
