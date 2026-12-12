package checker.PolySI;

import history.History;
import history.Operation;
import history.StockLevelHistory;
import history.StockLevelHistory.Stock;
import history.serializer.TextHistorySerializer;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Collectors;

/** Only versioned reads over a proven fixed key set can be represented by registers. */
final class StockProjection {
    private StockProjection() {}

    private static long key(Stock s) {
        return ((long) s.getWarehouse() << 32) | s.getItem();
    }

    static String limitation(StockLevelHistory h) {
        var expected = h.expected();
        if (!h.first().stocks.equals(expected.stocks)) return "First stock read must precede all updates";
        var sources = new HashSet<>(h.initial().stocks);
        sources.addAll(h.events.get(2).updates);
        var keys = expected.stocks.stream().map(StockProjection::key).collect(Collectors.toList());
        for (var read : List.of(h.first(), h.second())) {
            if (!read.nextOrder.equals(expected.nextOrder) || !read.lines.equals(expected.lines)
                    || !read.stocks.stream().map(StockProjection::key).collect(Collectors.toList()).equals(keys)) {
                return "Stock projection requires an unchanged order window and complete candidate keys";
            }
            if (!sources.containsAll(read.stocks)) return "Unknown stock quantity or version";
            var low = read.stocks.stream().filter(s -> s.getQuantity() < read.input.getThreshold())
                    .map(Stock::getItem).collect(Collectors.toList());
            if (!low.equals(read.lowItems) || read.lowStock != low.size()) return "Inconsistent Stock-Level aggregate";
        }
        return null;
    }

    static History<Long, Long> registers(StockLevelHistory h, Path archive) {
        var result = new History<Long, Long>();
        var initial = result.addTransaction(result.addSession(0), 0);
        var reader = result.addTransaction(result.addSession(1), 1);
        var writer = result.addTransaction(result.addSession(2), 2);
        for (var stock : h.initial().stocks) result.addOperation(initial, Operation.Type.WRITE, key(stock), 0L);
        for (var read : List.of(h.first(), h.second())) {
            for (var stock : read.stocks) {
                result.addOperation(reader, Operation.Type.READ, key(stock), (long) stock.getVersion());
            }
        }
        for (var stock : h.events.get(2).updates) {
            result.addOperation(writer, Operation.Type.WRITE, key(stock), (long) stock.getVersion());
        }
        for (var txn : result.getTransactions().values()) txn.setSuccess(true);
        if (archive != null) {
            new TextHistorySerializer().serializeHistory(result, archive.resolve("stock_versions.txt").toString());
        }
        return result;
    }
}
