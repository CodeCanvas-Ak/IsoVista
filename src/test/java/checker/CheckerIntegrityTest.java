package checker;

import checker.C4.C4;
import checker.PolySI.PolySI;
import checker.VeriStrong_SI.SMTCheckerSI;
import checker.VeriStrong_SER.SMTCheckerSER;
import config.Config;
import history.History;
import history.loader.TextHistoryLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import static org.junit.jupiter.api.Assertions.*;

class CheckerIntegrityTest {
    @TempDir Path dir;

    private History<Long, Long> load(String text) throws Exception {
        return new TextHistoryLoader().loadHistory(Files.writeString(dir.resolve("input"), text).toString());
    }

    private Properties config(String isolation) {
        var p = new Properties();
        p.setProperty(Config.CHECKER_ISOLATION, isolation);
        return p;
    }

    @Test void ambiguousWritesHaveNoVerdict() throws Exception {
        var checker = new PolySI<Long, Long>(config("SNAPSHOT_ISOLATION"));
        var history = load("w(1,7,1,1)\nw(1,7,2,2)\nr(1,7,3,3)");
        assertThrows(IllegalArgumentException.class, () -> checker.verify(history));
    }

    @Test void isolationAndStateBelongToOneRun() throws Exception {
        var rc = new C4<Long, Long>(config("READ_COMMITTED"));
        new C4<>(config("REPEATABLE_READ"));
        assertFalse(rc.verify(load("r(1000,42,1,1)")));
        assertTrue(rc.verify(load("w(1000,42,1,1)\nr(1000,42,2,2)")));
        assertTrue(rc.verify(load("w(1,42,1,1)\nr(1,42,2,2)")));
    }

    @Test void elleKeepsTheRejectingGraphEvenWithoutSkipFlag() throws Exception {
        var options = config("REPEATABLE_READ");
        options.setProperty(Config.HISTORY_TYPE, "elle");
        var checker = new C4<Integer, history.loader.ElleHistoryLoader.ElleValue>(options);
        var input = new History<Integer, history.loader.ElleHistoryLoader.ElleValue>();
        var txn = input.addTransaction(input.addSession(1), 1);
        txn.setSuccess(true);
        input.addOperation(txn, history.Operation.Type.READ, 1,
                new history.loader.ElleHistoryLoader.ElleValue(null, java.util.List.of()));
        input.addOperation(txn, history.Operation.Type.READ, 1,
                new history.loader.ElleHistoryLoader.ElleValue(7, java.util.List.of(7)));
        assertFalse(checker.verify(input));
        var dot = dir.resolve("elle.dot");
        checker.outputDotFile(dot.toString());
        assertTrue(Files.readString(dot).contains("NonRepeatableRead"));
    }

    @Test void c4SameKeyFilterDoesNotDependOnLongCacheBoundary() {
        // T1 w(k,2), T2 w(k,3), T3 r(k,3) then r(k,2): same-key NonRepeatableRead is allowed at RC,
        // and checkCMTAP must skip same-key WR pairs regardless of JVM Long cache (-128..127).
        for (long key : new long[]{1L, 127L, 128L, 202L}) {
            var input = new History<Long, Long>();
            var session = input.addSession(1L);
            var t1 = input.addTransaction(session, 1L);
            t1.setSuccess(true);
            input.addOperation(t1, history.Operation.Type.WRITE, key, 2L);
            var t2 = input.addTransaction(session, 2L);
            t2.setSuccess(true);
            input.addOperation(t2, history.Operation.Type.WRITE, key, 3L);
            var t3 = input.addTransaction(session, 3L);
            t3.setSuccess(true);
            input.addOperation(t3, history.Operation.Type.READ, key, 3L);
            input.addOperation(t3, history.Operation.Type.READ, key, 2L);

            var checker = new C4<Long, Long>(config("READ_COMMITTED"));
            assertTrue(checker.verify(input), "key=" + key);
            assertTrue(checker.getTapCount().isEmpty(), "key=" + key + " taps=" + checker.getTapCount());
        }
    }
    @Test void restartingATimerClosesItsPredecessor() {
        var profiler = util.Profiler.getInstance();
        profiler.startTick("test-overlap");
        profiler.startTick("test-overlap");
        profiler.endTick("test-overlap");
        assertEquals(2, profiler.getCounter("test-overlap"));
        profiler.removeTag("test-overlap");
    }

    @Test void internalConflictNeedsNoNativeSolver() throws Exception {
        var history = load("r(1,42,1,0)");
        for (Checker<Long, Long> checker : java.util.List.of(
                new SMTCheckerSI<Long, Long>(new Properties()), new SMTCheckerSER<Long, Long>(new Properties()))) {
            assertFalse(checker.verify(history));
            var path = Files.writeString(dir.resolve("conflict.dot"), "stale".repeat(100));
            checker.outputDotFile(path.toString());
            assertTrue(Files.readString(path).startsWith("digraph"));
            assertFalse(Files.readString(path).contains("stale"));
            assertTrue(checker.getProfileInfo().isEmpty());
        }
    }
}
