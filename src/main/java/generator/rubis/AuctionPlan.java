package generator.rubis;

import generator.PredicatePlan;
import history.AuctionHistory;
import history.AuctionHistory.Input;
import util.HistoryFingerprint;

import java.io.IOException;

public final class AuctionPlan implements PredicatePlan {
    public static final String TEMPLATE = "rubis-bid/v1";

    private static class Document {
        public String template;
        public Input input;
    }

    private final Document data;
    private final byte[] input;

    private AuctionPlan(Document data, byte[] input) {
        this.data = data;
        this.input = input.clone();
    }

    public static AuctionPlan parse(byte[] bytes) throws IOException {
        var p = AuctionHistory.JSON.readValue(bytes, Document.class);
        if (p == null || !TEMPLATE.equals(p.template) || p.input == null || !p.input.valid()) {
            throw new IOException("Expected split or joined, an existing auction and a fresh increasing bid ID");
        }
        return new AuctionPlan(p, bytes);
    }

    public Input input() { return data.input; }
    public String instanceId() { return HistoryFingerprint.sha256(input); }
    public byte[] bytes() { return input.clone(); }
    public String historyType() { return AuctionHistory.TYPE; }
    public String workloadType() { return AuctionHistory.TYPE; }
}
