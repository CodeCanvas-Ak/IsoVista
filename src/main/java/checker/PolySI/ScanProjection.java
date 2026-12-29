package checker.PolySI;

import history.History;
import history.Operation;
import history.ScanHistory;
import history.Transaction;
import history.serializer.TextHistorySerializer;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Project only observations explainable by the scheduled committed windows. */
final class ScanProjection {
    private ScanProjection() {}

    static String limitation(ScanHistory h) {
        var before = h.snapshot();
        if (!h.first().rows.equals(before)) return "First scan must precede all writes";
        if (h.mutation()) {
            var schedule = new MutationSchedule(h);
            for (var read : schedule.reads) {
                if (!schedule.windows.subList(0, schedule.limit(read) + 1).contains(read.rows)) {
                    return "Unexplained scan at " + read.event;
                }
            }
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

    private static final class MutationSchedule {
        final List<List<ScanHistory.Row>> windows = new ArrayList<>();
        final List<ScanHistory.Event> reads = new ArrayList<>();
        final List<Long> keys;
        final ScanHistory history;

        MutationSchedule(ScanHistory h) {
            history = h;
            windows.add(h.snapshot());
            reads.add(h.first());
            if (h.interleaved()) {
                windows.add(h.mutationWindow(false, false));
                reads.addAll(h.probes());
                keys = List.of(4L, 1L, 2L);
            } else {
                keys = h.updateFirst() ? List.of(1L, 2L) : List.of(2L, 1L);
            }
            windows.add(h.intermediate());
            windows.add(h.mutationWindow(true, true));
            reads.add(h.second());
            reads.add(h.third());
        }

        int limit(ScanHistory.Event read) {
            if (read == history.first()) return 0;
            if (read == history.second()) return keys.size() - 1;
            if (read == history.third()) return keys.size();
            return read.attempt < history.timing.getInsertAfterRollback() ? 0 : 1;
        }
    }

    private static void projectMutation(ScanHistory h, History<Long, Long> result,
                                        Transaction<Long, Long> initial, Transaction<Long, Long> reader) {
        var schedule = new MutationSchedule(h);
        if (h.interleaved()) {
            var d = result.addTransaction(result.addSession(4), 4);
            result.addOperation(initial, Operation.Type.WRITE, 4L, 0L);
            result.addOperation(d, Operation.Type.WRITE, 4L, 1L);
        }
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
        for (var read : schedule.reads) {
            int limit = schedule.limit(read);
            int earliest = limit, latest = 0;
            for (int phase = 0; phase <= limit; phase++) {
                if (schedule.windows.get(phase).equals(read.rows)) {
                    earliest = Math.min(earliest, phase);
                    latest = phase;
                }
            }
            for (int step = 1; step <= schedule.keys.size(); step++) {
                if (earliest < step && latest >= step) continue;
                long key = schedule.keys.get(step - 1);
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
