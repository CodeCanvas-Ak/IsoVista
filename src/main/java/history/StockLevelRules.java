package history;

import history.StockLevelHistory.Input;
import history.StockLevelHistory.Line;
import history.StockLevelHistory.Stock;

import java.util.ArrayList;
import java.util.List;

/** Shared Stock-Level reference rules used by both history checks and TPCC scenario plans. */
public final class StockLevelRules {
    private StockLevelRules() {}

    public static final int NEXT_ORDER = 3021;

    public static List<Line> lines(Input input) {
        int w = input.getWarehouse(), d = input.getDistrict();
        var rows = new ArrayList<Line>();
        // Decoys on both sides of the order window and in another district and warehouse.
        rows.add(new Line(w, d, NEXT_ORDER - 21, 1, 31, w));
        for (int order = NEXT_ORDER - 20; order < NEXT_ORDER; order++) {
            for (int n = 1; n <= 5; n++) {
                int item = 20 + n;
                if (n == 1 && order == NEXT_ORDER - 20) item = 11;
                if (n == 1 && order == NEXT_ORDER - 1) item = 12;
                rows.add(new Line(w, d, order, n, item, item == 11 ? w + 1 : w));
            }
        }
        rows.add(new Line(w, d, NEXT_ORDER, 1, 32, w));
        rows.add(new Line(w, d == 10 ? 1 : d + 1, NEXT_ORDER - 1, 1, 33, w));
        rows.add(new Line(w + 1, d, NEXT_ORDER - 1, 1, 34, w + 1));
        rows.sort(Line.ORDER);
        return List.copyOf(rows);
    }

    public static List<Stock> stocks(Input input) {
        int w = input.getWarehouse();
        return List.of(new Stock(w, 11, 14, 0), new Stock(w, 12, 15, 0),
                new Stock(w, 21, 11, 0), new Stock(w, 22, 20, 0), new Stock(w, 23, 21, 0),
                new Stock(w, 24, 22, 0), new Stock(w, 25, 23, 0), new Stock(w, 31, 12, 0),
                new Stock(w, 32, 12, 0), new Stock(w, 33, 12, 0), new Stock(w, 34, 12, 0),
                new Stock(w + 1, 11, 50, 0), new Stock(w + 1, 34, 12, 0));
    }
}
