package util;

import config.Config;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.FileWriter;
import java.nio.file.Path;
import java.nio.file.Paths;

@Slf4j
public class RuntimeStageRecorder {
    static final String ExportCSVPath = Paths.get(Config.DEFAULT_CURRENT_PATH, "runtime_stage.csv").toString();
    static FileWriter csvWriter;
    static String prevStage;
    private static RunProgress progress;

    @SneakyThrows
    public static void createCSV() {
        log.info("Create csv file: {}", ExportCSVPath);
        File file = new File(ExportCSVPath);
        file.createNewFile();
        csvWriter = new FileWriter(file, true);
        csvWriter.write("timestamp,stage\n");
        csvWriter.flush();
        synchronized (RuntimeStageRecorder.class) {
            if (progress == null) {
                progress = new RunProgress(Paths.get(Config.DEFAULT_CURRENT_PATH, "progress.json"));
                progress.onStage("Starting");
            }
        }
    }

    public static synchronized void configureProgress(Path progressFile, long totalUnits) {
        progress = new RunProgress(progressFile);
        progress.setProgressPlan(totalUnits);
    }

    @SneakyThrows
    public static synchronized void updateStage(String stage) {
        if (csvWriter == null) {
            createCSV();
        }
        ensureProgress().onStage(stage);
        if (stage.equals(prevStage)) {
            return;
        }
        var currentTimestamp = System.currentTimeMillis();
        csvWriter.write(currentTimestamp + "," + stage + "\n");
        csvWriter.flush();
        RuntimeStageRecorder.prevStage = stage;
    }

    public static synchronized void setProgressPlan(long totalUnits) {
        ensureProgress().setProgressPlan(totalUnits);
    }

    public static synchronized void advanceProgress(long deltaUnits) {
        ensureProgress().advanceProgress(deltaUnits);
    }

    public static synchronized void completeProgress() {
        ensureProgress().completeProgress();
    }

    private static RunProgress ensureProgress() {
        if (progress == null) {
            progress = new RunProgress(Paths.get(Config.DEFAULT_CURRENT_PATH, "progress.json"));
        }
        return progress;
    }

    @SneakyThrows
    public static void close() {
        if (csvWriter != null) {
            try {
                csvWriter.close();
            } finally {
                csvWriter = null;
                prevStage = null;
            }
        }
    }
}
