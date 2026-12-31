package run;

import checker.result.CheckerResult;
import config.Config;
import lombok.SneakyThrows;
import org.slf4j.LoggerFactory;
import util.BuildInfo;
import util.HistoryFingerprint;
import util.Profiler;
import util.RuntimeStageRecorder;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Properties;
import java.util.stream.Collectors;

/** Stage 4: archive and publish run artifacts (metadata.json is published last by serializer). */
public final class RunArchiver {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger("Main");

    @SneakyThrows
    public void publish(RunPreparer.PreparedRun prepared, Path currentDirectory, RunRecord runRecord,
                        List<CheckerResult> checkerResults, int bugCount, Instant startedAt,
                        boolean closeLogBeforeArchive) {
        RunConfig config = prepared.config();
        boolean enableProfile = config.isEnableProfile();
        Profiler profiler = Profiler.getInstance();
        if (enableProfile) {
            profiler.endTick("run_total_time");
            for (var tag : profiler.getTags()) {
                LOG.info("Tag {} run {} times", tag, profiler.getCounter(tag));
                LOG.info("Total time: {}ms", profiler.getTotalTime(tag));
                LOG.info("Avg time: {}ms", profiler.getAvgTime(tag));
                LOG.info("Max memory: {}B", profiler.getMemory(tag));
            }
        }

        RuntimeStageRecorder.updateStage("Archive");
        RuntimeStageRecorder.completeProgress();
        RunArtifacts.stopRecording();

        Properties archivedConfig = config.copyProperties();
        if (prepared.historySource() != null) {
            archivedConfig.setProperty(Config.HISTORY_PATH, prepared.historySource().getFileName().toString());
        } else {
            archivedConfig.remove(Config.HISTORY_PATH);
        }

        runRecord.setStartedAt(startedAt.toString());
        runRecord.setEndedAt(Instant.now().toString());
        runRecord.setCodeRevision(BuildInfo.revision());
        runRecord.setCodeVersion(BuildInfo.version());
        runRecord.setJarSha256(BuildInfo.jarSha256());
        runRecord.setConfigSha256(HistoryFingerprint.ofProperties(archivedConfig));
        runRecord.setHistoryType(prepared.historyType());
        runRecord.setHistoryPath(archivedConfig.getProperty(Config.HISTORY_PATH));
        List<String> hashes = runRecord.getCaptures().isEmpty()
                ? checkerResults.stream().map(CheckerResult::getHistorySha256).distinct().collect(Collectors.toList())
                : runRecord.getCaptures().stream().map(row -> (String) row.get("history_sha256")).distinct().collect(Collectors.toList());
        runRecord.setHistorySha256(hashes.isEmpty() ? null : hashes.get(0));
        runRecord.setHistoryHashes(hashes);
        runRecord.setHistorySourceSha256(prepared.historySourceSha256());
        runRecord.setEnvironment(RunRecord.environment());
        runRecord.setCheckerResults(checkerResults);
        runRecord.setStatus(config.isCollectOnly() ? "collected" : "completed");

        if (closeLogBeforeArchive) {
            RunArtifacts.closeCliLog();
        }
        RuntimeDataSerializer.getInstance(config.getOutputPath(), config.getOutputRunId())
                .outputToPath(prepared.historyNum() * prepared.nBatch(), bugCount, archivedConfig, enableProfile,
                        currentDirectory, checkerResults, runRecord);
    }
}
