package checker.PolySI;

import history.History;
import history.Operation;
import history.ScanHistory;
import history.Transaction;
import history.serializer.TextHistorySerializer;

import java.nio.file.Path;
import java.util.List;

/** Project only observations explainable by the scheduled committed windows. */
final class ScanProjection {
    private ScanProjection() {}

    static String limitation(ScanHistory h) {
        var before = h.snapshot();
        if (!h.first().rows.equals(before)) return "First scan must precede all writes";
        if (h.mutation()) {
            var middle = h.intermediate();
            if (!h.second().rows.equals(before) && !h.second().rows.equals(middle)) return "Unexplained intermediate scan";
            if (!h.third().rows.equals(before) && !h.third().rows.equals(middle)
                    && !h.third().rows.equals(h.mutationWindow(true, true))) return "Unexplained final scan";
            return null;
        }
        if (!h.second().rows.equals(before) && !h.second().rows.equals(h.afterInsert())) {
            return "Second scan cannot be mapped to a complete ordered prefix";
        }
        return null;
    }

    static History<Long, Long> registers(ScanHistory h, Path archive) {
        var result = new History<Long, Long>();
        var initial = result.addTransaction(result.addSession(0), 0);
        var reader = result.addTransaction(result.addSession(1), 1);
        if (h.mutation()) projectMutation(h, result, initial, reader);
        else projectInserts(h, result, initial, reader);
        for (var txn : result.getTransactions().values()) txn.setSuccess(true);
        if (archive != null) {
            new TextHistorySerializer().serializeHistory(result, archive.resolve("scan_versions.txt").toString());
        }
        return result;
    }

    private static void projectMutation(ScanHistory h, History<Long, Long> result,
                                        Transaction<Long, Long> initial, Transaction<Long, Long> reader) {
        var windows = List.of(h.snapshot(), h.intermediate(), h.mutationWindow(true, true));
        var scans = List.of(h.first(), h.second(), h.third());
        var b = result.addTransaction(result.addSession(2), 2);
        var c = result.addTransaction(result.addSession(3), 3);
        result.addOperation(initial, Operation.Type.WRITE, 1L, 0L);
        result.addOperation(initial, Operation.Type.WRITE, 2L, 0L);
        if (h.retry()) {
            // Only the committed retry reads the new version. Keep that read
            // before both the tombstone and the delete's visibility marker.
            result.addOperation(initial, Operation.Type.WRITE, 3L, 0L);
            result.addOperation(b, Operation.Type.WRITE, 3L, 1L);
            result.addOperation(c, Operation.Type.READ, 3L, 1L);
            result.addOperation(c, Operation.Type.WRITE, 3L, 2L);
        }
        result.addOperation(b, Operation.Type.WRITE, 1L, 1L);
        result.addOperation(c, Operation.Type.WRITE, 2L, 1L);
        // Each scan can match several committed prefixes. Record a writer's
        // version only if every matching prefix agrees on its visibility.
        for (int i = 0; i < scans.size(); i++) {
            int earliest = i, latest = 0;
            for (int phase = 0; phase <= i; phase++) {
                if (windows.get(phase).equals(scans.get(i).rows)) {
                    earliest = Math.min(earliest, phase);
                    latest = phase;
                }
            }
            for (int step = 1; step <= 2; step++) {
                if (earliest < step && latest >= step) continue;
                long key = (step == 1) == h.updateFirst() ? 1L : 2L;
                result.addOperation(reader, Operation.Type.READ, key, earliest >= step ? 1L : 0L);
            }
        }
    }

    private static void projectInserts(ScanHistory h, History<Long, Long> result,
                                       Transaction<Long, Long> initial, Transaction<Long, Long> reader) {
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
    }
}
