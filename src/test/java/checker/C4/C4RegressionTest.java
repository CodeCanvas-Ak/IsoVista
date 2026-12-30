package checker.C4;

import checker.C4.taps.TAP;
import config.Config;
import history.History;
import history.Operation;
import history.Transaction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** Regression locks for historical C4 fixes that previously shipped without automated tests. */
class C4RegressionTest {
    @TempDir
    Path dir;

    /**
     * Historical fix 73b9045: RC used to return right after checkCOTAP() and skipped checkCMTAP().
     * This schedule has an empty CO-pass tapCount at RC, yet CM detects NonMonoReadCM (TAP-i).
     */
    @Test
    void rcRejectsNonMonoReadCmWhenCoPassFindsNoViolation() throws Exception {
        Properties props = props("READ_COMMITTED");
        C4Probe coOnly = new C4Probe(props);
        coOnly.runCoOnly(nonMonoReadCmHistory());
        assertTrue(coOnly.getTapCount().isEmpty(), "CO pass alone must find no RC-prohibited TAP on this schedule");

        C4<Long, Long> rc = new C4<>(props);
        assertFalse(rc.verify(nonMonoReadCmHistory()), "RC must run CM traversal and reject NonMonoReadCM");
        assertEquals(Map.of(TAP.NonMonoReadCM.getCode(), 1), rc.getTapCount());

        Path dot = dir.resolve("rc-nonmono.dot");
        rc.outputDotFile(dot.toString());
        assertTrue(Files.isRegularFile(dot) && Files.readString(dot).contains("digraph"));
    }

    /** Historical fix c3a41b0: TreeClock dimension is max(sessionId)+1, not sessions.size(). */
    @Test
    void sparseSessionIdsAfterSessionPruningDoNotOverflowTreeClocks() throws Exception {
        History<Long, Long> history = new History<>();
        addTxn(history, 7L, 101L, new long[][]{{1, 1, 1}, {0, 1, 1}});          // write(1,1), read(1,1)
        addTxn(history, 42L, 102L, new long[][]{{1, 1, 2}, {1, 2, 2}});         // write(1,2), write(2,2)
        addTxn(history, 105L, 103L, new long[][]{{0, 1, 2}, {0, 2, 2}});        // read(1,2), read(2,2)
        assertEquals(Set.of(7L, 42L, 105L), history.getSessions().keySet());

        for (String isolation : new String[]{"READ_COMMITTED", "REPEATABLE_READ"}) {
            C4<Long, Long> checker = new C4<>(props(isolation));
            assertDoesNotThrow(() -> checker.verify(history), "C4 must index TreeClocks by session id for " + isolation);
            Path dot = dir.resolve("sparse-" + isolation + ".dot");
            assertDoesNotThrow(() -> checker.outputDotFile(dot.toString()));
            if (Files.exists(dot)) {
                assertTrue(Files.size(dot) > 0L);
            }
        }
    }

    private static void addTxn(History<Long, Long> history, long sessionId, long txnId, long[][] ops) {
        var session = history.getSession(sessionId) != null ? history.getSession(sessionId) : history.addSession(sessionId);
        Transaction<Long, Long> txn = history.addTransaction(session, txnId);
        txn.setSuccess(true);
        for (long[] op : ops) {
            history.addOperation(txn, op[0] == 1 ? Operation.Type.WRITE : Operation.Type.READ, op[1], op[2]);
        }
    }

    private static History<Long, Long> nonMonoReadCmHistory() {
        History<Long, Long> history = new History<>();
        addTxn(history, 0L, 1L, new long[][]{{1, 2, 2}});                        // w(2,2)
        addTxn(history, 1L, 2L, new long[][]{{1, 2, 1}});                        // w(2,1)
        addTxn(history, 2L, 3L, new long[][]{{0, 2, 2}, {0, 2, 1}});             // r(2,2) r(2,1)
        return history;
    }

    private static Properties props(String isolation) {
        Properties p = new Properties();
        p.setProperty(Config.CHECKER_ISOLATION, isolation);
        return p;
    }

    private static final class C4Probe extends C4<Long, Long> {
        private C4Probe(Properties config) {
            super(config);
        }

        private void runCoOnly(History<Long, Long> history) {
            resetRun();
            setHistory(history);
            buildCO();
            checkCOTAP();
        }
    }
}
