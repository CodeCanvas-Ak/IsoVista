package checker;

import history.History;
import history.TimelineHistory;

import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

/** Exact SI oracle only for twitter-timeline/v1. The first read precedes the only writer. */
public final class TimelineSnapshot implements Checker<Long, Long> {
    public static final String NAME = "TimelineSnapshot";

    public TimelineSnapshot(Properties config) {}

    @Override public boolean supportsHistoryType(String type) { return TimelineHistory.TYPE.equals(type); }
    @Override public String timelineLimitation(TimelineHistory history) { return null; }
    @Override public String counterexampleFormat() { return "none"; }
    @Override public Map<String, Long> getProfileInfo() { return Map.of(); }

    @Override
    public boolean verifyTimeline(TimelineHistory history, Path archive) {
        return history.matchesSnapshot();
    }

    @Override public boolean verify(History<Long, Long> history) { throw new UnsupportedOperationException(); }
    @Override public void outputDotFile(String path) { throw new exceptions.NotImplementedException(); }
}
