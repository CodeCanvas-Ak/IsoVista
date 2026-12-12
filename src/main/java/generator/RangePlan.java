package generator;

import config.Config;
import history.RangeHistory;
import history.RangeHistory.Row;
import util.HistoryFingerprint;

import java.io.IOException;
import java.util.List;
import java.util.Properties;

public final class RangePlan implements ExecutionPlan {
    public static final String TEMPLATE = "range-insert/v1";

    private static class Document {
        public String template;
        public List<Row> initial;
        public Long lower, upper;
        public Row insert;
    }

    private final Document data;
    private final byte[] input;

    private RangePlan(Document data, byte[] input) {
        this.data = data;
        this.input = input.clone();
    }

    public static RangePlan parse(byte[] bytes) throws IOException {
        var p = RangeHistory.JSON.readValue(bytes, Document.class);
        if (p == null || !TEMPLATE.equals(p.template) || p.lower == null || p.upper == null
                || p.lower > p.upper || !RangeHistory.sorted(p.initial) || p.insert == null
                || p.initial.stream().anyMatch(r -> r.getId() == p.insert.getId())) {
            throw new IOException("Expected an inclusive range, sorted unique initial rows and a fresh insert");
        }
        return new RangePlan(p, bytes);
    }

    public List<Row> initial() { return List.copyOf(data.initial); }
    public long lower() { return data.lower; }
    public long upper() { return data.upper; }
    public Row insert() { return data.insert; }
    public String instanceId() { return HistoryFingerprint.sha256(input); }
    public int historyIndex() { return 1; }
    public Long seed() { return null; }
    public byte[] bytes() { return input.clone(); }

    public void applyTo(Properties config) {
        config.setProperty(Config.HISTORY_TYPE, RangeHistory.TYPE);
        config.setProperty(Config.WORKLOAD_TYPE, "range-insert");
        config.setProperty(Config.WORKLOAD_SESSION, "2");
        config.setProperty(Config.WORKLOAD_TRANSACTION, "1");
        for (String key : List.of(Config.WORKLOAD_KEY, Config.WORKLOAD_OPERATION, Config.WORKLOAD_DISTRIBUTION,
                Config.WORKLOAD_SEED, Config.WORKLOAD_READ_PROPORTION)) config.remove(key);
    }
}
