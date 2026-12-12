package history;

import com.fasterxml.jackson.annotation.JsonInclude;
import generator.tpcc.TpccGenerator;
import lombok.AllArgsConstructor;
import lombok.Value;

import java.beans.ConstructorProperties;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** Evidence for the fixed Stock-Level double read. Only STOCK is mutable. */
public final class StockLevelHistory extends PredicateHistory<StockLevelHistory.Event> {
    public static final String TYPE = "stock-level";
    public static final String FORMAT = "tpcc-stock-level-history/v1";

    @Value
    @AllArgsConstructor(onConstructor_ = @ConstructorProperties({"warehouse", "district", "threshold"}))
    public static class Input {
        int warehouse, district, threshold;

        public boolean valid() {
            return warehouse > 0 && warehouse < Integer.MAX_VALUE && district >= 1 && district <= 10
                    && threshold >= 10 && threshold <= 20;
        }
    }

    @Value
    @AllArgsConstructor(onConstructor_ = @ConstructorProperties({"warehouse", "district", "orderId", "number", "item", "supply"}))
    public static class Line {
        int warehouse, district, orderId, number, item, supply;
        public static final Comparator<Line> ORDER = Comparator.comparingInt(Line::getWarehouse)
                .thenComparingInt(Line::getDistrict).thenComparingInt(Line::getOrderId).thenComparingInt(Line::getNumber);
    }

    @Value
    @AllArgsConstructor(onConstructor_ = @ConstructorProperties({"warehouse", "item", "quantity", "version"}))
    public static class Stock {
        int warehouse, item, quantity, version;
        static final Comparator<Stock> ORDER = Comparator.comparingInt(Stock::getWarehouse).thenComparingInt(Stock::getItem);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Event {
        public String event;
        public Input input;
        public Integer nextOrder;
        public List<Line> lines;
        public List<Stock> stocks;
        public Integer lineCount, stockCount;
        public Boolean complete;
        public List<Integer> lowItems;
        public Integer lowStock;
        public List<Stock> updates;
        public Integer affected;

        public static Event named(String name) {
            var e = new Event();
            e.event = name;
            return e;
        }

        public static Event scan(String name, Input input, int next, List<Line> lines, List<Stock> stocks) {
            var e = named(name);
            e.input = input;
            e.nextOrder = next;
            e.lines = lines;
            e.stocks = stocks;
            e.lineCount = lines.size();
            e.stockCount = stocks.size();
            e.complete = true;
            return e;
        }

        private boolean validScan(boolean initial) {
            return Boolean.TRUE.equals(complete) && input != null && input.valid() && nextOrder != null
                    && ordered(lines, Line.ORDER) && Integer.valueOf(lines.size()).equals(lineCount)
                    && ordered(stocks, Stock.ORDER) && Integer.valueOf(stocks.size()).equals(stockCount)
                    && updates == null && affected == null
                    && (initial ? lowItems == null && lowStock == null :
                        lowStock != null && ordered(lowItems, Comparator.naturalOrder()));
        }

        private boolean noScan() {
            return input == null && nextOrder == null && lines == null && stocks == null && complete == null
                    && lineCount == null && stockCount == null && lowItems == null && lowStock == null;
        }
    }

    private static <T> boolean ordered(List<T> rows, Comparator<T> order) {
        if (rows == null || rows.stream().anyMatch(Objects::isNull)) return false;
        for (int i = 1; i < rows.size(); i++) if (order.compare(rows.get(i - 1), rows.get(i)) >= 0) return false;
        return true;
    }

    public static boolean validUpdates(List<Stock> initial, List<Stock> changes) {
        if (changes == null || changes.isEmpty() || !ordered(changes, Stock.ORDER)) return false;
        return changes.stream().allMatch(s -> s.version == 1 && s.quantity >= 0
                && initial.stream().anyMatch(row -> Stock.ORDER.compare(row, s) == 0));
    }

