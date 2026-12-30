package util;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

public class utils {
    private static final Path PROC = Path.of("/proc");
    private static final boolean HAS_PROC = Files.isDirectory(PROC);

    /** Resident set size in kilobytes (same unit as `ps -o rss=`). Returns 0 for dead/unreadable PIDs. */
    public static long getProcessMemoryUsage(long pid) {
        if (pid <= 0) return 0L;
        if (HAS_PROC) {
            Long kb = readStatusRssKb(pid);
            if (kb != null) return kb;
        }
        String line = queryPsLine(pid, "rss=");
        if (line == null || line.isBlank()) return 0L;
        try {
            return Long.parseLong(line.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    public static double getProcessCPUUsage(long pid) {
        if (pid <= 0) return 0;
        String output = queryPsOutput(pid, "%cpu");
        if (output == null) return 0;
        for (String line : output.split("\\r?\\n")) {
            if (line.contains("%CPU") || line.isBlank()) continue;
            try {
                return Double.parseDouble(line.trim()) / Runtime.getRuntime().availableProcessors();
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return 0;
    }

    private static Long readStatusRssKb(long pid) {
        Path status = PROC.resolve(Long.toString(pid)).resolve("status");
        if (!Files.isRegularFile(status)) return 0L;
        try (BufferedReader reader = Files.newBufferedReader(status, StandardCharsets.US_ASCII)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("VmRSS:")) {
                    String[] tokens = line.trim().split("\\s+");
                    return tokens.length >= 2 ? Long.parseLong(tokens[1]) : 0L;
                }
            }
            return 0L;
        } catch (IOException | NumberFormatException | SecurityException e) {
            return null;
        }
    }

    private static String queryPsLine(long pid, String field) {
        String output = queryPsOutput(pid, field);
        if (output == null) return null;
        int end = output.indexOf('\n');
        String first = end >= 0 ? output.substring(0, end) : output;
        return first.isBlank() ? null : first.trim();
    }

    private static String queryPsOutput(long pid, String field) {
        Process process = null;
        try {
            process = new ProcessBuilder("ps", "-p", Long.toString(pid), "-o", field)
                    .redirectErrorStream(true).start();
            String output;
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                StringBuilder builder = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    builder.append(line).append('\n');
                }
                output = builder.toString();
            }
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            return process.exitValue() == 0 ? output : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
