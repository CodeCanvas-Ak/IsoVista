package generator.smallbank;

import generator.PredicatePlan;
import history.BalanceHistory;
import history.BalanceHistory.Input;
import util.HistoryFingerprint;

import java.io.IOException;

public final class BalancePlan implements PredicatePlan {
    public static final String TEMPLATE = "smallbank-balance/v1";

    private static class Document {
        public String template;
        public Input input;
    }

    private final Document data;
    private final byte[] input;

    private BalancePlan(Document data, byte[] input) {
        this.data = data;
        this.input = input.clone();
    }

    public static BalancePlan parse(byte[] bytes) throws IOException {
        var p = BalanceHistory.JSON.readValue(bytes, Document.class);
        if (p == null || !TEMPLATE.equals(p.template) || p.input == null || !p.input.valid()) {
            throw new IOException("Invalid SmallBank Balance input or Amalgamate participants");
        }
        return new BalancePlan(p, bytes);
    }

    public Input input() { return data.input; }
    public String instanceId() { return HistoryFingerprint.sha256(input); }
    public byte[] bytes() { return input.clone(); }
    public String historyType() { return BalanceHistory.TYPE; }
    public String workloadType() { return BalanceHistory.TYPE; }
}
