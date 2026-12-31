package util;

import history.ElleValue;
import history.History;
import history.Operation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class PairTest {
    @Test
    void pairSemanticsMatchHistoricalContractAndAllowNulls() {
        Pair<String, Integer> a = new Pair<>("k", 1);
        assertEquals("k", a.getKey());
        assertEquals(1, a.getValue());
        assertEquals("k=1", a.toString());
        assertEquals(new Pair<>("k", 1), a);
        assertEquals(new Pair<>("k", 1).hashCode(), a.hashCode());
        assertEquals(31 * (31 * 7 + "k".hashCode()) + Integer.hashCode(1), a.hashCode());

        Pair<Object, Object> nullPair = new Pair<>(null, null);
        assertEquals("null=null", nullPair.toString());
        assertEquals(31 * (31 * 7), nullPair.hashCode());
        assertEquals(nullPair, new Pair<>(null, null));
        assertNotEquals(nullPair, new Pair<>("null", null));
        assertNotEquals(nullPair, "k=1");
    }

    @Test
    void abortedWritesSurviveTextAndElleTransportRoundTrips(@TempDir Path dir) throws Exception {
        History<Long, Long> text = new History<>();
        var session = text.addSession(0);
        var txn = text.addTransaction(session, 0);
        txn.setSuccess(false);
        text.addOperation(txn, Operation.Type.WRITE, 7L, 9L);
        text.addAbortedWrite(7L, 9L);
        text.addAbortedWrite(3L, 4L);

        Path textOut = dir.resolve("aborted.txt");
        new history.serializer.TextHistorySerializer().serializeHistory(text, textOut.toString());
        History<Long, Long> loaded = new history.loader.TextHistoryLoader().loadHistory(textOut.toString());
        assertEquals(text.getAbortedWrites(), loaded.getAbortedWrites());

        History<Integer, ElleValue> elle = new History<>();
        elle.addAbortedWrite(2, new ElleValue(null, java.util.List.of(1, 2)));
        Path elleOut = dir.resolve("transport.json");
        history.serializer.ElleMemoryTransport.write(elle, elleOut);
        History<Integer, ElleValue> restored = history.serializer.ElleMemoryTransport.read(elleOut);
        assertEquals(elle.getAbortedWrites(), restored.getAbortedWrites());
        assertNotNull(restored.getAbortedWrites().iterator().next().getValue());
    }
}
