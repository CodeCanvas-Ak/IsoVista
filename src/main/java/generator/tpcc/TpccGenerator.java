package generator.tpcc;

import history.StockLevelHistory.Input;
import history.StockLevelHistory.Line;
import history.StockLevelHistory.Stock;
import history.StockLevelRules;

import java.util.List;

/** Deterministic, reduced three-table fixture for tpcc-stock-level/v1. */
public final class TpccGenerator {
    private TpccGenerator() {}

    public static final int NEXT_ORDER = StockLevelRules.NEXT_ORDER;

    public static List<Line> lines(Input input) {
        return StockLevelRules.lines(input);
    }

    public static List<Stock> stocks(Input input) {
        return StockLevelRules.stocks(input);
    }
}
