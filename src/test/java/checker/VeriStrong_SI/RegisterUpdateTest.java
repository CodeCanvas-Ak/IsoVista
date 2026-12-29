package checker.VeriStrong_SI;

import history.History;
import history.Operation;
import history.loader.TextHistoryLoader;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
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
    void registerAdapterRequiresExplicitUniqueSourcesBeforeConfirmation() throws Exception {
        Path path = dir.resolve("sources.txt");
        var checker = new SMTCheckerSI<Long, Long>(new Properties());
        Files.writeString(path, "r(1,1,0,0)\n");
        assertFalse(checker.verify(new TextHistoryLoader().loadHistory(path.toString())));
        Files.writeString(path, "w(1,1,0,0)\nr(1,1,1,1)\nw(1,2,1,2)\nw(1,1,1,3)\n");
        var duplicate = new TextHistoryLoader().loadHistory(path.toString());
        var error = assertThrows(IllegalArgumentException.class, () -> checker.verify(duplicate));
        assertTrue(error.getMessage().contains("unique write values"));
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
    void eventGraphKeepsObserversAndRespectsSparseSessionOrder() throws Exception {
        String observers = " r(2,0,2,20) r(2,0,3,30) r(2,0,4,40) r(2,0,5,50) r(2,0,6,60) r(2,0,7,70)";
        String updates = "r(1,0,1,5) w(1,1,1,5) r(1,1,1,5) w(1,2,1,5)";
        var stale = load(updates + " r(1,0,1,9)" + observers);
        assertTrue(SnapshotOrder.hasInfeasibleGroup(stale));
        assertTrue(SnapshotEvents.feasible(load(updates + " r(1,2,1,9)" + observers)
                .getFlatTransactions()).orElseThrow());
        // Transaction zero need not be first for an imported history.
        assertTrue(SnapshotEvents.feasible(load("w(1,1,1,5) r(1,0,1,9)" + observers)
                .getFlatTransactions()).orElseThrow());
    }

    @Test
    void longUpdateChainPreservesSnapshotBoundaries() {
        var history = new History<Long, Long>();
        for (long i = 0; i < 2047; i++) {
            var txn = history.addTransaction(history.addSession(i), i);
            txn.setSuccess(true);
            if (i > 0) history.addOperation(txn, Operation.Type.READ, 1L, i - 1);
            history.addOperation(txn, Operation.Type.WRITE, 1L, i);
            if (i == 1024) history.addOperation(txn, Operation.Type.WRITE, 2L, i);
        }
        var observer = history.addTransaction(history.addSession(2047), 2047);
        observer.setSuccess(true);
        history.addOperation(observer, Operation.Type.READ, 1L, 1023L);
        var group = new ArrayList<>(history.getFlatTransactions());
        Collections.reverse(group); // write order must come from read sources
        assertTrue(SnapshotEvents.feasible(group).orElseThrow());
        // Seeing key 2 forces the snapshot past the first overwrite of version 1023.
        history.addOperation(observer, Operation.Type.READ, 2L, 1024L);
        assertFalse(SnapshotEvents.feasible(group).orElseThrow());
    }

    @Test
    void incompleteChainsStillCheckCompetingWriters() throws Exception {
        var fork = load("r(1,0,1,1) w(1,1,1,1) r(1,0,2,2) w(1,2,2,2)");
        assertFalse(SnapshotEvents.feasible(fork.getFlatTransactions()).orElseThrow());
        var gap = load("r(1,0,1,1) w(1,1,1,1) w(1,2,1,2) w(2,2,1,2) r(2,2,3,3) r(1,1,3,3)");
        assertFalse(SnapshotEvents.feasible(gap.getFlatTransactions()).orElseThrow());
    }

    @Test
    void segmentsCannotInterleaveButReadersCanOverlapTheNextSegment() throws Exception {
        // T1 ends the first segment. T2 starts the second and T3 extends it.
        String prefix = "r(1,0,1,1) r(1,0,1,1) w(1,1,1,1) w(2,1,1,1) "
                + "r(2,1,2,2) w(1,2,2,2) w(2,2,2,2) r(1,2,3,3) w(1,3,3,3)";
        assertTrue(SnapshotEvents.feasible(load(prefix + " r(1,1,4,4) r(2,1,4,4)")
                .getFlatTransactions()).orElseThrow());
        assertFalse(SnapshotEvents.feasible(load(prefix + " r(1,1,4,4) r(2,2,4,4)")
                .getFlatTransactions()).orElseThrow());
        var cycle = load("r(1,2,1,1) w(1,1,1,1) r(1,1,2,2) w(1,2,2,2)");
        assertFalse(SnapshotEvents.feasible(cycle.getFlatTransactions()).orElseThrow());
        var join = load("w(1,1,1,1) r(1,0,2,2) r(1,1,2,2) w(1,2,2,2)");
        assertFalse(SnapshotEvents.feasible(join.getFlatTransactions()).orElseThrow());
    }

    @Test
    @Tag("native")
    void nativeAcceptanceIsRecheckedAfterTwoHundredUpdates() throws Exception {
        checkUpdateChain(false);
    }

    @Test
    @Tag("native")
    void nativeAcceptanceIsRecheckedAcrossTwoUpdateSegments() throws Exception {
        checkUpdateChain(true);
    }

    private void checkUpdateChain(boolean split) throws Exception {
        var ops = new StringBuilder("w(3,0,0,0)");
        for (int i = 1; i <= 206; i++) {
            if (split && i == 101) ops.append(" r(1,0,101,101)");
            else ops.append(String.format(" r(3,%d,%d,%d)", i - 1, i, i));
            ops.append(String.format(" w(3,%d,%d,%d)", i, i, i));
        }
        ops.append(" w(2,206,206,206) r(1,0,207,207) r(3,206,207,207) w(1,207,207,207)")
                .append(" r(1,207,208,208) w(2,208,208,208) r(2,206,209,209) w(1,209,209,209)");
        var checker = new SMTCheckerSI<Long, Long>(new Properties());
        assertTrue(checker.verify(load(ops.toString())));
        assertFalse(checker.verify(load(ops + " w(2,209,209,209)")));
    }

    @Test
    void sessionHeadsAllowInsertionsButStillBoundTailReads() throws Exception {
        // T1 and T4 start segments in session 1. T2 extends T1 in another
        // session. T3 must fit between T2 and T4 to supply T4's read.
        String prefix = "w(1,1,1,1) r(1,1,2,2) w(1,2,2,2) w(2,2,2,2) "
                + "r(2,2,3,3) w(1,3,3,3) w(2,3,3,3) r(2,3,1,4) w(1,4,1,4)";
        assertTrue(SnapshotEvents.feasible(load(prefix).getFlatTransactions()).orElseThrow());
        // Observing T3 rules out reading T2 on key 1 even before T4 commits.
        assertFalse(SnapshotEvents.feasible(load(prefix + " r(2,3,5,5) r(1,2,5,5)")
                .getFlatTransactions()).orElseThrow());
        // Session order also rules out reading T2 after T4 without T3.
        String two = "w(1,1,1,1) r(1,1,2,2) w(1,2,2,2) w(1,4,1,4) r(1,2,1,5)";
        assertFalse(SnapshotEvents.feasible(load(two).getFlatTransactions()).orElseThrow());
    }

    @Test
    @Tag("native")
    void nativeAcceptanceIsRecheckedAcrossSessionOrderedOverwrites() throws Exception {
        var ops = new StringBuilder("w(3,0,0,0)");
        for (int i = 1; i <= 300; i++) {
            ops.append(String.format(" r(1,0,1,%d) w(3,%d,1,%d)", i, i, i));
        }
        for (int i = 301; i <= 306; i++) {
            ops.append(String.format(" r(3,%d,%d,%d) w(3,%d,%d,%d)", i - 1, i, i, i, i, i));
        }
        ops.append(" w(2,306,306,306) r(1,0,307,307) r(3,306,307,307) w(1,307,307,307)")
                .append(" r(1,307,308,308) w(2,308,308,308) r(2,306,309,309) w(1,309,309,309)");
        var good = load(ops.toString());
        var bad = load(ops + " w(2,309,309,309)");
        assertTrue(SnapshotEvents.feasible(good.getFlatTransactions()).orElseThrow());
        assertFalse(SnapshotEvents.feasible(bad.getFlatTransactions()).orElseThrow());
        var checker = new SMTCheckerSI<Long, Long>(new Properties());
        assertTrue(checker.verify(good));
        assertFalse(checker.verify(bad));
    }

    @Test
    void oversizedWriterPairsFallBackToProjectionWithoutNativeCode() throws Exception {
        var padding = new StringBuilder();
        for (int i = 4; i < 260; i++) padding.append(String.format(" w(1,%d,%d,%d)", i, i, i));
        String chain = "r(1,0,1,1) w(1,1,1,1) r(1,1,2,2) w(2,2,2,2) r(2,0,3,3) w(1,3,3,3)";
        var bad = load(chain + " w(2,3,3,3)" + padding);
        assertTrue(SnapshotEvents.feasible(bad.getFlatTransactions()).isEmpty());
        assertTrue(SnapshotOrder.hasInfeasibleGroup(bad));
        assertFalse(SnapshotOrder.hasInfeasibleGroup(load(chain + padding)));
    }

    @Test
    void projectionRetriesLongChainsAndSplitsGroupsLinkedOnlyByObservers() throws Exception {
        String chain = "r(1,0,1,1) w(1,1,1,1) r(1,1,2,2) w(2,2,2,2) r(2,0,3,3) w(1,3,3,3)";
        var suffix = new StringBuilder();
        for (int i = 4; i <= 9; i++) {
            suffix.append(String.format(" r(1,%d,%d,%d) w(1,%d,%d,%d)", i - 1, i, i, i, i, i));
        }
        // This independent hot key keeps the writer projection over budget
        // unless we regroup after dropping the observer bridging keys 1 and 7.
        for (int i = 10; i < 270; i++) suffix.append(String.format(" w(7,%d,%d,%d)", i, i, i));
        suffix.append(" r(1,0,300,300) r(7,10,300,300)");
        assertTrue(SnapshotOrder.hasInfeasibleGroup(load(chain + " w(2,3,3,3)" + suffix)));
        assertFalse(SnapshotOrder.hasInfeasibleGroup(load(chain + suffix)));
    }

    @Test
    void overBudgetSessionCannotReturnToAnOverwrittenVersion() {
        var history = new History<Long, Long>();
        var session = history.addSession(0);
        for (long id = 0; id < 2049; id++) {
            var txn = history.addTransaction(session, id);
            txn.setSuccess(true);
            history.addOperation(txn, id < 2 ? Operation.Type.WRITE : Operation.Type.READ, 1L, Math.min(id, 1L));
        }
        assertFalse(SnapshotOrder.hasInfeasibleGroup(history));
        var stale = history.addTransaction(session, 2049);
        stale.setSuccess(true);
        history.addOperation(stale, Operation.Type.READ, 1L, 0L);
        assertTrue(SnapshotOrder.hasInfeasibleGroup(history));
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
