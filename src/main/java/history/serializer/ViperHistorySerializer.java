package history.serializer;

import com.fasterxml.jackson.databind.ObjectMapper;
import history.History;
import history.Operation;
import history.RangeHistory;
import history.Session;
import history.Transaction;
import lombok.Data;
import lombok.SneakyThrows;
import org.apache.commons.io.FileUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

public class ViperHistorySerializer implements HistorySerializer<Long, Long> {

    @SneakyThrows
    private String transactionToString(Transaction<Long, Long> txn) {
        List<List<Object>> ops = new ArrayList<>();
        txn.getOps().forEach(op -> {
            ops.add(List.of(op.getType() == Operation.Type.READ ? "r" : "w", op.getKey(), op.getValue(), txn.isSuccess()));
        });
        ObjectMapper mapper = new ObjectMapper();
        return mapper.writeValueAsString(new Txn(ops)) + "\n";
    }

    private String sessionToString(Session<Long, Long> session) {
        return session.getTransactions().stream()
                .map(this::transactionToString)
                .collect(Collectors.joining());
    }

    /**
     * Serializes the given history into a JSON string and writes it to a dir.
     *
     * @param history the history object to be serialized
     * @param path    the dir of the file to write the serialized JSON string to
     */
    @Override
    @SneakyThrows
    public void serializeHistory(History<Long, Long> history, String path) {
        Path dir = Paths.get(path);
        FileUtils.deleteDirectory(dir.toFile());
        Files.createDirectories(dir);

        history.getSessions().forEach((sid, session) -> {
            String filename = String.format("J%d.log", sid + 24);
            Path file = Paths.get(path, filename);
            try {
                Files.writeString(file, sessionToString(session), StandardOpenOption.CREATE);
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        });
    }

    /** Viper JSON uses one line per transaction and a dedicated global scan for the initial table. */
    public static void serializeRange(RangeHistory history, Path dir) throws IOException {
        if (history.incompleteReason() != null || history.viperLimitation() != null) {
            throw new IOException("Unsupported or incomplete range history");
        }
        Files.createDirectories(dir);
        var init = List.of("range", "nil", "nil", history.initial().rows, List.of());
        var row = history.insert().inserted;
        // For this proven-fresh key a committed INSERT is a successful write.
        // ALGO 6 builds missing-key range edges for w, but not for i.
        var insert = List.of("w", row.getId(), row.getVal(), true);
        var initial = new LinkedHashMap<String, Object>();
        initial.put("isInitial", true);
        initial.put("value", List.of(init));
        var sessions = List.of(initial,
                Map.of("value", List.of(scan(history.first()), scan(history.second()))),
                Map.of("value", List.of(insert)));
        for (int i = 0; i < sessions.size(); i++) {
            Files.writeString(dir.resolve("J" + i + ".log"), RangeHistory.JSON.writeValueAsString(sessions.get(i))
                    + "\n", StandardOpenOption.CREATE_NEW);
        }
    }

    private static List<Object> scan(RangeHistory.Event event) {
        return List.of("range", event.lower, event.upper, event.rows, List.of());
    }

    @Data
    static class Txn {
        private final List<List<Object>> value;
    }
}
