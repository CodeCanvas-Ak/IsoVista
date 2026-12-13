package checker.PolySI;

import history.History;
import history.Operation;
import history.ScanHistory;
import history.serializer.TextHistorySerializer;

import java.nio.file.Path;
import java.util.List;

/** Project only observations explainable by the two possible database states. */
final class ScanProjection {
    private ScanProjection() {}

    static String limitation(ScanHistory h) {
        var before = h.snapshot();
        if (!h.first().rows.equals(before)) return "First scan must precede the insert";
        if (!h.second().rows.equals(before) && !h.second().rows.equals(h.afterInsert())) {
            return "Second scan cannot be mapped to a complete ordered prefix";
        }
        return null;
    }

    static History<Long, Long> registers(ScanHistory h, Path archive) {
        var result = new History<Long, Long>();
        var initial = result.addTransaction(result.addSession(0), 0);
        var reader = result.addTransaction(result.addSession(1), 1);
        var writer = result.addTransaction(result.addSession(2), 2);
        // Key 1 represents the entire ordered prefix. An irrelevant insert touches only
        // a disjoint key (2): its absence from a full scan says nothing about visibility.
        var before = h.snapshot();
        result.addOperation(initial, Operation.Type.WRITE, 1L, 0L);
        for (var read : List.of(h.first(), h.second())) {
            result.addOperation(reader, Operation.Type.READ, 1L, read.rows.equals(before) ? 0L : 1L);
        }
        result.addOperation(writer, Operation.Type.WRITE, before.equals(h.afterInsert()) ? 2L : 1L, 1L);
        for (var txn : result.getTransactions().values()) txn.setSuccess(true);
        if (archive != null) {
            new TextHistorySerializer().serializeHistory(result, archive.resolve("scan_versions.txt").toString());
        }
        return result;
    }
}
