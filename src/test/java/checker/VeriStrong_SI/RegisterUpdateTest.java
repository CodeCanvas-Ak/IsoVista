package checker.VeriStrong_SI;

import history.History;
import history.Operation;
import history.loader.TextHistoryLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class RegisterUpdateTest {
    @TempDir Path dir;

    private boolean conflict(String operations) throws Exception {
        Path path = dir.resolve("history.txt");
        Files.writeString(path, "w(1,0,0,0)\nw(2,0,0,0)\n" + operations.replace(' ', '\n') + "\n");
        History<Long, Long> history = new TextHistoryLoader().loadHistory(path.toString());
        return new SMTCheckerSI<Long, Long>(new Properties()).violatesRegisterIsolation(history);
    }

    @Test
    void differentSourceTransactionsCanIntervene() throws Exception {
        assertFalse(conflict("r(1,0,1,1) w(2,1,1,1) w(2,2,2,2) r(2,2,3,3) w(1,1,3,3) w(2,3,3,3)"));
    }

    @Test
    void allTwoKeyInitialReadSetsAndNonemptyWriteSets() {
        // These two transactions can run concurrently iff they write disjoint keys.
        // Both read only initial versions, so either serial order must preserve those reads.
        for (int ra = 0; ra < 4; ra++) for (int rb = 0; rb < 4; rb++) {
            for (int wa = 1; wa < 4; wa++) for (int wb = 1; wb < 4; wb++) {
                var history = new History<Long, Long>();
                add(history, 0, 0, 3);
                add(history, 1, ra, wa);
                add(history, 2, rb, wb);
                boolean admissible = (wa & wb) == 0 || (wa & rb) == 0 || (wb & ra) == 0;
                assertEquals(!admissible, RegisterWriteConflict.exists(history),
                        "reads=" + ra + "," + rb + " writes=" + wa + "," + wb);
            }
        }
    }

    private void add(History<Long, Long> history, long id, int reads, int writes) {
        var txn = history.addTransaction(history.addSession(id), id);
        txn.setSuccess(true);
        for (long key = 1; key <= 2; key++) {
            if ((reads & key) != 0) history.addOperation(txn, Operation.Type.READ, key, 0L);
        }
        for (long key = 1; key <= 2; key++) {
            if ((writes & key) != 0) history.addOperation(txn, Operation.Type.WRITE, key, id);
        }
    }

    @Test
    void detectsRepeatedUpdatesFromNonInitialVersion() throws Exception {
        assertTrue(conflict("w(1,8,1,1) r(1,8,2,2) r(1,8,2,2) w(1,9,2,2) w(1,10,2,2) "
                + "r(1,8,3,3) w(1,11,3,3)"));
    }

    @Test
    void serialUpdatesAndOwnReadsAreAllowed() throws Exception {
        assertFalse(conflict("r(1,0,1,1) w(1,1,1,1) r(1,1,1,1) w(1,2,1,1) "
                + "r(1,2,2,2) w(1,3,2,2)"));
        assertFalse(conflict("w(1,1,1,1) r(1,1,1,1) w(1,2,1,1) w(1,3,2,2)"));
    }

    @Test
    void writeSkewOnDistinctKeysAndReadOnlyObserversAreAllowed() throws Exception {
        assertFalse(conflict("r(1,0,1,1) r(2,0,1,1) w(1,1,1,1) "
                + "r(1,0,2,2) r(2,0,2,2) w(2,1,2,2) r(1,0,3,3)"));
    }
}
