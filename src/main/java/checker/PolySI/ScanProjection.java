package checker.PolySI;

import history.History;
import history.Operation;
import history.ScanHistory;
import history.serializer.TextHistorySerializer;

import java.nio.file.Path;
import java.util.List;

/** Project only observations explainable by the initial or fully committed window. */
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
        var before = h.snapshot();
        var after = h.afterInsert();
        var inserts = h.dual() ? List.of(h.inserted(), h.secondInsert()) : List.of(h.inserted());
        // Each writer owns a distinct key. Filtered or displaced inserts must
        // not create a read dependency or a synthetic writer-writer conflict.
        boolean changed = !before.equals(after);
        result.addOperation(initial, Operation.Type.WRITE, 1L, 0L);
        for (int i = 0; i < inserts.size(); i++) {
            var writer = result.addTransaction(result.addSession(i + 2), i + 2);
            long key = i + 1L;
            if (i > 0) result.addOperation(initial, Operation.Type.WRITE, key, 0L);
            long target = after.contains(inserts.get(i)) ? key : key + inserts.size();
            result.addOperation(writer, Operation.Type.WRITE, target, 1L);
        }
        for (var read : List.of(h.first(), h.second())) {
            for (int i = 0; i < inserts.size(); i++) {
                if (after.contains(inserts.get(i)) || (!changed && i == 0)) {
                    result.addOperation(reader, Operation.Type.READ, i + 1L, read.rows.equals(before) ? 0L : 1L);
                }
            }
        }
        for (var txn : result.getTransactions().values()) txn.setSuccess(true);
        if (archive != null) {
            new TextHistorySerializer().serializeHistory(result, archive.resolve("scan_versions.txt").toString());
        }
        return result;
    }
}
