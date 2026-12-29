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

    public static final String DUAL = "ycsb-scan/v2";

    public static boolean supports(String template) {
        return TEMPLATE.equals(template) || DUAL.equals(template);
    }

    private static class Document {
        public String template;
        public List<Row> initial;
        public Query query;
        public Row insert;
        public Row secondInsert;
        public Long minField0;
    }

    private final Document data;
    private final byte[] input;

    private ScanPlan(Document data, byte[] input) {
        this.data = data;
        this.input = input.clone();
    }

    public static ScanPlan parse(byte[] bytes) throws IOException {
        var p = ScanHistory.JSON.readValue(bytes, Document.class);
        if (p == null || !supports(p.template) || p.query == null || !p.query.valid()
                || !ScanHistory.validSetup(p.initial, p.insert)
                || (DUAL.equals(p.template)
                    ? p.minField0 == null || !ScanHistory.validSetup(p.initial, p.secondInsert)
                        || p.insert.getKey().equals(p.secondInsert.getKey())
                    : p.minField0 != null || p.secondInsert != null)) {
            throw new IOException("Expected an ascending bounded scan, sorted unique user keys and distinct fresh inserts matching the template");
        }
        return new ScanPlan(p, bytes);
    }

    public List<Row> initial() { return List.copyOf(data.initial); }
    public Query query() { return data.query; }
    public Row insert() { return data.insert; }
    public Row secondInsert() { return data.secondInsert; }
    public Long minField0() { return data.minField0; }
    public int sessionCount() { return data.secondInsert == null ? 2 : 3; }
    public String instanceId() { return HistoryFingerprint.sha256(input); }
    public byte[] bytes() { return input.clone(); }
    public String historyType() { return ScanHistory.TYPE; }
    public String workloadType() { return ScanHistory.TYPE; }
}
