package collector;

import config.Config;
import generator.RangePlan;
import history.RangeHistory;
import history.RangeHistory.Event;
import history.RangeHistory.Row;
import util.HistoryFingerprint;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;

import static history.RangeHistory.JSON;

/** Two overlapping JDBC transactions. Return from each blocking call is the next synchronization point. */
public final class RangeCollector {
    private final String table = "dbtest.range_" + UUID.randomUUID().toString().replace("-", "");
    private final String scan = "SELECT id, val FROM " + table;
    private final String query = scan + " WHERE id BETWEEN ? AND ? ORDER BY id";
    private final String insert = "INSERT INTO " + table + " (id, val) VALUES (?, ?)";
    private final RangeHistory history = new RangeHistory();
    private final long start = System.nanoTime();
    private final Map<String, Object> summary = new LinkedHashMap<>();

    public RangeCollector() {
        history.format = RangeHistory.FORMAT;
        history.events = new ArrayList<>();
    }

    public Map<String, Object> collect(Path root, Properties config, RangePlan plan, String planFile)
            throws Exception {
        String db = config.getProperty(Config.DB_TYPE);
        var level = IsolationLevel.valueOf(config.getProperty(Config.DB_ISOLATION));
        if (!history.events.isEmpty()) throw new IllegalStateException("Range collector already used");
        if (!Set.of("H2", "POSTGRES-SAVE").contains(db)
                || !Set.of(IsolationLevel.TRANSACTION_READ_COMMITTED,
                        IsolationLevel.TRANSACTION_REPEATABLE_READ).contains(level)) {
            throw new IllegalArgumentException("Range plans require H2 or POSTGRES-SAVE at RC or RR");
        }
        Path dir = Files.createDirectories(root.resolve("captures")).resolve("capture-1");
        Files.createDirectory(dir);
        Path marker = Files.createFile(dir.resolve("incomplete"));
        Path capture = dir.resolve("capture.json");
        summary.put("schema_version", 1);
        summary.put("capture_id", "capture-1");
        summary.put("plan_file", planFile);
        summary.put("plan_sha256", plan.instanceId());
        summary.put("db_type", db);
        summary.put("requested_isolation", level);
        summary.put("select_sql", query);
        summary.put("insert_sql", insert);
        summary.put("status", "incomplete");
        JSON.writeValue(capture.toFile(), summary);
        try (var trace = Files.newBufferedWriter(dir.resolve("trace.jsonl"));
             var setup = connect(config);
             var ddl = setup.createStatement()) {
            var meta = setup.getMetaData();
            summary.put("database_version", meta.getDatabaseProductVersion());
            summary.put("driver_version", meta.getDriverVersion());
            if (!("H2".equals(db) ? "H2" : "PostgreSQL").equals(meta.getDatabaseProductName())) {
                throw new SQLException("Database product does not match the selected range strategy");
            }
            ddl.executeUpdate("CREATE SCHEMA IF NOT EXISTS dbtest");
            ddl.executeUpdate("CREATE TABLE " + table + " (id BIGINT PRIMARY KEY, val BIGINT NOT NULL)");
            try (AutoCloseable cleanup = () -> ddl.executeUpdate("DROP TABLE " + table)) {
                for (Row row : plan.initial()) insert(setup, row);
                List<Row> initial = read(setup, null);
                if (!initial.equals(plan.initial())) throw new SQLException("Initial table disagrees with plan");
                record(trace, Event.read("initial", null, null, initial));
                execute(config, plan, level.getConstant(), trace);
            }
        } catch (Exception failure) {
            summary.put("error_type", failure.getClass().getSimpleName());
            JSON.writeValue(capture.toFile(), summary);
            throw failure;
        }
        String reason = history.incompleteReason();
        if (reason != null) throw new IOException(reason);
        Path source = dir.resolve("history.json");
        JSON.writerWithDefaultPrettyPrinter().writeValue(source.toFile(), history);
        String hash = HistoryFingerprint.sha256(source);
        summary.put("history_sha256", hash);
        summary.put("schedule_complete", true);
        summary.put("trace_enabled", true);
        summary.put("trace_sha256", HistoryFingerprint.sha256(dir.resolve("trace.jsonl")));
        summary.put("planned", 2);
        summary.put("committed", 2);
        summary.put("outcomes", Map.of("A", "committed", "B", "committed"));
        summary.put("elapsed_ns", System.nanoTime() - start);
        summary.put("status", "complete");
        JSON.writeValue(capture.toFile(), summary);
        Files.delete(marker);
        return Map.of("capture_id", "capture-1", "plan_sha256", plan.instanceId(),
                "history_path", "captures/capture-1/history.json", "history_sha256", hash);
    }

    private void execute(Properties config, RangePlan plan, int level, BufferedWriter trace) throws Exception {
        try (var a = connect(config); var b = connect(config)) {
            for (var session : List.of(a, b)) {
                session.setTransactionIsolation(level);
                if (session.getTransactionIsolation() != level) throw new SQLException("Isolation mismatch");
                session.setAutoCommit(false);
            }
            summary.put("jdbc_isolation", level);
            boolean writerCommitted = false;
            boolean readerCommitted = false;
            try {
                record(trace, Event.read("a_read_1", plan.lower(), plan.upper(), read(a, plan)));
                var write = Event.named("b_insert");
                write.inserted = plan.insert();
                write.affected_rows = insert(b, write.inserted);
                record(trace, write);
                b.commit();
                writerCommitted = true;
                record(trace, Event.named("b_commit"));
                record(trace, Event.read("a_read_2", plan.lower(), plan.upper(), read(a, plan)));
                a.commit();
                readerCommitted = true;
                record(trace, Event.named("a_commit"));
            } catch (Exception failure) {
                if (!writerCommitted) rollback(b, failure);
                if (!readerCommitted) rollback(a, failure);
                throw failure;
            }
        }
    }

    private void record(BufferedWriter trace, Event event) throws IOException {
        history.events.add(event);
        trace.write(JSON.writeValueAsString(Map.of("sequence", history.events.size(),
                "returned_ns", System.nanoTime() - start, "observation", event)));
        trace.newLine();
        trace.flush();
    }

    private static void rollback(Connection session, Exception failure) {
        try {
            session.rollback();
        } catch (SQLException e) {
            failure.addSuppressed(e);
        }
    }

    private static Connection connect(Properties config) throws SQLException {
        return DriverManager.getConnection(config.getProperty(Config.DB_URL),
                config.getProperty(Config.DB_USERNAME), config.getProperty(Config.DB_PASSWORD));
    }

    private int insert(Connection session, Row row) throws SQLException {
        try (var statement = session.prepareStatement(insert)) {
            statement.setQueryTimeout(30);
            statement.setLong(1, row.getId());
            statement.setLong(2, row.getVal());
            int affected = statement.executeUpdate();
            if (affected != 1) throw new SQLException("Insert did not affect exactly one row");
            return affected;
        }
    }

    private List<Row> read(Connection session, RangePlan range) throws SQLException {
        try (PreparedStatement statement = session.prepareStatement(range == null ? scan + " ORDER BY id" : query)) {
            statement.setQueryTimeout(30);
            if (range != null) {
                statement.setLong(1, range.lower());
                statement.setLong(2, range.upper());
            }
            var rows = new ArrayList<Row>();
            try (var result = statement.executeQuery()) {
                while (result.next()) rows.add(new Row(result.getLong(1), result.getLong(2)));
            }
            return rows;
        }
    }
}
