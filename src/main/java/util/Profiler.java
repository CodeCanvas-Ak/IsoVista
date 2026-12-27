package util;

import config.Config;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.tuple.Pair;

import java.io.File;
import java.io.FileWriter;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;
import java.util.stream.Collectors;

@Slf4j
public class Profiler {

    // global vars
    private static final ThreadLocal<Profiler> profilers = ThreadLocal.withInitial(Profiler::new);

    // local vars
    private final HashMap<String, Long> startTime = new HashMap<>();
    private final HashMap<String, Long> totalTime = new HashMap<>();
    private final HashMap<String, Integer> counter = new HashMap<>();
    private final List<String> tags = new ArrayList<>();
    private final HashMap<String, Long> memory = new HashMap<>();

    // Each tick gets a new cell. Late samples cannot reach a later tick with the same name.
    private final HashMap<String, AtomicLong> activePeaks = new HashMap<>();
    private LongConsumer parentSamples = bytes -> {};
    private static final String timeUnit = "ms";
    private static final String memoryUnit = "KB";

    private void sampleHeap() {
        var runtime = Runtime.getRuntime();
        recordSample(runtime.totalMemory() - runtime.freeMemory());
    }

    private synchronized void recordSample(long bytes) {
        activePeaks.values().forEach(peak -> peak.accumulateAndGet(bytes, Math::max));
        parentSamples.accept(bytes);
    }

    public static void updateMemory(long bytes) {
        getInstance().recordSample(bytes);
    }

    /** Capture only the currently open ticks, before starting a process monitor. */
    public synchronized LongConsumer memorySampler() {
        var peaks = List.copyOf(activePeaks.values());
        var parent = parentSamples;
        return bytes -> {
            peaks.forEach(peak -> peak.accumulateAndGet(bytes, Math::max));
            parent.accept(bytes);
        };
    }

    /** Forward samples from a timeout worker without sharing its timers or maps. */
    public Runnable withMemorySampling(Runnable work) {
        var samples = memorySampler();
        return () -> {
            var worker = getInstance();
            var previous = worker.parentSamples;
            worker.parentSamples = samples;
            try {
                work.run();
            } finally {
                worker.parentSamples = previous;
            }
        };
    }

    public static Profiler getInstance() {
        return profilers.get();
    }

    private Profiler() {
    }

    public synchronized void clear() {
        startTime.clear();
        totalTime.clear();
        counter.clear();
        memory.clear();
        activePeaks.clear();
        tags.clear();
    }

    public synchronized void removeTag(String tag) {
        tags.remove(tag);
        startTime.remove(tag);
        totalTime.remove(tag);
        counter.remove(tag);
        memory.remove(tag);
        activePeaks.remove(tag);
    }

    public synchronized void startTick(String tag) {
        if (!counter.containsKey(tag)) {
            tags.add(tag);
            counter.put(tag, 0);
            totalTime.put(tag, 0L);
        }

        // if we haven't stopped this tick, stop it!!!
        if (startTime.containsKey(tag)) {
            endTick(tag);
        }

        // start the tick!
        startTime.put(tag, System.nanoTime());
        log.debug("Tag {} stat tick.", tag);
        activePeaks.put(tag, new AtomicLong());
        sampleHeap();
    }

    public synchronized long endTick(String tag) {
        if (startTime.containsKey(tag)) {
            long duration = (System.nanoTime() - startTime.get(tag)) / 1_000_000L;

            // update the counter, total_time and used memory
            totalTime.put(tag, (totalTime.get(tag) + duration));
            counter.put(tag, (counter.get(tag) + 1));
            sampleHeap();
            memory.merge(tag, activePeaks.remove(tag).get(), Math::max);

            // rm the tick
            startTime.remove(tag);
            log.debug("Tag {} end tick after {} ms.", tag, duration);

            return duration;
        } else {
            // FIXME: shouldn't be here
            // but do nothing for now.
        }
        return 0;
    }

    public synchronized long getTotalTime(String tag) {
        if (totalTime.containsKey(tag)) {
            return totalTime.get(tag);
        } else {
            return 0;
        }
    }

    public synchronized long getAvgTime(String tag) {
        if (!counter.containsKey(tag) || counter.get(tag) == 0) {
            return 0;
        }
        return getTotalTime(tag) / counter.get(tag);
    }

    public synchronized int getCounter(String tag) {
        return counter.getOrDefault(tag, 0);
    }

    public synchronized long getMemory(String tag) {
        return memory.getOrDefault(tag, 0L);
    }

    public synchronized List<String> getTags() {
        return tags;
    }

    public synchronized Collection<Pair<String, Long>> getDurations() {
        return tags.stream().map(tag -> Pair.of(tag, totalTime.get(tag))).collect(Collectors.toList());
    }

    public synchronized Collection<Pair<String, Long>> getMemories() {
        return tags.stream().map(tag -> Pair.of(tag, memory.get(tag))).collect(Collectors.toList());
    }

    static String formatTime(Long timeMilliseconds, String unit) {
        double[] scales = { 1, 1000, 1000 * 60, 1000 * 60 * 60 };
        String[] units = { "ms", "s", "min", "hour" };

        for (int i = 0; i < units.length; ++i) {
            if (units[i].equals(unit)) {
                return String.format("%.2f", timeMilliseconds / scales[i]);
            }
        }
        throw new Error("Unknown unit.");
    }

    static String formatMemory(Long memoryBytes, String unit) {
        double[] scales = { 1, 1024, 1024 * 1024, 1024 * 1024 * 1024 };
        String[] units = { "B", "KB", "MB", "GB" };

        for (int i = 0; i < units.length; ++i) {
            if (units[i].equals(unit)) {
                return String.format("%.2f", memoryBytes / scales[i]);
            }
        }
        throw new Error("Unknown unit.");
    }

    @SneakyThrows
    public static void createCSV(String variable, List<String> checkerIsolationList, List<String> stages) {
        for (var checkerIsolation : checkerIsolationList) {
            String csvPath = Paths.get(Config.DEFAULT_CURRENT_PATH, ConfigParser.getCheckerIsolationAbbreviation(checkerIsolation) + "-profile.csv").toString();
            File file = new File(csvPath);
            if (file.exists()) {
                continue;
            }
            FileWriter csvWriter = new FileWriter(file, true);
            String stagesString = String.join(",", stages);
            csvWriter.write(String.format("%s,time(%s),memory(%s),%s\n", variable, timeUnit, memoryUnit, stagesString));
            csvWriter.close();
        }
    }

    @SneakyThrows
    public static void appendToCSV(String value, long time, long memory, String checkerIsolation, List<Long> stageTimeList) {
        // append a line to a csv file
        String csvPath = Paths.get(Config.DEFAULT_CURRENT_PATH, ConfigParser.getCheckerIsolationAbbreviation(checkerIsolation) + "-profile.csv").toString();
        File file = new File(csvPath);
        FileWriter csvWriter = new FileWriter(file, true);
        String stageTimeString = stageTimeList.stream()
                                .map(Object::toString)
                                .collect(Collectors.joining(","));
        csvWriter.write(String.format("%s,%s,%s,%s\n", value, formatTime(time, timeUnit), formatMemory(memory, memoryUnit), stageTimeString));
        csvWriter.close();
    }
}
