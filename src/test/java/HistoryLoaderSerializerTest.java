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
