package collector;

import config.Config;
import generator.PredicatePlan;
import history.PredicateHistory;
import util.HistoryFingerprint;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import static history.PredicateHistory.JSON;

/** Two overlapping JDBC transactions. Return from each blocking call is the next synchronization point. */
public abstract class PredicateCollector<P extends PredicatePlan, E> {
    private final PredicateHistory<E> history;
    private final long start = System.nanoTime();
    protected final Map<String, Object> summary = new LinkedHashMap<>();

    protected PredicateCollector(PredicateHistory<E> history, String format) {
        this.history = history;
        history.format = format;
        history.events = new ArrayList<>();
    }

    protected abstract E initialize(Connection setup, P plan, Tables tables) throws SQLException;
    protected abstract E read(Connection reader, P plan, String name) throws SQLException;
    protected abstract E write(Connection writer, P plan) throws SQLException;
    protected abstract E commit(String name);

    /** Optional audit on the setup connection after both commits, before private tables are dropped. */
    protected void auditFinal(Connection setup, P plan) throws SQLException {}

    protected static PreparedStatement prepareSql(Connection db, String sql, Object... args) throws SQLException {
        var s = db.prepareStatement(sql);
        try {
            s.setQueryTimeout(30);
            for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
            return s;
        } catch (SQLException failure) {
            s.close();
            throw failure;
        }
    }

    protected static int changeOne(Connection db, String sql, Object... args) throws SQLException {
        try (var s = prepareSql(db, sql, args)) {
            int affected = s.executeUpdate();
            if (affected != 1) throw new SQLException("Expected exactly one affected row");
            return affected;
        }
    }

    /** Track only successfully created private tables, including partial setup failures. */
    protected static final class Tables implements AutoCloseable {
        private final Statement ddl;
        private final List<String> names = new ArrayList<>();

        Tables(Statement ddl) { this.ddl = ddl; }

        void create(String table, String columns) throws SQLException {
            ddl.executeUpdate("CREATE TABLE " + table + " (" + columns + ")");
            names.add(table);
        }

        public void close() throws SQLException {
            SQLException error = null;
            for (String table : names) {
                try {
                    ddl.executeUpdate("DROP TABLE " + table);
                } catch (SQLException failure) {
                    if (error == null) error = failure;
                    else error.addSuppressed(failure);
                }
            }
            if (error != null) throw error;
        }
    }

    public Map<String, Object> collect(Path root, Properties config, P plan, String planFile)
            throws Exception {
        String db = config.getProperty(Config.DB_TYPE);
        var level = IsolationLevel.valueOf(config.getProperty(Config.DB_ISOLATION));
        if (!history.events.isEmpty()) throw new IllegalStateException("Predicate collector already used");
        if (!Set.of("H2", "POSTGRES-SAVE").contains(db)
                || !Set.of(IsolationLevel.TRANSACTION_READ_COMMITTED,
                        IsolationLevel.TRANSACTION_REPEATABLE_READ).contains(level)) {
            throw new IllegalArgumentException("Predicate plans require H2 or POSTGRES-SAVE at RC or RR");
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
        summary.put("status", "incomplete");
        JSON.writeValue(capture.toFile(), summary);
        try (var trace = Files.newBufferedWriter(dir.resolve("trace.jsonl"));
             var setup = connect(config);
             var ddl = setup.createStatement()) {
            var meta = setup.getMetaData();
            summary.put("database_version", meta.getDatabaseProductVersion());
            summary.put("driver_version", meta.getDriverVersion());
            if (!("H2".equals(db) ? "H2" : "PostgreSQL").equals(meta.getDatabaseProductName())) {
                throw new SQLException("Database product does not match the selected predicate strategy");
            }
            ddl.executeUpdate("CREATE SCHEMA IF NOT EXISTS dbtest");
            try (var tables = new Tables(ddl)) {
                record(trace, initialize(setup, plan, tables));
                execute(config, plan, level.getConstant(), trace);
                auditFinal(setup, plan);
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

    private void execute(Properties config, P plan, int level, BufferedWriter trace) throws Exception {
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
                record(trace, read(a, plan, "a_read_1"));
                record(trace, write(b, plan));
                b.commit();
                writerCommitted = true;
                record(trace, commit("b_commit"));
                record(trace, read(a, plan, "a_read_2"));
                a.commit();
                readerCommitted = true;
                record(trace, commit("a_commit"));
            } catch (Exception failure) {
                if (!writerCommitted) rollback(b, failure);
                if (!readerCommitted) rollback(a, failure);
                throw failure;
            }
        }
    }

    private void record(BufferedWriter trace, E event) throws IOException {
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
}
