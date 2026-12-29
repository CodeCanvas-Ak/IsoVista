package collector;

import generator.literature.DutyPlan;
import history.DutyHistory;
import history.DutyHistory.Event;

import java.io.BufferedWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;

import static history.DutyHistory.*;

public final class DutyCollector extends ScheduledCollector<DutyPlan, Event> {
    private final String table = "dbtest.duties_" + UUID.randomUUID().toString().replace("-", "");
    private final String update = "UPDATE " + table + " SET status='reserve' WHERE doctor_id=?"
            + " AND shift_id=1 AND status='on duty'";
    // One statement retains the paper's COUNT DISTINCT and its members, including the empty case.
    private final String count = "SELECT c.n,d.doctor_id FROM (SELECT COUNT(DISTINCT doctor_id) AS n FROM "
            + table + " WHERE shift_id=1 AND status='on duty') c LEFT JOIN " + table
            + " d ON d.shift_id=1 AND d.status='on duty' ORDER BY d.doctor_id";

    public DutyCollector() {
        super(new DutyHistory(), FORMAT);
        summary.put("update_sql", update);
        summary.put("count_sql", count);
    }

    private static final Map<String, String> TIDB = Map.of(
            "TIDB-OPTIMISTIC", "optimistic", "TIDB-PESSIMISTIC", "pessimistic");

    public static boolean dutyOnly(String db) {
        return "COCKROACHDB".equals(db) || "YUGABYTEDB".equals(db)
                || "OCEANBASE".equals(db) || TIDB.containsKey(db);
    }

    @Override
    protected String productName(String db) {
        if (TIDB.containsKey(db) || "OCEANBASE".equals(db)) return "MySQL";
        if ("COCKROACHDB".equals(db) || "YUGABYTEDB".equals(db)) return "PostgreSQL"; // pgJDBC
        if ("MYSQL".equals(db)) return "MySQL";
        if ("MARIA".equals(db)) return "MariaDB";
        return super.productName(db);
    }

    @Override
    protected boolean supportsIsolation(String db, IsolationLevel level, DutyPlan plan) {
        if ("YUGABYTEDB".equals(db)) return level == IsolationLevel.TRANSACTION_READ_COMMITTED
                || level == IsolationLevel.TRANSACTION_REPEATABLE_READ;
        if (TIDB.containsKey(db)) return level == IsolationLevel.TRANSACTION_REPEATABLE_READ;
        if ("COCKROACHDB".equals(db)) return level == IsolationLevel.TRANSACTION_SERIALIZATION;
        return super.supportsIsolation(db, level, plan);
    }

    private boolean cockroach() { return "COCKROACHDB".equals(summary.get("db_type")); }
    private boolean yugabyte() { return "YUGABYTEDB".equals(summary.get("db_type")); }

    @Override
    protected void verifyServer(Connection setup) throws SQLException {
        if ("OCEANBASE".equals(summary.get("db_type"))) {
            verifyOceanBase(setup, null, null);
            return;
        }
        if (TIDB.containsKey(summary.get("db_type"))) {
            try (var q = prepareSql(setup, "SELECT VERSION()"); var r = q.executeQuery()) {
                if (!r.next() || !r.getString(1).contains("TiDB")) throw new SQLException("Expected TiDB");
                summary.put("database_version", r.getString(1));
            }
            return;
        }
        if (!cockroach() && !yugabyte() && !"POSTGRES-SAVE".equals(summary.get("db_type"))) return;
        try (var q = prepareSql(setup, "SELECT version()"); var r = q.executeQuery()) {
            if (!r.next() || !r.getString(1).startsWith(cockroach() ? "CockroachDB " : "PostgreSQL ")
                    || yugabyte() != r.getString(1).contains("-YB-")) {
                throw new SQLException("Unexpected server behind pgJDBC");
            }
            if (cockroach() || yugabyte()) {
                summary.put("database_version", r.getString(1));
                history.format = ATTEMPT_FORMAT;
            }
        }
    }

