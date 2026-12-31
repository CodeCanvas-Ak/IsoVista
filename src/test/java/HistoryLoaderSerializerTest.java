import history.History;
import history.Operation;
import history.loader.ElleHistoryLoader.ElleValue;
import history.Transaction;
import history.loader.TextHistoryLoader;
import history.serializer.TextHistorySerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class HistoryLoaderSerializerTest {
    @Test
    public void testHistoryLoaderAndSerializer(@TempDir Path tempDir) {
        String currentDirectory = System.getProperty("user.dir") + "/src/test/java/resources/";
        String tempFilePath = tempDir.resolve("round_trip_history.txt").toString();

        TextHistoryLoader historyLoader = new TextHistoryLoader();
        History<Long, Long> history = historyLoader.loadHistory(currentDirectory + "sample_history.txt");
        history.addAbortedWrite(42L, 7L);

        TextHistorySerializer historySerializer = new TextHistorySerializer();
        historySerializer.serializeHistory(history, tempFilePath);

        History<Long, Long> loadedHistory = historyLoader.loadHistory(tempFilePath);

        assertEquals(history, loadedHistory);
        assertEquals(history.getAbortedWrites(), loadedHistory.getAbortedWrites());
        assertEquals(history.getTransactions().keySet(), loadedHistory.getTransactions().keySet());
        for (long txnId : history.getTransactions().keySet()) {
            assertEquals(history.getTransaction(txnId).getOps(), loadedHistory.getTransaction(txnId).getOps());
        }
    }

    @Test
    public void loadedTransactionsAreCommittedForCheckers(@TempDir Path tempDir) throws IOException {
        Path historyPath = tempDir.resolve("committed_history.txt");
        Files.writeString(historyPath, "w(1,1,0,0)\nr(1,1,1,1)\nw(9,9,2,-1)\n");

        History<Long, Long> history = new TextHistoryLoader().loadHistory(historyPath.toString());

        assertEquals(2, history.getTransactions().size());
        assertTrue(history.getTransactions().values().stream().allMatch(txn -> txn.isSuccess()));
        assertEquals(1, history.getAbortedWrites().size());
    }

    @Test
    public void roundTripPreservesSessionAndOperationOrder(@TempDir Path tempDir) throws IOException {
        Path original = tempDir.resolve("original.txt");
        Files.writeString(original, "w(1,11,9,10)\nw(1,12,4,1)\nr(1,11,9,10)\n"
                + "w(1,13,9,2)\nr(1,13,4,11)\nw(19,99,78,-1)\n");

        var loader = new TextHistoryLoader();
        var history = loader.loadHistory(original.toString());
        Path archived = tempDir.resolve("archived.txt");
        new TextHistorySerializer().serializeHistory(history, archived.toString());
        var reloaded = loader.loadHistory(archived.toString());

        assertEquals(List.of(10L, 2L), transactionIds(reloaded, 0));
        assertEquals(List.of(1L, 11L), transactionIds(reloaded, 1));
        assertEquals(history.getTransaction(10).getOps(), reloaded.getTransaction(10).getOps());
        assertEquals(history.getAbortedWrites(), reloaded.getAbortedWrites());
    }

    @Test
    public void sameTransactionIdInDifferentSessionsIsRejected(@TempDir Path tempDir) throws IOException {
        Path path = tempDir.resolve("conflicting-sessions.txt");
        Files.writeString(path, "w(1,1,7,3)\nr(1,1,19,3)\n");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new TextHistoryLoader().loadHistory(path.toString()));

        assertTrue(error.getMessage().contains("line 2"));
        assertTrue(error.getMessage().contains("Transaction 3"));
    }

    @Test
    public void nativeHistoryKeepsItsLayoutAndRejectsUnsupportedOrder(@TempDir Path tempDir) throws IOException {
        Path original = tempDir.resolve("original.txt");
        Path nativeInput = tempDir.resolve("native.txt");
        var loader = new TextHistoryLoader();
        var serializer = new TextHistorySerializer();

        Files.writeString(original, "w(1,1,0,0)\nw(1,3,0,2)\nw(1,2,1,1)\n");
        serializer.serializeForNative(loader.loadHistory(original.toString()), nativeInput.toString());
        assertEquals(List.of("w(1,1,0,0)", "w(1,2,1,1)", "w(1,3,0,2)"), Files.readAllLines(nativeInput));

        Files.writeString(original, "w(1,1,0,0)\nw(1,3,0,12)\n"
                + "w(1,2,1,8)\nr(1,2,1,8)\nw(2,9,0,-1)\n");
        var sparse = loader.loadHistory(original.toString());
        serializer.serializeForNative(sparse, nativeInput.toString());
        assertEquals(List.of("w(1,1,0,0)", "w(1,2,1,1)", "r(1,2,1,1)",
                "w(1,3,0,2)", "w(2,9,0,-1)"), Files.readAllLines(nativeInput));
        assertTrue(sparse.getTransactions().containsKey(12L));

        Files.writeString(original, "w(1,1,0,0)\nw(1,3,0,2)\nw(1,2,0,1)\n");
        assertThrows(IllegalArgumentException.class,
                () -> serializer.serializeForNative(loader.loadHistory(original.toString()), nativeInput.toString()));

        Files.writeString(original, "w(1,1,0,1)\n");
        assertThrows(IllegalArgumentException.class,
                () -> serializer.serializeForNative(loader.loadHistory(original.toString()), nativeInput.toString()));
    }

    @Test
    public void elleInitializationDoesNotChangeTheSharedHistory() {
        var history = new History<Integer, ElleValue>();
        var transaction = history.addTransaction(history.addSession(0), 0);
        history.addOperation(transaction, Operation.Type.WRITE, 1, new ElleValue(2, null));
        history.addAbortedWrite(1, new ElleValue(3, null));

        var first = history.withElleInitialization();
        var second = history.withElleInitialization();

        assertEquals(1, history.getTransactions().size());
        assertEquals(2, first.getTransactions().size());
        assertEquals(first.getTransactions().keySet(), second.getTransactions().keySet());
        assertNotSame(history.getTransaction(0), first.getTransaction(0));
        assertEquals(history.getTransaction(0).getOps(), first.getTransaction(0).getOps());
        assertEquals(history.getAbortedWrites(), first.getAbortedWrites());
        assertTrue(first.getTransaction(1).isSuccess());
    }

    private static List<Long> transactionIds(History<Long, Long> history, long sessionId) {
        return history.getSession(sessionId).getTransactions().stream()
                .map(Transaction::getId)
                .collect(Collectors.toList());
    }

    @Test
    public void invalidHistoryReportsLineNumber(@TempDir Path tempDir) throws IOException {
        Path historyPath = tempDir.resolve("invalid_history.txt");
        Files.writeString(historyPath, "w(1,1,0,0)\nnot-a-history\n");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new TextHistoryLoader().loadHistory(historyPath.toString()));

        assertTrue(error.getMessage().contains("line 2"));
    }

    @Test
    void elleErrorValuesInScalarStringAndNestedVectorFormsDoNotBreakFollowingTransactions(@TempDir Path tempDir)
            throws IOException {
        Path file = tempDir.resolve("errors.edn");
        Files.writeString(file, String.join("\n",
                "{:index 0, :type :ok, :process 10, :value [[:append 0 1]]}",
                "{:index 1, :type :fail, :process 11, :value [[:append 0 2]], :error :quorum}",
                "{:index 2, :type :fail, :process 12, :value [[:append 1 3]], :error [:abort [:timeout, \"close, ] bracket\"]], :time 99}",
                "{:index 3, :type :fail, :process 13, :value [[:append 1 4]], :error \"timeout, ] retry\"}",
                "{:index 4, :type :ok, :process 14, :value [[:append 0 5]]}",
                ""));

        History<Integer, ElleValue> history = new history.loader.ElleHistoryLoader().loadHistory(file.toString());

        assertEquals(2, history.getTransactions().size(), "only :ok records become transactions");
        assertTrue(history.getTransactions().values().stream().allMatch(Transaction::isSuccess),
                ":ok transactions loaded from Elle must be marked committed");
        assertEquals(3, history.getAbortedWrites().size(), "all three :fail writes are recorded as aborted");
        assertEquals(java.util.Set.of(0L, 4L), history.getSessions().keySet(),
                "processes 10..14 must map in encounter order to sessions 0..4 (proving every :error value advanced cleanly)");
        assertEquals(1, history.getSession(0L).getTransactions().size());
        assertEquals(List.of(1L), history.getSession(4L).getTransactions().stream().map(Transaction::getId).collect(Collectors.toList()));
        assertEquals("ElleAppend(5)", history.getSession(4L).getTransactions().get(0).getOps().get(0).getValue().toString());
    }

    @Test
    void elleStandardSerializerOutputReadsBackCleanlyAndPreservesAllCommittedOperations(@TempDir Path tempDir)
            throws IOException {
        String edn = String.join("\n",
            "{:index 0, :type :invoke, :process 0, :value [:append 1 10]}",
            "{:index 1, :type :ok, :process 0, :value [ [:append 1 10] [:append 2 20] ]}",
            "{:index 2, :type :invoke, :process 1, :value [:r 1 nil]}",
            "{:index 3, :type :ok, :process 1, :value [ [:r 1 [ 10 20 ]] [:r 3 []] [:r 4 nil] ]}",
            "{:index 4, :type :fail, :process 2, :value [ [:append 1 999] ]}",
            "{:index 5, :type :ok, :process 0, :value [ [:append 5 50 ] ]}");
        Path originalFile = tempDir.resolve("elle-rt-original.edn");
        Files.writeString(originalFile, edn);
        var original = new history.loader.ElleHistoryLoader().loadHistory(originalFile.toString());
        assertEquals(3, original.getTransactions().size());
        assertEquals(1, original.getAbortedWrites().size());
        assertEquals(new java.util.HashSet<>(java.util.List.of(0L, 1L)), original.getSessions().keySet());

        Path serFile = tempDir.resolve("elle-rt-serialized.edn");
        new history.serializer.ElleHistorySerializer().serializeHistory(original, serFile.toString());
        var reloaded = new history.loader.ElleHistoryLoader().loadHistory(serFile.toString());

        assertEquals(original.getSessions().size(), reloaded.getSessions().size());
        assertEquals(original.getSessions().keySet(), reloaded.getSessions().keySet());
        assertEquals(original.getTransactions().size(), reloaded.getTransactions().size());
        for (long i = 0; i < original.getTransactions().size(); i++) {
            var origTxn = original.getTransactions().get(i);
            var newTxn = reloaded.getTransactions().get(i);
            org.junit.jupiter.api.Assertions.assertNotNull(newTxn, "missing reloaded txn " + i);
            assertEquals(origTxn.getSession().getId(), newTxn.getSession().getId());
            assertTrue(newTxn.isSuccess());
            assertEquals(origTxn.getOps().size(), newTxn.getOps().size(), "op count mismatch in txn " + i);
            for (int j = 0; j < origTxn.getOps().size(); j++) {
                var o1 = origTxn.getOps().get(j);
                var o2 = newTxn.getOps().get(j);
                assertEquals(o1.getType(), o2.getType());
                assertEquals(o1.getKey(), o2.getKey());
                assertEquals(o1.getValue(), o2.getValue(), "ElleValue round-trip mismatch at txn " + i + " op " + j);
                assertEquals(o1.getValue().getList() == null, o2.getValue().getList() == null);
            }
        }
        var readOps = reloaded.getTransactions().get(1L).getOps();
        assertEquals(java.util.List.of(10, 20), readOps.get(0).getValue().getList());
        assertEquals(java.util.List.of(), readOps.get(1).getValue().getList());
        org.junit.jupiter.api.Assertions.assertNull(readOps.get(1).getValue().getLastElement());
        org.junit.jupiter.api.Assertions.assertNotNull(readOps.get(1).getValue().getList());
    }

    @Test
    void elleLoaderAcceptsSpacesBeforeEventBracketsTabsAndCrLf(@TempDir Path tempDir) throws IOException {
        String edn = "  {:index 1, :type :ok, :process 10, :value [ [ :r 1 [ 5 8 ] ] [ :append 2 42 ] [ :r 3 nil ] ] }\r\n"
            + "\t{:type :fail, :process 11, :value [ [:append 2 99 ] ]}\r\n"
            + "{:index 3, :type :ok, :process 10, :value [ [:r 1 [8 ] ] ]}\r\n";
        Path p = tempDir.resolve("elle-ws.edn");
        Files.writeString(p, edn);
        var history = new history.loader.ElleHistoryLoader().loadHistory(p.toString());
        assertEquals(2, history.getTransactions().size());
        assertEquals(java.util.List.of(0L), new java.util.ArrayList<>(history.getSessions().keySet()));
        assertEquals(1, history.getAbortedWrites().size());

        var ops0 = history.getTransactions().get(0L).getOps();
        assertEquals(new history.loader.ElleHistoryLoader.ElleValue(8, java.util.List.of(5, 8)), ops0.get(0).getValue());
        assertEquals(new history.loader.ElleHistoryLoader.ElleValue(42, null), ops0.get(1).getValue());
        assertEquals(new history.loader.ElleHistoryLoader.ElleValue(null, java.util.List.of()), ops0.get(2).getValue());
    }

    @Test
    void elleLoaderRejectsMalformedAndTruncatedInputsExplicitly(@TempDir Path tempDir) {
        String[] badInputs = {
            "{:type :ok, :process 0, :value [ [:append 1 2]]",
            "{:type :ok, :process 0, :value [ [:append 1 2]",
            "{:type :ok, :process 0, :value [ [:r 1 [1, 2",
            "{:type :ok, :process 0, :value [ [:r 1 [1 2] ] }",
            "{:type :ok, :process",
            "{:type :ok, :process 0, :value [ [:bogus 1 2] ]}",
            "{:type :ok, :process 0, :value [ [ ] ]}",
            "{:type :ok, :process 0}",
            "not an edn map at all",
        };
        for (String bad : badInputs) {
            boolean threw = false;
            try {
                Path p = tempDir.resolve("bad-" + java.util.UUID.randomUUID() + ".edn");
                Files.writeString(p, bad);
                new history.loader.ElleHistoryLoader().loadHistory(p.toString());
            } catch (RuntimeException | AssertionError | java.io.IOException expected) {
                threw = true;
            }
            assertTrue(threw, "Malformed/truncated EDN must be rejected rather than silently accepted: " + bad);
        }
    }

    @Test
    void elleMemoryTransportRoundTripsEveryFieldWithoutLoss(@TempDir Path tempDir) throws Exception {
        var originalHistory = new history.History<Integer, history.loader.ElleHistoryLoader.ElleValue>();
        var s42 = new history.Session<Integer, history.loader.ElleHistoryLoader.ElleValue>(42L);
        originalHistory.getSessions().put(42L, s42);
        var s7 = new history.Session<Integer, history.loader.ElleHistoryLoader.ElleValue>(7L);
        originalHistory.getSessions().put(7L, s7);

        var t55 = new history.Transaction<Integer, history.loader.ElleHistoryLoader.ElleValue>(55L, s42);
        t55.setSuccess(false);
        t55.getOps().add(new history.Operation<>(history.Operation.Type.WRITE, 10,
                new history.loader.ElleHistoryLoader.ElleValue(1, null), t55, 99));
        t55.getOps().add(new history.Operation<>(history.Operation.Type.READ, 10,
                new history.loader.ElleHistoryLoader.ElleValue(2, java.util.List.of(1, 2)), t55, 7));
        t55.getOps().add(new history.Operation<>(history.Operation.Type.READ, 11,
                new history.loader.ElleHistoryLoader.ElleValue(null, new java.util.ArrayList<>()), t55, 3));
        s42.getTransactions().add(t55);

        var t100 = new history.Transaction<Integer, history.loader.ElleHistoryLoader.ElleValue>(100L, s7);
        t100.setSuccess(true);
        t100.getOps().add(new history.Operation<>(history.Operation.Type.READ, 10,
                new history.loader.ElleHistoryLoader.ElleValue(2, java.util.List.of(9, 2)), t100, 0));
        t100.getOps().add(new history.Operation<>(history.Operation.Type.WRITE, 12,
                new history.loader.ElleHistoryLoader.ElleValue(null, null), t100, 1));
        s7.getTransactions().add(t100);

        originalHistory.getTransactions().put(100L, t100);
        originalHistory.getTransactions().put(55L, t55);
        originalHistory.addAbortedWrite(10, new history.loader.ElleHistoryLoader.ElleValue(3, null));
        originalHistory.addAbortedWrite(20, new history.loader.ElleHistoryLoader.ElleValue(2, java.util.List.of(1, 2)));
        originalHistory.getKeySet().add(10);
        originalHistory.getKeySet().add(20);
        originalHistory.getKeySet().add(777);

        Path file = tempDir.resolve("transport-rt.elle.json");
        history.serializer.ElleMemoryTransport.write(originalHistory, file);
        var copy = history.serializer.ElleMemoryTransport.read(file);

        assertEquals(new java.util.ArrayList<>(originalHistory.getSessions().keySet()),
                new java.util.ArrayList<>(copy.getSessions().keySet()));
        assertEquals(new java.util.ArrayList<>(originalHistory.getTransactions().keySet()),
                new java.util.ArrayList<>(copy.getTransactions().keySet()));
        assertEquals(55L, copy.getSessions().get(42L).getTransactions().get(0).getId());
        org.junit.jupiter.api.Assertions.assertFalse(copy.getTransactions().get(55L).isSuccess());
        assertTrue(copy.getTransactions().get(100L).isSuccess());
        for (long k : java.util.List.of(55L, 100L)) {
            var o = originalHistory.getTransactions().get(k).getOps();
            var n = copy.getTransactions().get(k).getOps();
            assertEquals(o.size(), n.size());
            for (int i = 0; i < o.size(); i++) {
                assertEquals(o.get(i).getId(), n.get(i).getId());
                assertEquals(o.get(i).getType(), n.get(i).getType());
                assertEquals(o.get(i).getKey(), n.get(i).getKey());
                assertEquals(o.get(i).getValue(), n.get(i).getValue());
                assertEquals(o.get(i).getValue().getList() == null, n.get(i).getValue().getList() == null);
            }
        }
        assertEquals(originalHistory.getAbortedWrites(), copy.getAbortedWrites());
        assertEquals(originalHistory.getKeySet(), copy.getKeySet());
        assertEquals(new java.util.ArrayList<>(originalHistory.getKeySet()), new java.util.ArrayList<>(copy.getKeySet()));

        assertEquals(probetest.PolySIProbeChecker.describeElle(originalHistory.withElleInitialization()),
                probetest.PolySIProbeChecker.describeElle(copy.withElleInitialization()));
    }

    @Test
    void elleMemoryTransportRejectsForeignOrCorruptFormat(@TempDir Path tempDir) throws Exception {
        Path bad = tempDir.resolve("foreign.json");
        Files.writeString(bad, "{\"format\": \"other\"}");
        assertThrows(IllegalArgumentException.class,
                () -> history.serializer.ElleMemoryTransport.read(bad));
        Files.writeString(bad, "{not-json");
        assertThrows(java.io.IOException.class,
                () -> history.serializer.ElleMemoryTransport.read(bad));
    }

    @Test
    void elleLoaderReuseDoesNotLeakProcessMappingsAcrossFiles(@TempDir Path tempDir) throws IOException {
        Path firstFile = tempDir.resolve("first.edn");
        Path secondFile = tempDir.resolve("second.edn");
        Files.writeString(firstFile,
                "{:index 0, :type :ok, :process 100, :value [[:append 0 11]]}\n"
                        + "{:index 1, :type :ok, :process 7, :value [[:append 0 12]]}\n");
        Files.writeString(secondFile,
                "{:index 0, :type :ok, :process 7, :value [[:append 0 21]]}\n"
                        + "{:index 1, :type :ok, :process 8, :value [[:append 0 22]]}\n");

        history.loader.ElleHistoryLoader loader = new history.loader.ElleHistoryLoader();
        History<Integer, ElleValue> first = loader.loadHistory(firstFile.toString());
        History<Integer, ElleValue> second = loader.loadHistory(secondFile.toString());

        assertEquals(java.util.Set.of(0L, 1L), second.getSessions().keySet(),
                "a second load must restart process-to-session numbering from 0");
        assertEquals(Integer.valueOf(21), second.getSession(0L).getTransactions().get(0).getOps().get(0).getValue().getLastElement(),
                "process 7 in the second file must be session 0, not the session it had in the first file");
        assertEquals(Integer.valueOf(22), second.getSession(1L).getTransactions().get(0).getOps().get(0).getValue().getLastElement());
        assertEquals(2, first.getTransactions().size(), "later loads must not mutate previously returned histories");
    }
}
