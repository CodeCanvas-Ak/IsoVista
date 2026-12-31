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

    public static final String MUTATION = "ycsb-scan/v3";

    public static final String RETRY = "ycsb-scan/v4";

    public static final String INTERLEAVED = "ycsb-scan/v5";

    public static boolean supports(String template) {
        return TEMPLATE.equals(template) || DUAL.equals(template) || MUTATION.equals(template) || RETRY.equals(template)
                || INTERLEAVED.equals(template);
    }

    private static class Document {
        public String template;
        public List<Row> initial;
        public Query query;
        public Row insert;
        public Row secondInsert;
        public Long minField0;
        public Row update;
        public Row delete;
        public String commitOrder;
        public ScanHistory.Timing timing;

        boolean validWrites() {
            if (INTERLEAVED.equals(template)) {
                return timing != null && timing.valid() && "DBC".equals(commitOrder)
                        && minField0 != null && secondInsert == null && ScanHistory.validSetup(initial, insert)
                        && ScanHistory.validRetry(initial, update, delete);
            }
            if (timing != null) return false;
            if (RETRY.equals(template)) {
                return insert == null && secondInsert == null && minField0 != null && "BC".equals(commitOrder)
                        && ScanHistory.validRetry(initial, update, delete);
            }
            if (MUTATION.equals(template)) {
                return insert == null && secondInsert == null && minField0 != null
                        && ("BC".equals(commitOrder) || "CB".equals(commitOrder))
                        && ScanHistory.validMutation(initial, update, delete);
            }
            if (update != null || delete != null || commitOrder != null || !ScanHistory.validSetup(initial, insert)) return false;
            if (TEMPLATE.equals(template)) return minField0 == null && secondInsert == null;
            return minField0 != null && ScanHistory.validSetup(initial, secondInsert)
                    && !insert.getKey().equals(secondInsert.getKey());
        }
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
                || !p.validWrites()) {
            throw new IOException("Expected an ascending bounded scan, sorted unique user keys and writes matching the template");
        }
        return new ScanPlan(p, bytes);
    }

    public List<Row> initial() { return List.copyOf(data.initial); }
    public Query query() { return data.query; }
    public Row insert() { return data.insert; }
    public Row secondInsert() { return data.secondInsert; }
    public Long minField0() { return data.minField0; }
    public Row update() { return data.update; }
    public Row delete() { return data.delete; }
    public String commitOrder() { return data.commitOrder; }
    public boolean retry() { return data.timing != null || RETRY.equals(data.template); }
    public ScanHistory.Timing timing() { return data.timing; }
    public int sessionCount() { return data.timing != null ? 4 : TEMPLATE.equals(data.template) ? 2 : 3; }

    /** Matches ScanCollector schedule/retryDelete: A, B (and D) commit once; C retries after lock-timeout rollbacks. */
    @Override
    public String attemptsSummary() {
        if (!retry()) {
            return Integer.toString(sessionCount());
        }
        int failures = data.timing == null ? 1 : data.timing.getRollbackCount();
        // Total attempts = non-retried non-C actors (2 for v4: A,B; 3 for v5: A,B,D) + C attempts (failures + 1).
        int otherActors = data.timing != null ? 3 : 2;
        return Integer.toString(otherActors + failures + 1);
    }

    @Override
    public String retriesSummary() {
        int failures = !retry() ? 0 : (data.timing == null ? 1 : data.timing.getRollbackCount());
        return Integer.toString(failures);
    }
    public String instanceId() { return HistoryFingerprint.sha256(input); }
    public byte[] bytes() { return input.clone(); }
    public String historyType() { return ScanHistory.TYPE; }
    public String workloadType() { return ScanHistory.TYPE; }
}
