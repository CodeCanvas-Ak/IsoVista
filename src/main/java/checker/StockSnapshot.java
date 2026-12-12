package checker;

import history.History;
import history.StockLevelHistory;
import history.StockLevelHistory.Event;

import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;

/** SI for the instrumented, repeated query. TPC-C itself does not require repeatable reads here. */
public final class StockSnapshot implements Checker<Long, Long> {
    public static final String NAME = "StockSnapshot";

    public StockSnapshot(Properties config) {}

    @Override public boolean supportsHistoryType(String type) { return StockLevelHistory.TYPE.equals(type); }
    @Override public String stockLimitation(StockLevelHistory history) { return null; }
    @Override public String counterexampleFormat() { return "none"; }
    @Override public Map<String, Long> getProfileInfo() { return Map.of(); }

    @Override
    public boolean verifyStockLevel(StockLevelHistory history, Path archive) {
        var expected = history.expected();
        return matches(expected, history.first()) && matches(expected, history.second());
    }

    private static boolean matches(Event expected, Event seen) {
        return expected.nextOrder.equals(seen.nextOrder) && expected.lines.equals(seen.lines)
                && expected.stocks.equals(seen.stocks) && expected.lowItems.equals(seen.lowItems)
                && expected.lowStock.equals(seen.lowStock);
    }

    @Override public boolean verify(History<Long, Long> history) { throw new UnsupportedOperationException(); }
    @Override public void outputDotFile(String path) { throw new exceptions.NotImplementedException(); }
}