    private void verifyOceanBase(Connection db, String actor, String expected) throws SQLException {
        try (var q = prepareSql(db, "SELECT VERSION(), @@ob_compatibility_mode, effective_tenant_id(), "
                + "@@session.tx_isolation"); var r = q.executeQuery()) {
            if (!r.next() || !r.getString(1).contains("OceanBase_CE") || !"MYSQL".equals(r.getString(2))
                    || r.getLong(3) <= 1) {
                throw new SQLException("Expected OceanBase CE MySQL user tenant");
            }
            if (actor == null) {
                summary.put("database_version", r.getString(1));
                summary.put("tenant_id", r.getLong(3));
                summary.put("compatibility_mode", r.getString(2));
            } else {
                if (!summary.get("database_version").equals(r.getString(1))
                        || !summary.get("tenant_id").equals(r.getLong(3)) || !expected.equals(r.getString(4))) {
                    throw new SQLException("Unexpected OceanBase session");
                }
                summary.put("session_" + actor + "_isolation", r.getString(4));
            }
        }
    }

    private boolean innodb() {
        return "MYSQL".equals(summary.get("db_type")) || "MARIA".equals(summary.get("db_type"));
    }

    @Override
    protected void configureSession(Connection db, String actor, int isolation) throws SQLException {
        String mode = TIDB.get(summary.get("db_type"));
        if (mode != null) {
            try (var q = db.createStatement()) {
                q.execute("SET SESSION tidb_txn_mode='" + mode + "'");
                q.execute("SET SESSION tidb_retry_limit=0");
                try (var r = q.executeQuery("SELECT VERSION(), @@session.tx_isolation, "
                        + "@@session.tidb_txn_mode, @@session.tidb_retry_limit")) {
                    if (!r.next() || !summary.get("database_version").equals(r.getString(1))
                            || !"REPEATABLE-READ".equalsIgnoreCase(r.getString(2))
                            || !mode.equalsIgnoreCase(r.getString(3)) || r.getInt(4) != 0 || r.wasNull()) {
                        throw new SQLException("Unexpected TiDB session");
                    }
                    summary.put("session_" + actor + "_isolation", r.getString(2));
                    summary.put("session_" + actor + "_mode", r.getString(3));
                    summary.put("session_" + actor + "_retry_limit", r.getInt(4));
                }
            }
            return;
        }
        if (cockroach()) {
            try (var q = prepareSql(db, "SELECT version(), current_setting('transaction_isolation'), crdb_internal.node_id()");
                 var r = q.executeQuery()) {
                if (!r.next() || !summary.get("database_version").equals(r.getString(1))
                        || !"serializable".equalsIgnoreCase(r.getString(2))) {
                    throw new SQLException("Unexpected CockroachDB session");
                }
                summary.put("session_" + actor + "_isolation", r.getString(2));
                summary.put("session_" + actor + "_node", r.getInt(3));
            }
        }

        String variable = "MYSQL".equals(summary.get("db_type")) ? "transaction_isolation" : "tx_isolation";
        String expected = isolation == Connection.TRANSACTION_SERIALIZABLE ? "SERIALIZABLE"
                : isolation == Connection.TRANSACTION_REPEATABLE_READ ? "REPEATABLE-READ" : "READ-COMMITTED";
        if ("OCEANBASE".equals(summary.get("db_type"))) verifyOceanBase(db, actor, expected);
        if (!innodb()) return;
        try (var q = db.createStatement()) {
            q.execute("SET SESSION innodb_lock_wait_timeout=5");
            try (var r = q.executeQuery("SELECT @@session." + variable + ", VERSION(), "
                    + "@@global.innodb_deadlock_detect, @@session.innodb_lock_wait_timeout")) {
                if (!r.next() || !expected.equalsIgnoreCase(r.getString(1))
                        || r.getString(2).contains("MariaDB") != "MARIA".equals(summary.get("db_type"))) {
                    throw new SQLException("Unexpected InnoDB server or session isolation");
                }
                summary.put("session_" + actor + "_isolation", r.getString(1));
                summary.put("server_version", r.getString(2));
                summary.put("session_" + actor + "_deadlock_detect", r.getBoolean(3));
                summary.put("session_" + actor + "_lock_wait_seconds", r.getInt(4));
            }
        }
    }

    @Override protected boolean supportsSerializable(DutyPlan plan) {
        return "concurrent".equals(plan.input().getSchedule());
    }

