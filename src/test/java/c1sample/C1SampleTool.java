package c1sample;

import history.History;
import history.Operation;
import history.loader.TextHistoryLoader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.TreeSet;

/**
 * Standalone reference tool used by the C1 sample adapter. This file holds the tool/algorithm
 * implementation, NOT the adapter wiring, so it is excluded from the C1 adapter line budget.
 *
 * Algorithm (exclusive key ownership): each key may be written by at most one committed
 * transaction. Writes the verdict and stage timings to result.properties and, on a violation,
 * writes a non-empty DOT conflict graph to conflict.dot. Exit code 0 means the tool produced a
 * valid verdict; non-zero exit codes indicate tool failure only.
 */
public final class C1SampleTool {
    private C1SampleTool() {}

    public static void main(String[] args) throws Exception {
        Path input = Path.of(args[0]);
        Path outDir = Path.of(args[1]);
        Files.createDirectories(outDir);
        long sleepMs = 0L;
        boolean failMode = false;
        for (int i = 2; i < args.length; i++) {
            if ("--sleep-ms".equals(args[i])) sleepMs = Long.parseLong(args[++i]);
            if ("--fail".equals(args[i])) failMode = true;
        }
        if (failMode) {
            System.err.println("C1SampleTool simulated crash");
            System.exit(3);
        }
        if (sleepMs > 0) {
            Thread.sleep(sleepMs);
        }

        long parseStart = System.nanoTime();
        History<Long, Long> history = new TextHistoryLoader().loadHistory(input.toString());
        long parseMs = (System.nanoTime() - parseStart) / 1_000_000L;

        long verifyStart = System.nanoTime();
        Map<Object, Object> ownerByKey = new HashMap<>();
        var edges = new TreeSet<String>();
        for (var transaction : history.getTransactions().values()) {
            if (!transaction.isSuccess()) continue;
            for (var op : transaction.getOps()) {
                if (op.getType() != Operation.Type.WRITE) continue;
                Object previous = ownerByKey.putIfAbsent(op.getKey(), transaction.getId());
                if (previous != null && !Objects.equals(previous, transaction.getId())) {
                    edges.add("\"T" + previous + "\" -> \"T" + transaction.getId() + "\" [label=\"ww\"];");
                }
            }
        }
        long verifyMs = (System.nanoTime() - verifyStart) / 1_000_000L;

        boolean ok = edges.isEmpty();
        Properties result = new Properties();
        result.setProperty("verdict", Boolean.toString(ok));
        result.setProperty("stage.tool_parse_ms", Long.toString(parseMs));
        result.setProperty("stage.tool_verify_ms", Long.toString(verifyMs));
        try (var out = Files.newOutputStream(outDir.resolve("result.properties"))) {
            result.store(out, "C1SampleTool result");
        }
        if (!ok) {
            StringBuilder dot = new StringBuilder("digraph C1Sample {\n");
            for (String edge : edges) {
                dot.append("  ").append(edge).append('\n');
            }
            dot.append("}\n");
            Files.writeString(outDir.resolve("conflict.dot"), dot.toString());
        }
        System.out.println("C1SampleTool verdict=" + ok + " edges=" + edges.size());
    }
}
