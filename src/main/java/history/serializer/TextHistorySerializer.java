package history.serializer;

import history.History;
import history.Operation;
import history.Session;
import history.Transaction;
import javafx.util.Pair;
import lombok.SneakyThrows;

import java.io.BufferedWriter;
import java.io.FileWriter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;

/**
 * A serializer that writes a history to a text file.
 */
public class TextHistorySerializer implements HistorySerializer<Long, Long> {
    @Override
    public void serializeHistory(History<Long, Long> history, String path) {
        var transactions = history.getSessions().values().stream()
                .sorted(Comparator.comparingLong(Session::getId))
                .flatMap(session -> session.getTransactions().stream())
                .collect(Collectors.toList());
        writeHistory(history, transactions, path, false);
    }

    /** The native checker consumes transaction IDs in order as zero-based indices. */
    public void serializeForNative(History<Long, Long> history, String path) {
        for (var session : history.getSessions().values()) {
            long previous = -1;
            for (var transaction : session.getTransactions()) {
                if (transaction.getId() <= previous) {
                    throw new IllegalArgumentException("Native text checker requires increasing transaction IDs "
                            + "within each session; session " + session.getId() + " has " + previous
                            + " before " + transaction.getId());
                }
                previous = transaction.getId();
            }
        }

        var transactions = history.getFlatTransactions();
        transactions.sort(Comparator.comparingLong(Transaction::getId));
        var first = transactions.stream().filter(transaction -> !transaction.getOps().isEmpty()).findFirst();
        if (first.isPresent() && first.get().getId() != 0) {
            throw new IllegalArgumentException("Native text checker requires transaction IDs starting at 0");
        }
        writeHistory(history, transactions, path, true);
    }

    @SneakyThrows
    private void writeHistory(History<Long, Long> history, List<Transaction<Long, Long>> transactions, String path,
                              boolean nativeIds) {
        try (var out = new BufferedWriter(new FileWriter(path))) {
            long nextNativeId = 0;
            for (var txn : transactions) {
                if (txn.getOps().isEmpty()) {
                    continue;
                }
                long txnId = nativeIds ? nextNativeId++ : txn.getId();
                for (var op : txn.getOps()) {
                    String opType = op.getType() == Operation.Type.READ ? "r" : "w";
                    long key = op.getKey();
                    long value = op.getValue();
                    long session = txn.getSession().getId();

                    out.write(String.format("%s(%d,%d,%d,%d)%n", opType, key, value, session, txnId));
                }
            }

            var abortedWrites = new ArrayList<>(history.getAbortedWrites());
            abortedWrites.sort(Comparator.comparing((Pair<Long, Long> pair) -> pair.getKey()).thenComparing(Pair::getValue));
            for (var write : abortedWrites) {
                out.write(String.format("w(%d,%d,0,-1)%n", write.getKey(), write.getValue()));
            }
        }
    }
}
