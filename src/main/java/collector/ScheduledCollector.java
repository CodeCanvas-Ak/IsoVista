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

import static history.PredicateHistory.JSON;

/** Scheduled JDBC transactions. Return from each blocking call is the next synchronization point. */
public abstract class ScheduledCollector<P extends PredicatePlan, E> {
    protected final PredicateHistory<E> history;
    protected Path captureDirectory;
    protected final long start = System.nanoTime();
    protected final Map<String, Object> summary = new LinkedHashMap<>();

    protected ScheduledCollector(PredicateHistory<E> history, String format) {
        this.history = history;
        history.format = format;
        history.events = new ArrayList<>();
    }

    protected abstract E initialize(Connection setup, P plan, Tables tables) throws SQLException;
    protected abstract Map<String, String> schedule(List<Connection> sessions, P plan, BufferedWriter trace)
            throws Exception;

    protected String productName(String db) {
        switch (db) {
            case "H2": return "H2";
            case "POSTGRES-SAVE": return "PostgreSQL";
            default: return null;
        }
    }

    protected void configureSession(Connection db, String actor, int isolation) throws SQLException {}

    protected boolean supportsSerializable(P plan) { return false; }

    protected boolean supportsIsolation(String db, IsolationLevel level, P plan) {
        return level == IsolationLevel.TRANSACTION_READ_COMMITTED
                || level == IsolationLevel.TRANSACTION_REPEATABLE_READ
                || (level == IsolationLevel.TRANSACTION_SERIALIZATION && supportsSerializable(plan));
    }

    protected void verifyServer(Connection setup) throws SQLException {}

    /** Optional audit on the setup connection after both transactions finish, before private tables are dropped. */
    protected void auditFinal(Connection setup, P plan, BufferedWriter trace) throws Exception {}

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
            create(table, columns, "");
        }

        void create(String table, String columns, String options) throws SQLException {
            ddl.executeUpdate("CREATE TABLE " + table + " (" + columns + ")" + options);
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
        if (productName(db) == null || !supportsIsolation(db, level, plan)) {
            throw new IllegalArgumentException("Unsupported database or isolation for " + plan.historyType() + ": " + db + " " + level);
        }
        Path dir = Files.createDirectories(root.resolve("captures")).resolve("capture-1");
        Files.createDirectory(dir);
        captureDirectory = dir;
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
            if (!productName(db).equals(meta.getDatabaseProductName())) {
                throw new SQLException("Database product does not match the selected predicate strategy");
            }
            verifyServer(setup);
            ddl.executeUpdate("CREATE SCHEMA IF NOT EXISTS dbtest");
            try (var tables = new Tables(ddl)) {
                record(trace, initialize(setup, plan, tables));
                execute(config, plan, level.getConstant(), trace);
                auditFinal(setup, plan, trace);
            }
            String reason = history.incompleteReason();
            if (reason != null) throw new IOException(reason);
        } catch (Exception failure) {
            summary.put("error_type", failure.getClass().getSimpleName());
            if (failure instanceof SQLException) {
                var sql = (SQLException) failure;
                summary.put("sql_state", sql.getSQLState());
                summary.put("vendor_code", sql.getErrorCode());
            }
            try {
                JSON.writeValue(capture.toFile(), summary);
            } catch (IOException diagnostic) {
                failure.addSuppressed(diagnostic);
            }
            throw failure;
        }
        Path source = dir.resolve("history.json");
        JSON.writerWithDefaultPrettyPrinter().writeValue(source.toFile(), history);
        String hash = HistoryFingerprint.sha256(source);
        summary.put("history_sha256", hash);
        summary.putIfAbsent("schedule_complete", true);
        summary.put("trace_enabled", true);
        summary.put("trace_sha256", HistoryFingerprint.sha256(dir.resolve("trace.jsonl")));
        summary.put("planned", plan.sessionCount());
        summary.put("elapsed_ns", System.nanoTime() - start);
        summary.put("status", "complete");
        JSON.writeValue(capture.toFile(), summary);
        Files.delete(marker);
        return Map.of("capture_id", "capture-1", "plan_sha256", plan.instanceId(),
                "history_path", "captures/capture-1/history.json", "history_sha256", hash);
    }

    private void execute(Properties config, P plan, int level, BufferedWriter trace) throws Exception {
        try (var a = connect(config); var b = connect(config);
             var c = plan.sessionCount() >= 3 ? connect(config) : null;
             var d = plan.sessionCount() == 4 ? connect(config) : null) {
            var sessions = d != null ? List.of(a, b, c, d) : c != null ? List.of(a, b, c) : List.of(a, b);
            if (sessions.size() != plan.sessionCount()) throw new IllegalArgumentException("Unsupported session count");
            for (int i = 0; i < sessions.size(); i++) {
                var session = sessions.get(i);
                session.setTransactionIsolation(level);
                if (session.getTransactionIsolation() != level) throw new SQLException("Isolation mismatch");
                configureSession(session, String.valueOf((char) ('A' + i)), level);
                session.setAutoCommit(false);
                if (session.getAutoCommit()) throw new SQLException("Auto-commit still enabled");
            }
            summary.put("jdbc_isolation", level);
            try {
                var outcomes = schedule(sessions, plan, trace);
                summary.put("outcomes", outcomes);
                summary.put("committed", outcomes.values().stream().filter("committed"::equals).count());
            } catch (Exception failure) {
                for (int i = sessions.size() - 1; i >= 0; i--) rollback(sessions.get(i), failure);
                throw failure;
            }
        }
    }

    protected final void record(BufferedWriter trace, E event) throws IOException {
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
