package checker.PolySI;

import history.BalanceHistory;
import history.History;
import history.Operation;
import history.serializer.TextHistorySerializer;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;

/** Keys 2i-1 and 2i denote savings and checking, as in the point-operation SmallBank plan. */
final class BalanceProjection {
    private BalanceProjection() {}

    static String limitation(BalanceHistory h) {
        if (!h.first().rows.equals(h.expected(false, false))) return "First Balance read must precede Amalgamate";
        var sources = new HashSet<>(h.initial().rows);
        sources.addAll(h.writer().updates);
        var keys = h.expected(true, false);
        var second = h.second().rows;
        if (second.size() != keys.size()) return "Incomplete Balance keys";
        for (int i = 0; i < keys.size(); i++) {
            if (!keys.get(i).sameAccount(second.get(i)) || !sources.contains(second.get(i))) {
                return "Unknown account, cents or version";
            }
        }
        for (var read : List.of(h.first(), h.second())) {
            if (read.totalCents != BalanceHistory.sum(read.rows)) return "Inconsistent Balance subtotal";
        }
        return null;
    }

    static History<Long, Long> registers(BalanceHistory h, Path archive) {
        var result = new History<Long, Long>();
        var initial = result.addTransaction(result.addSession(0), 0);
        var reader = result.addTransaction(result.addSession(1), 1);
        var writer = result.addTransaction(result.addSession(2), 2);
        for (var row : h.initial().rows) result.addOperation(initial, Operation.Type.WRITE, row.key(), 0L);
        for (var read : List.of(h.first(), h.second())) {
            for (var row : read.rows) result.addOperation(reader, Operation.Type.READ, row.key(), (long) row.getVersion());
        }
        for (var row : h.writer().rows) result.addOperation(writer, Operation.Type.READ, row.key(), 0L);
        for (var row : h.writer().updates) result.addOperation(writer, Operation.Type.WRITE, row.key(), 1L);
        for (var txn : result.getTransactions().values()) txn.setSuccess(true);
        if (archive != null) {
            new TextHistorySerializer().serializeHistory(result, archive.resolve("balance_versions.txt").toString());
        }
        return result;
    }
}