    // Query inside each writer after its UPDATE. SHOW alone can hide the RC-to-snapshot fallback.
    private void verifyYsql(Connection db, String actor) throws SQLException {
        String expected = Integer.valueOf(Connection.TRANSACTION_READ_COMMITTED).equals(summary.get("jdbc_isolation"))
                ? "read committed" : "repeatable read";
        try (var q = prepareSql(db, "SELECT version(), current_setting('transaction_isolation'), "
                + "yb_get_effective_transaction_isolation_level()"); var r = q.executeQuery()) {
            if (!r.next() || !summary.get("database_version").equals(r.getString(1))) {
                throw new SQLException("Unexpected YSQL server");
            }
            summary.put("session_" + actor + "_isolation", r.getString(2));
            summary.put("session_" + actor + "_effective", r.getString(3));
            if (!expected.equalsIgnoreCase(r.getString(2)) || !expected.equalsIgnoreCase(r.getString(3))) {
                throw new SQLException("YSQL effective isolation mismatch");
            }
        }
    }

    private Event roster(Connection db, DutyPlan plan, String name) throws SQLException {
        List<Integer> active = new ArrayList<>(), reserve = new ArrayList<>();
        try (var q = prepareSql(db, "SELECT doctor_id,status FROM " + table + " WHERE shift_id=1 ORDER BY doctor_id");
             var r = q.executeQuery()) {
            while (r.next()) {
                switch (r.getString(2)) {
                    case "on duty": active.add(r.getInt(1)); break;
                    case "reserve": reserve.add(r.getInt(1)); break;
                    default: throw new SQLException("Unexpected duty status");
                }
            }
        }
        return Event.roster(name, plan.input(), active, reserve);
    }

    @Override
    protected Event initialize(Connection setup, DutyPlan plan, Tables tables) throws SQLException {
        tables.create(table, "doctor_id INT, shift_id INT, status VARCHAR(12) NOT NULL, PRIMARY KEY(doctor_id,shift_id)",
                innodb() ? " ENGINE=InnoDB" : "");
        if (innodb()) {
            try (var q = prepareSql(setup, "SELECT ENGINE FROM information_schema.tables "
                    + "WHERE table_schema='dbtest' AND table_name=?", table.substring("dbtest.".length()));
                 var r = q.executeQuery()) {
                if (!r.next() || !"InnoDB".equalsIgnoreCase(r.getString(1))) throw new SQLException("Expected InnoDB");
                summary.put("storage_engine", r.getString(1));
            }
        }
        for (int id : plan.input().roster()) changeOne(setup, "INSERT INTO " + table + " VALUES (?,1,'on duty')", id);
        return roster(setup, plan, "initial");
    }

    private Event observe(Connection db, String name) throws SQLException {
        List<Integer> ids = new ArrayList<>();
        int n = -1;
        try (var q = prepareSql(db, count); var r = q.executeQuery()) {
            while (r.next()) {
                n = r.getInt(1);
                int id = r.getInt(2);
                if (!r.wasNull()) ids.add(id);
            }
        }
        if (ids.size() != n) throw new SQLException("COUNT DISTINCT did not match the returned roster");
        return Event.count(name, n, ids);
    }

    private Event finish(Connection db, String name, int remaining) throws SQLException {
        if (remaining == 0) {
            db.rollback();
            return Event.end(name, ROLLBACK, null);
        }
        try {
            db.commit();
            return Event.end(name, COMMIT, null);
        } catch (SQLException failure) {
            if (innodb() || !"40001".equals(failure.getSQLState()) || db.getTransactionIsolation() != Connection.TRANSACTION_SERIALIZABLE) {
                throw failure;
            }
            db.rollback();
            return Event.end(name, ABORT, failure.getSQLState());
        }
    }

    private Event lockingCount(Connection db, String name, CyclicBarrier ready, long[] interval) throws Exception {
        ready.await(10, TimeUnit.SECONDS);
        interval[0] = System.nanoTime() - start;
        try {
            return observe(db, name);
        } catch (SQLException failure) {
            if (!"40001".equals(failure.getSQLState()) || failure.getErrorCode() != 1213) throw failure;
            return Event.deadlock(name);
        } finally {
            interval[1] = System.nanoTime() - start;
        }
    }

