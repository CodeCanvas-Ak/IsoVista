package checker;

import history.History;
import history.RangeHistory;

import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

/** Exact SI oracle only for range-insert/v1. The first scan precedes the only writer. */
public final class RangeSnapshot implements Checker<Long, Long> {
    public static final String NAME = "RangeSnapshot";

    public RangeSnapshot(Properties config) {}

    @Override public boolean supportsHistoryType(String type) { return RangeHistory.TYPE.equals(type); }
    @Override public String rangeLimitation(RangeHistory history) { return null; }
    @Override public String counterexampleFormat() { return "none"; }
    @Override public Map<String, Long> getProfileInfo() { return Map.of(); }

    @Override
    public boolean verifyRange(RangeHistory history, Path archive) {
        var expected = history.initialMatches();
        return history.first().rows.equals(expected) && history.second().rows.equals(expected);
    }

    @Override public boolean verify(History<Long, Long> history) { throw new UnsupportedOperationException(); }
    @Override public void outputDotFile(String path) { throw new exceptions.NotImplementedException(); }
}
