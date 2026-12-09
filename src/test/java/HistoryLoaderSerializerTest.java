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
}
