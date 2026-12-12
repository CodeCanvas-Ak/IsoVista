package generator.tpcc;

import generator.PredicatePlan;
import history.StockLevelHistory;
import history.StockLevelHistory.Input;
import history.StockLevelHistory.Stock;
import util.HistoryFingerprint;

import java.io.IOException;
import java.util.List;

public final class StockLevelPlan implements PredicatePlan {
    public static final String TEMPLATE = "tpcc-stock-level/v1";

    private static class Document {
        public String template;
        public Input input;
        public List<Stock> updates;
    }

    private final Input input;
    private final List<Stock> updates;
    private final byte[] bytes;

    private StockLevelPlan(Document plan, byte[] bytes) {
        this.input = plan.input;
        this.updates = List.copyOf(plan.updates);
        this.bytes = bytes.clone();
    }

    public static StockLevelPlan parse(byte[] bytes) throws IOException {
        var plan = StockLevelHistory.JSON.readValue(bytes, Document.class);
        if (plan == null || !TEMPLATE.equals(plan.template) || plan.input == null || !plan.input.valid()
                || !StockLevelHistory.validUpdates(TpccGenerator.stocks(plan.input), plan.updates)) {
            throw new IOException("Expected Stock-Level inputs and distinct version-1 updates to existing stocks");
        }
        return new StockLevelPlan(plan, bytes);
    }

    public Input input() { return input; }
    public List<Stock> updates() { return updates; }
    public String instanceId() { return HistoryFingerprint.sha256(bytes); }
    public byte[] bytes() { return bytes.clone(); }
    public String historyType() { return StockLevelHistory.TYPE; }
    public String workloadType() { return "tpcc-stock-level"; }
}
