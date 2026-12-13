package generator.ycsb;

import generator.PredicatePlan;
import history.ScanHistory;
import history.ScanHistory.Query;
import history.ScanHistory.Row;
import util.HistoryFingerprint;

import java.io.IOException;
import java.util.List;

public final class ScanPlan implements PredicatePlan {
    public static final String TEMPLATE = "ycsb-scan/v1";

    private static class Document {
        public String template;
        public List<Row> initial;
        public Query query;
        public Row insert;
    }

    private final Document data;
    private final byte[] input;

    private ScanPlan(Document data, byte[] input) {
        this.data = data;
        this.input = input.clone();
    }

    public static ScanPlan parse(byte[] bytes) throws IOException {
        var p = ScanHistory.JSON.readValue(bytes, Document.class);
        if (p == null || !TEMPLATE.equals(p.template) || p.query == null || !p.query.valid()
                || !ScanHistory.validSetup(p.initial, p.insert)) {
            throw new IOException("Expected an ascending bounded scan, sorted unique user keys and a fresh insert");
        }
        return new ScanPlan(p, bytes);
    }

    public List<Row> initial() { return List.copyOf(data.initial); }
    public Query query() { return data.query; }
    public Row insert() { return data.insert; }
    public String instanceId() { return HistoryFingerprint.sha256(input); }
    public byte[] bytes() { return input.clone(); }
    public String historyType() { return ScanHistory.TYPE; }
    public String workloadType() { return ScanHistory.TYPE; }
}
