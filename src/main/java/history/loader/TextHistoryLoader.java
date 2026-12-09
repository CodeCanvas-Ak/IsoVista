package history.loader;

import history.History;
import history.Operation;
import lombok.SneakyThrows;

import java.io.BufferedReader;
import java.io.FileReader;
import java.util.HashMap;
import java.util.regex.Pattern;

public class TextHistoryLoader implements HistoryLoader<Long, Long> {
    static final String patternString = "^(r|w)\\((\\d++),(\\d++),(\\d++),(-?\\d++)\\)$";
    static final Pattern regex = Pattern.compile(patternString);

    @Override
    @SneakyThrows
    public History<Long, Long> loadHistory(String path) {
        try (var in = new BufferedReader(new FileReader(path))) {
            var history = new History<Long, Long>();
            var sessionIdMap = new HashMap<Long, Long>();
            long lineNumber = 0;
            String line;

            while ((line = in.readLine()) != null) {
                lineNumber++;
                var match = regex.matcher(line);
                if (!match.matches()) {
                    throw new IllegalArgumentException("Invalid history format at line " + lineNumber + ": " + line);
                }

                var op = match.group(1);
                var key = Long.parseLong(match.group(2));
                var value = Long.parseLong(match.group(3));
                var sourceSession = Long.parseLong(match.group(4));
                var txn = Long.parseLong(match.group(5));

                // txn == -1 => aborted
                if (txn == -1) {
                    if (op.equals("w")) {
                        history.addAbortedWrite(key, value);
                    }
                    continue;
                }

                var session = sessionIdMap.computeIfAbsent(sourceSession, ignored -> (long) sessionIdMap.size());
                var transaction = history.getTransaction(txn);
                if (transaction == null) {
                    if (history.getSession(session) == null) {
                        history.addSession(session);
                    }
                    transaction = history.addTransaction(history.getSession(session), txn);
                    transaction.setSuccess(true);
                } else if (transaction.getSession().getId() != session) {
                    throw new IllegalArgumentException("Transaction " + txn
                            + " belongs to multiple sessions at line " + lineNumber);
                }

                history.addOperation(transaction,
                        op.equals("r") ? Operation.Type.READ : Operation.Type.WRITE, key,
                        value);
            }

            return history;
        }
    }
}
