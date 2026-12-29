package checker;

import history.History;
import history.ScanHistory;

import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

/** Exact SI oracle for the supported scan schedules. The first scan precedes all writes. */
public final class ScanSnapshot implements Checker<Long, Long> {
    public static final String NAME = "ScanSnapshot";

    public ScanSnapshot(Properties config) {}

    @Override public boolean supportsHistoryType(String type) { return ScanHistory.TYPE.equals(type); }
    @Override public String scanLimitation(ScanHistory history) { return null; }
    @Override public String counterexampleFormat() { return "none"; }
    @Override public Map<String, Long> getProfileInfo() { return Map.of(); }

    @Override
    public boolean verifyScan(ScanHistory history, Path archive) {
        var expected = history.snapshot();
        return (!history.interleaved() || history.probes().stream().allMatch(e -> e.rows.equals(expected)))
                && history.first().rows.equals(expected) && history.second().rows.equals(expected)
                && (!history.mutation() || history.third().rows.equals(expected));
    }

    @Override public boolean verify(History<Long, Long> history) { throw new UnsupportedOperationException(); }
    @Override public void outputDotFile(String path) { throw new exceptions.NotImplementedException(); }
}
