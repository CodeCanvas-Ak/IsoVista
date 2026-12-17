package checker.PolySI;

import history.DutyHistory;
import history.History;
import history.Operation;
import history.serializer.TextHistorySerializer;

import java.nio.file.Path;

/** On this closed roster only a committed conditional update can change an on-duty version. */
final class DutyProjection {
    private DutyProjection() {}

    static History<Long, Long> registers(DutyHistory h, Path archive) {
        var result = new History<Long, Long>();
        var initial = result.addTransaction(result.addSession(0), 0);
        var roster = h.input().roster();
        for (long key : roster) result.addOperation(initial, Operation.Type.WRITE, key, 0L);
        initial.setSuccess(true);
        for (long id = 1; id <= 2; id++) {
            String prefix = id == 1 ? "a_" : "b_";
            if (!DutyHistory.COMMIT.equals(h.step(prefix + "end").outcome)) continue;
            var txn = result.addTransaction(result.addSession(id), id);
            // UPDATE ... WHERE status='on duty' matched one row, then wrote 'reserve'.
            result.addOperation(txn, Operation.Type.READ, id, 0L);
            result.addOperation(txn, Operation.Type.WRITE, id, 1L);
            var active = h.step(prefix + "count").onDuty;
            for (int key : roster) {
                if (key != id) result.addOperation(txn, Operation.Type.READ, (long) key, active.contains(key) ? 0L : 1L);
            }
            txn.setSuccess(true);
        }
        if (archive != null) {
            new TextHistorySerializer().serializeHistory(result, archive.resolve("duty_versions.txt").toString());
        }
        return result;
    }
}
