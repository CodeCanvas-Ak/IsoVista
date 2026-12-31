package generator.literature;

import generator.PredicatePlan;
import history.DutyHistory;
import history.DutyHistory.Input;
import util.HistoryFingerprint;

import java.io.IOException;

public final class DutyPlan implements PredicatePlan {
    public static final String TEMPLATE = "doctor-duty/v1";

    private static class Document {
        public String template;
        public Input input;
    }

    private final Document data;
    private final byte[] input;

    private DutyPlan(Document data, byte[] input) {
        this.data = data;
        this.input = input.clone();
    }

    public static DutyPlan parse(byte[] bytes) throws IOException {
        var p = DutyHistory.JSON.readValue(bytes, Document.class);
        if (p == null || !TEMPLATE.equals(p.template) || p.input == null || !p.input.valid()) {
            throw new IOException("Expected concurrent, staggered or serial with two or three doctors");
        }
        return new DutyPlan(p, bytes);
    }

    public Input input() { return data.input; }
    public String instanceId() { return HistoryFingerprint.sha256(input); }
    public byte[] bytes() { return input.clone(); }
    public String historyType() { return DutyHistory.TYPE; }
    public String workloadType() { return DutyHistory.TYPE; }

    /** Doctor-duty retries and deadlocks depend on the database strategy and runtime conflicts. */
    @Override
    public String attemptsSummary() { return "unknown"; }

    @Override
    public String retriesSummary() { return "unknown"; }
}
