package generator.twitter;

import generator.PredicatePlan;
import history.TimelineHistory;
import history.TimelineHistory.Input;
import util.HistoryFingerprint;

import java.io.IOException;

public final class TimelinePlan implements PredicatePlan {
    public static final String TEMPLATE = "twitter-timeline/v1";

    private static class Document {
        public String template;
        public Input input;
    }

    private final Document data;
    private final byte[] input;

    private TimelinePlan(Document data, byte[] input) {
        this.data = data;
        this.input = input.clone();
    }

    public static TimelinePlan parse(byte[] bytes) throws IOException {
        var p = TimelineHistory.JSON.readValue(bytes, Document.class);
        if (p == null || !TEMPLATE.equals(p.template) || p.input == null || !p.input.valid()) {
            throw new IOException("Expected split or joined and a valid timeline change for author 2 through 5");
        }
        return new TimelinePlan(p, bytes);
    }

    public Input input() { return data.input; }
    public String instanceId() { return HistoryFingerprint.sha256(input); }
    public byte[] bytes() { return input.clone(); }
    public String historyType() { return TimelineHistory.TYPE; }
    public String workloadType() { return TimelineHistory.TYPE; }
}