    public static StockLevelHistory load(Path path) throws IOException {
        var h = JSON.readValue(path.toFile(), StockLevelHistory.class);
        if (h == null || !FORMAT.equals(h.format)) throw new IOException("Unsupported Stock-Level history");
        return h;
    }

    public Event initial() { return events.get(0); }
    public Event first() { return events.get(1); }
    public Event second() { return events.get(4); }

    @Override public String diffFile() { return "stock_level_diff.json"; }

    @Override
    public String incompleteReason() {
        var order = List.of("initial", "a_read_1", "b_update", "b_commit", "a_read_2", "a_commit");
        if (events == null || events.size() != order.size()) return "Missing observations or commits";
        for (int i = 0; i < events.size(); i++) {
            var e = events.get(i);
            if (e == null || !order.get(i).equals(e.event)) return "Unconfirmed order at " + order.get(i);
            if (i == 0 || i == 1 || i == 4) {
                if (!e.validScan(i == 0) || !initial().input.equals(e.input)) return "Incomplete or mismatched " + e.event;
            } else if (!e.noScan() || (i != 2 && (e.updates != null || e.affected != null))) {
                return "Unexpected payload at " + e.event;
            }
        }
        Event init = initial(), write = events.get(2);
        if (init.nextOrder != TpccGenerator.NEXT_ORDER || !init.lines.equals(TpccGenerator.lines(init.input))
                || !init.stocks.equals(TpccGenerator.stocks(init.input))) return "Unconfirmed initial tables";
        if (!validUpdates(init.stocks, write.updates) || !Integer.valueOf(write.updates.size()).equals(write.affected)) {
            return "Missing or ambiguous stock updates";
        }
        return null;
    }

    /** Independent evaluation from the observed preload, including the rows excluded by SQL. */
    public Event expected() {
        var init = initial();
        var input = init.input;
        var lines = init.lines.stream().filter(l -> l.warehouse == input.warehouse && l.district == input.district
                && l.orderId >= init.nextOrder - 20 && l.orderId < init.nextOrder).collect(Collectors.toList());
        var ids = lines.stream().map(Line::getItem).collect(Collectors.toSet());
        var stocks = init.stocks.stream().filter(s -> s.warehouse == input.warehouse && ids.contains(s.item))
                .collect(Collectors.toList());
        var result = Event.scan("expected", input, init.nextOrder, lines, stocks);
        result.lowItems = stocks.stream().filter(s -> s.quantity < input.threshold).map(Stock::getItem)
                .collect(Collectors.toList());
        result.lowStock = result.lowItems.size();
        return result;
    }

    private static <T> List<T> minus(List<T> left, List<T> right) {
        var diff = new ArrayList<>(left);
        diff.removeAll(new HashSet<>(right));
        return diff;
    }

    private static Map<String, Object> compare(Event expected, Event seen) {
        var diff = new LinkedHashMap<String, Object>();
        diff.put("nextOrder", seen.nextOrder);
        diff.put("lowStock", seen.lowStock);
        diff.put("lowItems", seen.lowItems);
        diff.put("missingLines", minus(expected.lines, seen.lines));
        diff.put("unexpectedLines", minus(seen.lines, expected.lines));
        diff.put("missingStocks", minus(expected.stocks, seen.stocks));
        diff.put("unexpectedStocks", minus(seen.stocks, expected.stocks));
        return diff;
    }

    @Override
    public Map<String, Object> difference() {
        var expected = expected();
        var diff = new LinkedHashMap<String, Object>();
        diff.put("expected", Map.of("nextOrder", expected.nextOrder, "lowStock", expected.lowStock, "lowItems", expected.lowItems));
        diff.put("first", compare(expected, first()));
        diff.put("second", compare(expected, second()));
        diff.put("added", minus(second().lowItems, first().lowItems));
        diff.put("removed", minus(first().lowItems, second().lowItems));
        return diff;
    }
}
