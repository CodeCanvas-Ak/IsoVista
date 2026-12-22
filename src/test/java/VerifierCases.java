import history.History;
import history.Operation;
import org.apache.commons.lang3.tuple.Triple;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;

/** Each verifier gets a fresh history. Calls to txn preserve session order even for nonmonotonic IDs. */
@org.junit.jupiter.api.Tag("native")
abstract class VerifierCases {
    abstract boolean audit(History<String, Integer> history);

    static Triple<Operation.Type, String, Integer> read(String key, int value) {
        return Triple.of(Operation.Type.READ, key, value);
    }

    static Triple<Operation.Type, String, Integer> write(String key, int value) {
        return Triple.of(Operation.Type.WRITE, key, value);
    }

    @SafeVarargs
    static void txn(History<String, Integer> history, int sessionId, int txnId,
                    Triple<Operation.Type, String, Integer>... operations) {
        var session = history.getSession(sessionId);
        if (session == null) {
            session = history.addSession(sessionId);
        }
        var txn = history.addTransaction(session, txnId);
        for (var op : operations) {
            history.addOperation(txn, op.getLeft(), op.getMiddle(), op.getRight());
        }
    }

    @Test
    void readCommitted() {
        var h = new History<String, Integer>();
        txn(h, 0, 0, write("x", 1));
        txn(h, 0, 1, write("x", 2), write("y", 2));
        txn(h, 1, 2, read("y", 2), read("x", 1));
        assertFalse(audit(h));
    }

    @Test
    void repeatableRead() {
        var h = new History<String, Integer>();
        txn(h, 0, 0, write("x", 1));
        txn(h, 0, 1, write("x", 2));
        txn(h, 1, 2, read("x", 1), read("x", 2));
        assertFalse(audit(h));
    }

    @Test
    void readMyWrites() {
        var h = new History<String, Integer>();
        txn(h, 0, 0, write("x", 1), write("y", 1));
        txn(h, 1, 1, read("x", 1), write("y", 2));
        txn(h, 1, 2, read("x", 1), read("y", 1));
        assertFalse(audit(h));
    }

    @Test
    void repeatableRead2() {
        var h = new History<String, Integer>();
        txn(h, 0, 0, write("x", 1), write("y", 1));
        txn(h, 1, 1, write("x", 2), write("y", 2));
        txn(h, 2, 2, read("x", 1), read("y", 2));
        assertFalse(audit(h));
    }

    @Test
    void causal() {
        var h = new History<String, Integer>();
        txn(h, 0, 0, write("x", 1));
        txn(h, 1, 1, read("x", 2), write("y", 1));
        txn(h, 2, 2, read("x", 1), write("x", 2));
        txn(h, 3, 3, read("x", 1), read("y", 1));
        assertFalse(audit(h));
    }

    @Test
    void prefix() {
        var h = new History<String, Integer>();
        txn(h, 0, 0, write("x", 1), write("y", 1));
        txn(h, 1, 1, read("x", 1), write("x", 2));
        txn(h, 2, 2, read("x", 2), read("y", 1));
        txn(h, 3, 3, read("y", 1), write("y", 2));
        txn(h, 4, 4, read("y", 2), read("x", 1));
        assertFalse(audit(h));
    }

    @Test
    void conflict() {
        var h = new History<String, Integer>();
        txn(h, 0, 0, write("x", 1));
        txn(h, 1, 1, read("x", 1), write("x", 2));
        txn(h, 2, 2, read("x", 1), write("x", 3));
        assertFalse(audit(h));
    }

    @Test
    void tidb1() {
        var h = new History<String, Integer>();
        txn(h, 0, 0, write("x", 0), write("y", 0), write("z", 0));
        txn(h, 1, 1, read("x", 0), write("y", 1), write("z", 1));
        txn(h, 2, 2, read("y", 0), write("x", 1), write("z", 2));
        assertFalse(audit(h));
    }

    @Test
    void testInt1() {
        var h = new History<String, Integer>();
        txn(h, 0, 0, write("x", 0), write("x", 1), read("x", 0));
        assertFalse(audit(h));
    }

    @Test
    void testInt2() {
        var h = new History<String, Integer>();
        txn(h, 0, 0, write("x", 0), write("x", 1), read("x", 1), read("x", 0));
        assertFalse(audit(h));
    }

    @Test
    void testInt3() {
        var h = new History<String, Integer>();
        txn(h, 0, 0, write("x", 0), read("x", 0), write("x", 1), read("x", 0));
        assertFalse(audit(h));
    }

    @Test
    void testInt4() {
        var h = new History<String, Integer>();
        txn(h, 0, 0, write("x", 1), read("x", 0));
        assertFalse(audit(h));
    }

    @Test
    void testExample1() {
        var h = new History<String, Integer>();
        txn(h, 0, 0, write("x", 0), write("y", 0));
        txn(h, 0, 5, write("x", 2));
        txn(h, 1, 1, write("x", 1));
        txn(h, 2, 2, write("y", 1));
        txn(h, 3, 3, read("x", 1), read("y", 0));
        txn(h, 4, 4, read("x", 0), read("y", 1));
        assertFalse(audit(h));
    }

    @Test
    void testBP_D() {
        var h = new History<String, Integer>();
        txn(h, 0, 0, write("x", 0));
        txn(h, 1, 1, write("x", 1), read("x", 0));
        assertFalse(audit(h));
    }

    // SI accepts these histories. SER rejects them and must produce a conflict graph.
    static History<String, Integer> writeSkew() {
        var h = new History<String, Integer>();
        txn(h, 0, 0, write("x", 1), write("y", 1));
        txn(h, 1, 1, read("x", 1), read("y", 1), write("x", 2));
        txn(h, 2, 2, read("x", 1), read("y", 1), write("y", 2));
        return h;
    }

    static History<String, Integer> threeSessionCycle() {
        var h = new History<String, Integer>();
        txn(h, 0, 6, write("w", 1));
        txn(h, 0, 1, write("x", 1), write("w", 2), read("y", 1));
        txn(h, 1, 5, write("z", 1));
        txn(h, 1, 4, write("z", 2), read("w", 1));
        txn(h, 2, 3, write("y", 1));
        txn(h, 2, 2, write("x", 2), write("y", 2), read("z", 1));
        return h;
    }
}
