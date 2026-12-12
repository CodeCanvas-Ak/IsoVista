package collector;

import com.fasterxml.jackson.databind.ObjectMapper;
import config.Config;
import history.History;
import history.Operation;
import history.Transaction;
import history.serializer.TextHistorySerializer;
import util.HistoryFingerprint;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

/** One plan execution. The incomplete marker survives interruption, failed collection and failed publication. */
public final class Capture implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final long origin = System.nanoTime();
    private final Path directory;
    private final String id;
    private final Map<String, Object> summary = new LinkedHashMap<>();
    private final Map<Long, String> outcomes = new TreeMap<>();
    private final BufferedWriter trace;
    private final Schedule schedule;
    private boolean published;

    public Capture(Path root, String id, String planFile, String planHash, Properties config,
                   History<Long, Long> pending, Path schedulePath, boolean record) throws IOException {
        this.id = id;
        directory = Files.createDirectories(root.resolve("captures")).resolve(id);
        Files.createDirectory(directory);
        Files.createFile(directory.resolve("incomplete"));
        summary.put("schema_version", 1);
        summary.put("capture_id", id);
        summary.put("plan_file", planFile);
        summary.put("plan_sha256", planHash);
        summary.put("db_type", config.getProperty(Config.DB_TYPE));
        summary.put("requested_isolation", config.getProperty(Config.DB_ISOLATION));
        String initial = "POSTGRES".equalsIgnoreCase(config.getProperty(Config.DB_TYPE))
                ? "empty_missing_zero" : "preloaded_zero";
        summary.put("initial_state", "smallbank".equals(config.getProperty(Config.WORKLOAD_TYPE))
                ? "preloaded_balances_zero_versions" : initial);
        summary.put("trace_enabled", record);
        for (long txn : pending.getTransactions().keySet()) outcomes.put(txn, "not_started");
        summary.put("planned", outcomes.size());
        summary.put("outcomes", outcomes);
        if (schedulePath != null) {
            byte[] bytes = Files.readAllBytes(schedulePath);
            schedule = new Schedule(bytes, pending);
            Files.write(directory.resolve("schedule.json"), bytes);
            summary.put("schedule_sha256", HistoryFingerprint.sha256(bytes));
        } else {
            schedule = null;
        }
        trace = record ? Files.newBufferedWriter(directory.resolve("trace.jsonl"), StandardOpenOption.CREATE_NEW) : null;
    }

    void bankReport(Map<String, Object> report) {
        summary.put("smallbank", report);
    }

    long now() { return System.nanoTime() - origin; }

    synchronized void session(long session, Connection connection, int maxAttempts) throws SQLException {
        var meta = connection.getMetaData();
        summary.put("database_version", meta.getDatabaseProductVersion());
        summary.put("driver_version", meta.getDriverVersion());
        summary.put("max_attempts", maxAttempts);
        int actual = connection.getTransactionIsolation();
        summary.put("jdbc_isolation", actual);
        event(Map.of("record_type", "session", "capture_id", id, "session_id", session, "jdbc_isolation", actual));
    }

    synchronized void begin(Transaction<Long, Long> txn, int attempt) {
        outcomes.put(txn.getId(), "in_progress");
        if (trace != null) event(base(txn, attempt, "begin", now()));
    }

    void before(Transaction<Long, Long> txn, int attempt, Operation<Long, Long> op) throws InterruptedException {
        if (schedule != null && schedule.waitsAt(txn.getId(), op.getId() + 1)) {
            long started = now();
            try {
                schedule.await(txn.getId(), op.getId() + 1);
            } finally {
                var entry = base(txn, attempt, "wait", started);
                entry.put("op_id", op.getId() + 1);
                entry.put("end_ns", now());
                event(entry);
            }
        }
        if (trace != null) {
            var entry = base(txn, attempt, "request", now());
            entry.put("op_id", op.getId() + 1);
            entry.put("type", op.getType().name().toLowerCase(Locale.ROOT));
            entry.put("key", op.getKey());
            if (op.getType() == Operation.Type.WRITE) entry.put("value", op.getValue());
            event(entry);
        }
    }

    void operation(Transaction<Long, Long> txn, int attempt, Operation<Long, Long> op, long start, int rows) {
        operation(txn, attempt, op, start, rows, null);
    }

    void operation(Transaction<Long, Long> txn, int attempt, Operation<Long, Long> op, long start, int rows, Long cents) {
        if (trace != null) {
            var entry = base(txn, attempt, "operation", start);
            if (cents != null) entry.put("cents", cents);
            entry.put("op_id", op.getId() + 1);
            entry.put("type", op.getType().name().toLowerCase(Locale.ROOT));
            entry.put("key", op.getKey());
            entry.put("value", op.getValue());
            entry.put("rows", rows);
            entry.put("end_ns", now());
            event(entry);
        }
        if (schedule != null) schedule.signal(txn.getId(), op.getId() + 1);
    }

    void boundary(Transaction<Long, Long> txn, int attempt, String type) {
        if (trace != null) event(base(txn, attempt, type, now()));
    }

    void rollback(Transaction<Long, Long> txn, int attempt, long start) {
        if (trace == null) return;
        var entry = base(txn, attempt, "rollback", start);
        entry.put("end_ns", now());
        event(entry);
    }

    synchronized void finish(Transaction<Long, Long> txn, int attempt, long start, String status, Exception error) {
        long end = now();
        outcomes.put(txn.getId(), status);
        if (schedule != null) {
            if ("committed".equals(status)) schedule.signal(txn.getId(), 0);
            else schedule.abort(txn.getId());
        }
        if (trace == null) return;
        var entry = base(txn, attempt, "transaction", start);
        entry.put("status", status);
        entry.put("type", status.startsWith("commit") ? "commit" : "rollback");
        entry.put("end_ns", end);
        if (error != null) {
            entry.put("error_type", error.getClass().getSimpleName());
            if (error instanceof SQLException) entry.put("sql_state", ((SQLException) error).getSQLState());
        }
        event(entry);
    }

    void cancel() {
        if (schedule != null) schedule.cancel();
    }

    private Map<String, Object> base(Transaction<Long, Long> txn, int attempt, String kind, long start) {
        var entry = new LinkedHashMap<String, Object>();
        entry.put("record_type", kind);
        entry.put("capture_id", id);
        entry.put("session_id", txn.getSession().getId());
        entry.put("txn_id", txn.getId());
        entry.put("attempt", attempt);
        entry.put("start_ns", start);
        return entry;
    }

    private synchronized void event(Map<String, Object> entry) {
        if (trace == null) return;
        try {
            trace.write(JSON.writeValueAsString(entry));
            trace.write('\n');
            // Bound the unflushed tail without a filesystem round trip for every event.
            if ("transaction".equals(entry.get("record_type"))) trace.flush();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public Map<String, Object> publish(History<Long, Long> observed) throws IOException {
        if (trace != null) trace.close();
        if (schedule != null) {
            if (!schedule.complete()) throw new IOException("Incomplete schedule");
            summary.put("schedule_complete", true);
        }
        long committed = Collections.frequency(outcomes.values(), "committed");
        if (committed == 0 || committed + Collections.frequency(outcomes.values(), "aborted") != outcomes.size()
                || committed + 1 != observed.getTransactions().size() || observed.getTransaction(0) == null) {
            throw new IOException("Transaction totals do not reconcile");
        }
        var writes = new HashSet<List<Long>>();
        for (var txn : observed.getTransactions().values()) {
            if (!txn.isSuccess() || (txn.getId() != 0 && !"committed".equals(outcomes.get(txn.getId())))) {
                throw new IOException("Unconfirmed transaction");
            }
            for (var op : txn.getOps()) {
                if (op.getValue() == null) throw new IOException("Missing observed value");
                if (op.getType() == Operation.Type.WRITE && !writes.add(List.of(op.getKey(), op.getValue()))) {
                    throw new IOException("Duplicate write");
                }
            }
        }
        for (var op : observed.getOperations()) {
            if (op.getType() == Operation.Type.READ && !writes.contains(List.of(op.getKey(), op.getValue()))) {
                throw new IOException("Read has no confirmed source");
            }
        }
        Path history = directory.resolve("history.txt");
        new TextHistorySerializer().serializeHistory(observed, history.toString());
        String hash = HistoryFingerprint.sha256(history);
        summary.put("history_sha256", hash);
        summary.put("committed", committed);
        summary.put("elapsed_ns", now());
        if (trace != null) summary.put("trace_bytes", Files.size(directory.resolve("trace.jsonl")));
        summary.put("status", "complete");
        JSON.writeValue(directory.resolve("capture.json").toFile(), summary);
        Files.delete(directory.resolve("incomplete"));
        published = true;
        return Map.of("capture_id", id, "plan_sha256", summary.get("plan_sha256"),
                "history_path", "captures/" + id + "/history.txt", "history_sha256", hash);
    }

    @Override
    public void close() throws IOException {
        if (trace != null) trace.close();
        if (!published) {
            summary.put("status", "incomplete");
            if (schedule != null) summary.put("schedule_complete", schedule.complete());
            JSON.writeValue(directory.resolve("capture.json").toFile(), summary);
        }
    }
}