    // Both updates hold exclusive locks. Serializing these two locking reads in the client
    // would prevent the second request from reaching the server until the first timed out.
    private Map<String, String> lockingSchedule(Connection a, Connection b, BufferedWriter trace) throws Exception {
        record(trace, Event.update("a_update", 1, changeOne(a, update, 1)));
        record(trace, Event.update("b_update", 2, changeOne(b, update, 2)));
        var pool = Executors.newFixedThreadPool(2);
        var counts = new ExecutorCompletionService<Event>(pool);
        Event[] observations = new Event[2];
        SQLException error = null;
        var ready = new CyclicBarrier(2);
        long[] first = new long[2], second = new long[2];
        try {
            counts.submit(() -> lockingCount(a, "a_count", ready, first));
            counts.submit(() -> lockingCount(b, "b_count", ready, second));
            for (int n = 0; n < 2; n++) {
                try {
                    Event e = counts.take().get();
                    observations["a_count".equals(e.event) ? 0 : 1] = e;
                    record(trace, e);
                } catch (ExecutionException failure) {
                    if (!(failure.getCause() instanceof SQLException)) throw failure;
                    if (error == null) error = (SQLException) failure.getCause();
                    else error.addSuppressed(failure.getCause());
                }
            }
        } finally {
            pool.shutdownNow();
        }
        summary.put("count_intervals_ns", Map.of("A", first, "B", second));
        if (error != null) throw error;
        String[] outcomes = new String[2];
        for (int i = 0; i < 2; i++) {
            String name = i == 0 ? "a_end" : "b_end";
            Connection db = i == 0 ? a : b;
            Event end;
            if (DEADLOCK.equals(observations[i].outcome)) {
                db.rollback();
                end = Event.end(name, DEADLOCK, "40001");
            } else {
                end = finish(db, name, observations[i].count);
            }
            record(trace, end);
            outcomes[i] = end.outcome;
        }
        return Map.of("A", outcomes[0], "B", outcomes[1]);
    }

    @Override
    protected Map<String, String> schedule(List<Connection> sessions, DutyPlan plan, BufferedWriter trace)
            throws Exception {
        var a = sessions.get(0);
        var b = sessions.get(1);
        if (cockroach() || yugabyte()) {
            return new RetryingDuty(a, b, summary, (db, id) -> {
                // Start B only after A's UPDATE. Its first count must resolve A's write
                // intent while the concurrent schedule withholds both commits.
                if (cockroach() && id == 2 && "concurrent".equals(plan.input().getSchedule())
                        && !summary.containsKey("first_priority_B")) {
                    try (var q = prepareSql(db, "SET TRANSACTION PRIORITY HIGH")) {
                        q.execute();
                        summary.put("first_priority_B", "HIGH");
                    }
                }
                return changeOne(db, update, id);
            }, (db, name) -> {
                if (yugabyte()) verifyYsql(db, db == a ? "A" : "B");
                return observe(db, name);
            }, e -> record(trace, e), captureDirectory.resolve("commits.jsonl")).run(plan.input());
        }
        if (innodb() && a.getTransactionIsolation() == Connection.TRANSACTION_SERIALIZABLE) {
            summary.put("parallel_counts", true);
            return lockingSchedule(a, b, trace);
        }
        int[] remaining = new int[2];
        String[] outcomes = new String[2];
        for (String name : plan.input().steps()) {
            int i = name.startsWith("a_") ? 0 : 1;
            Connection db = i == 0 ? a : b;
            Event e;
            if (name.endsWith("_update")) {
                e = Event.update(name, i + 1, changeOne(db, update, i + 1));
            } else if (name.endsWith("_count")) {
                e = observe(db, name);
                remaining[i] = e.count;
            } else {
                e = finish(db, name, remaining[i]);
                outcomes[i] = e.outcome;
            }
            record(trace, e);
        }
        return Map.of("A", outcomes[0], "B", outcomes[1]);
    }

    @Override
    protected void auditFinal(Connection setup, DutyPlan plan, BufferedWriter trace) throws Exception {
        var end = roster(setup, plan, "final");
        summary.put("final_on_duty", end.onDuty);
        summary.put("final_reserve", end.reserve);
        record(trace, end);
    }
}
