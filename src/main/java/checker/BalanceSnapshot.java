package checker;

import history.History;
import history.BalanceHistory;

import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

/** Exact SI oracle only for smallbank-balance/v1. The first read precedes the only writer. */
public final class BalanceSnapshot implements Checker<Long, Long> {
    public static final String NAME = "BalanceSnapshot";

    public BalanceSnapshot(Properties config) {}

    @Override public boolean supportsHistoryType(String type) { return BalanceHistory.TYPE.equals(type); }
    @Override public String balanceLimitation(BalanceHistory history) { return null; }
    @Override public String counterexampleFormat() { return "none"; }
    @Override public Map<String, Long> getProfileInfo() { return Map.of(); }

    @Override
    public boolean verifyBalance(BalanceHistory history, Path archive) {
        return history.matchesSnapshot();
    }

    @Override public boolean verify(History<Long, Long> history) { throw new UnsupportedOperationException(); }
    @Override public void outputDotFile(String path) { throw new exceptions.NotImplementedException(); }
}
