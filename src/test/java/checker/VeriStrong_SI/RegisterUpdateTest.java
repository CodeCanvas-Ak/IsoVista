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
        History<Long, Long> history = load(operations);
        return new SMTCheckerSI<Long, Long>(new Properties()).violatesRegisterIsolation(history);
    }

    private History<Long, Long> load(String operations) throws Exception {
        Path path = dir.resolve("history.txt");
        Files.writeString(path, "w(1,0,0,0)\nw(2,0,0,0)\n" + operations.replace(' ', '\n') + "\n");
        return new TextHistoryLoader().loadHistory(path.toString());
    }

    @Test
    void snapshotsRespectSessionOrderAndIgnoreLocalReads() throws Exception {
        assertTrue(SnapshotOrder.hasInfeasibleGroup(load("r(1,0,1,5) w(1,1,1,5) r(1,0,1,9)")));
        assertFalse(SnapshotOrder.hasInfeasibleGroup(load("r(1,0,1,5) w(1,1,1,5) r(1,0,2,9)")));
        // Without the first read, transaction zero could have committed between 5 and 9.
        assertFalse(SnapshotOrder.hasInfeasibleGroup(load("w(1,1,1,5) r(1,0,1,9)")));
        assertFalse(SnapshotOrder.hasInfeasibleGroup(load("r(1,0,1,1) w(1,1,1,1) r(1,1,1,1) w(1,2,1,1)")));
    }

    @Test
    void earlierSnapshotCanAvoidAnUnrelatedConcurrentWrite() throws Exception {
        assertFalse(SnapshotOrder.hasInfeasibleGroup(load("r(1,0,1,1) w(1,1,1,1) r(1,1,2,2) w(2,2,2,2) "
                + "r(2,0,3,3) w(1,3,3,3)")));
        assertTrue(SnapshotOrder.hasInfeasibleGroup(load("r(1,0,1,1) w(1,1,1,1) r(1,1,2,2) w(2,2,2,2) "
                + "r(2,0,3,3) w(1,3,3,3) w(2,3,3,3)")));
    }

    @Test
    void unrelatedSessionsCannotHideAConflict() throws Exception {
        String independent = " w(9,1,9,9) w(9,2,9,10) w(9,3,9,11) w(9,4,9,12) w(9,5,9,13)";
        String chain = "r(1,0,1,1) w(1,1,1,1) r(1,1,2,2) w(2,2,2,2) r(2,0,3,3) w(1,3,3,3)";
        assertTrue(SnapshotOrder.hasInfeasibleGroup(load(chain + " w(2,3,3,3)" + independent)));
        assertFalse(SnapshotOrder.hasInfeasibleGroup(load(chain + independent)));
        assertTrue(SnapshotOrder.hasInfeasibleGroup(load(chain + " w(2,3,3,3)" + independent
                + " w(9,6,9,14) w(9,7,9,15) w(9,8,9,16) w(9,9,9,17)")));
    }

    @Test
    void readOnlyObserversCannotHideAWriterConflict() throws Exception {
        String observers = " r(1,0,4,4) r(1,0,5,5) r(1,0,6,6) r(1,0,7,7) r(1,0,8,8) r(1,0,9,9)";
        String chain = "r(1,0,1,1) w(1,1,1,1) r(1,1,2,2) w(2,2,2,2) r(2,0,3,3) w(1,3,3,3)";
        assertTrue(SnapshotOrder.hasInfeasibleGroup(load(chain + " w(2,3,3,3)" + observers)));
        assertFalse(SnapshotOrder.hasInfeasibleGroup(load(chain + observers)));
    }

    @Test
    void blindWritesCannotHideAConflictOrRemoveAnObservedSource() throws Exception {
        String padding = " w(1,5,5,5) w(1,6,6,6) w(1,7,7,7) w(1,8,8,8) w(1,9,9,9)";
        String chain = "r(1,0,1,1) w(1,1,1,1) r(1,1,2,2) w(2,2,2,2) r(2,0,3,3) w(1,3,3,3)";
        assertTrue(SnapshotOrder.hasInfeasibleGroup(load(chain + " w(2,3,3,3)" + padding)));
        assertFalse(SnapshotOrder.hasInfeasibleGroup(load(chain + padding)));
        // T4 writes two keys. Its observed write to key 2 keeps its write
        // to key 1, which makes the same-session stale read impossible.
        String source = "r(1,0,4,2) w(9,2,4,2) w(1,4,4,4) w(2,4,4,4)"
                + " r(2,4,4,10) w(2,10,4,10)";
        assertTrue(SnapshotOrder.hasInfeasibleGroup(load(source + " r(1,0,4,10)" + padding)));
        assertFalse(SnapshotOrder.hasInfeasibleGroup(load(source + " r(1,4,4,10)" + padding)));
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
                assertEquals(!admissible, SnapshotOrder.hasInfeasibleGroup(history));
                assertEquals(!admissible, RegisterWriteConflict.exists(history),
                        "reads=" + ra + "," + rb + " writes=" + wa + "," + wb);
                for (long id = 3; id <= 8; id++) add(history, id, 0, 3);
                assertEquals(!admissible, SnapshotOrder.hasInfeasibleGroup(history));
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
