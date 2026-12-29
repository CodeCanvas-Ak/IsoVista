package collector;

import generator.ycsb.ScanPlan;
import history.ScanHistory;
import history.ScanHistory.Event;
import history.ScanHistory.Row;

import java.io.BufferedWriter;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class ScanCollector extends PredicateCollector<ScanPlan, Event> {
    private final String table = "dbtest.scan_" + UUID.randomUUID().toString().replace("-", "");
    private final String scan = "SELECT ycsb_key, field0 FROM " + table;
    private String query;
    private final String insert = "INSERT INTO " + table + " (ycsb_key, field0) VALUES (?, ?)";

    private final String update = "UPDATE " + table + " SET field0 = ? WHERE ycsb_key = ?";
    private final String delete = "DELETE FROM " + table + " WHERE ycsb_key = ? AND field0 = ?";

    private final String retryRead = scan + " WHERE ycsb_key = ?";
    private boolean postgres;

    public ScanCollector() {
        super(new ScanHistory(), ScanHistory.FORMAT);
        summary.put("insert_sql", insert);
    }

    @Override
    protected Event initialize(Connection setup, ScanPlan plan, Tables tables) throws SQLException {
        boolean dual = plan.sessionCount() >= 3;
        history.format = dual ? ScanHistory.DUAL : ScanHistory.FORMAT;
        if (plan.update() != null) {
            history.format = plan.retry() ? ScanHistory.RETRY : ScanHistory.MUTATION;
            if (plan.timing() != null) {
                history.format = ScanHistory.INTERLEAVED;
                ((ScanHistory) history).timing = plan.timing();
                summary.put("timing", plan.timing());
            }
            if (plan.retry()) {
                postgres = "PostgreSQL".equals(setup.getMetaData().getDatabaseProductName());
                summary.put("retry_read_sql", retryRead);
                summary.put("lock_timeout_ms", 300);
            }
            summary.put("update_sql", update);
            summary.put("delete_sql", delete);
            summary.put("commit_order", plan.commitOrder());
        }
        query = scan + " WHERE ycsb_key >= ?" + (dual ? " AND field0 >= ?" : "") + " ORDER BY ycsb_key ASC LIMIT ?";
        summary.put("select_sql", query);
        String collation = "PostgreSQL".equals(setup.getMetaData().getDatabaseProductName()) ? " COLLATE \"C\"" : "";
        tables.create(table, "ycsb_key VARCHAR(24)" + collation + " PRIMARY KEY, field0 BIGINT NOT NULL");
        for (Row row : plan.initial()) insert(setup, row);
        List<Row> initial = read(setup, null);
        if (!initial.equals(plan.initial())) throw new SQLException("Initial table disagrees with plan");
        return Event.read("initial", null, initial);
    }

    @Override
    protected void configureSession(Connection db, String actor, int isolation) throws SQLException {
        if ("C".equals(actor) && ((ScanHistory) history).retry()) {
            try (var stmt = db.createStatement()) {
                stmt.execute(postgres ? "SET lock_timeout = '300ms'" : "SET LOCK_TIMEOUT 300");
            }
        }
    }

    @Override
    protected Event read(Connection reader, ScanPlan plan, String name) throws SQLException {
        var event = Event.read(name, plan.query(), read(reader, plan));
        event.minField0 = plan.minField0();
        return event;
    }

    @Override
    protected Event write(Connection writer, ScanPlan plan) throws SQLException {
        return writeRow(writer, "b_insert", plan.insert());
    }

    @Override
    protected Event secondWrite(Connection writer, ScanPlan plan) throws SQLException {
        return writeRow(writer, "c_insert", plan.secondInsert());
    }

    @Override
    protected Map<String, String> schedule(List<Connection> sessions, ScanPlan plan, BufferedWriter trace)
            throws Exception {
        if (plan.update() == null) return super.schedule(sessions, plan, trace);
        var a = sessions.get(0);
        var b = sessions.get(1);
        var c = sessions.get(2);
        record(trace, read(a, plan, "a_read_1"));
        var change = Event.named("b_update");
        change.updated = plan.update();
        change.affected_rows = changeOne(b, update, change.updated.getField0(), change.updated.getKey());
        record(trace, change);
        if (plan.retry()) return retryDelete(a, b, c, plan.timing() == null ? null : sessions.get(3), plan, trace);
        var removal = Event.named("c_delete");
        removal.deleted = plan.delete();
        removal.affected_rows = changeOne(c, delete, removal.deleted.getKey(), removal.deleted.getField0());
        record(trace, removal);
        boolean bFirst = "BC".equals(plan.commitOrder());
        (bFirst ? b : c).commit();
        record(trace, commit(bFirst ? "b_commit" : "c_commit"));
        record(trace, read(a, plan, "a_read_2"));
        (bFirst ? c : b).commit();
        record(trace, commit(bFirst ? "c_commit" : "b_commit"));
        record(trace, read(a, plan, "a_read_3"));
        a.commit();
        record(trace, commit("a_commit"));
        return Map.of("A", "committed", "B", "committed", "C", "committed");
    }

    private void blockedDelete(Connection c, Row old, BufferedWriter trace, Integer attempt, List<Long> waits)
            throws Exception {
        try (var stmt = prepareSql(c, delete, old.getKey(), old.getField0())) {
            long startWait = System.nanoTime();
            try {
                stmt.executeUpdate();
                throw new SQLException("Expected a lock timeout while B holds the row");
            } catch (SQLException failure) {
                var timeout = Event.named("c_delete_timeout");
                timeout.target = old;
                timeout.sql_state = failure.getSQLState();
                timeout.vendor_code = failure.getErrorCode();
                if (!ScanHistory.lockTimeout(timeout, postgres)) throw failure;
                waits.add((System.nanoTime() - startWait) / 1_000_000);
                timeout.attempt = attempt;
                record(trace, timeout);
            }
        }
        c.rollback();
        record(trace, Event.named("c_rollback").attempt(attempt));
    }

    private List<Row> pointRead(Connection c, Row old, String name, Integer attempt, BufferedWriter trace)
            throws Exception {
        var rows = new ArrayList<Row>();
        try (var stmt = prepareSql(c, retryRead, old.getKey()); var rs = stmt.executeQuery()) {
            while (rs.next()) rows.add(new Row(rs.getString(1), rs.getLong(2)));
        }
        record(trace, Event.read(name, null, rows).attempt(attempt));
        return rows;
    }

    private Map<String, String> retryDelete(Connection a, Connection b, Connection c, Connection d,
                                             ScanPlan plan, BufferedWriter trace) throws Exception {
        Row old = plan.delete();
        var timing = plan.timing();
        int failures = timing == null ? 1 : timing.getRollbackCount();
        var waits = new ArrayList<Long>();
        if (d != null) record(trace, writeRow(d, "d_insert", plan.insert()));
        for (int i = 1; i <= failures; i++) {
            if (i > 1 && !pointRead(c, old, "c_retry_old", i, trace).equals(List.of(old))) {
                throw new SQLException("Retry saw an unexpected version before B committed");
            }
            blockedDelete(c, old, trace, timing == null ? null : i, waits);
            if (timing != null) {
                if (timing.getInsertAfterRollback() == i) {
                    d.commit();
                    record(trace, commit("d_commit"));
                }
                record(trace, read(a, plan, "a_read_probe").attempt(i));
            }
        }
        if (timing == null) summary.put("lock_wait_ms", waits.get(0));
        else summary.put("lock_waits_ms", waits);
        Integer attempt = timing == null ? null : failures + 1;
        b.commit();
        record(trace, commit("b_commit"));
        record(trace, read(a, plan, "a_read_2"));

        var rows = pointRead(c, old, "c_retry_read", attempt, trace);
        if (!rows.equals(List.of(plan.update()))) throw new SQLException("Retry did not read the updated row");
        var stale = Event.named("c_stale_delete");
        stale.target = old;
        try (var stmt = prepareSql(c, delete, old.getKey(), old.getField0())) {
            stale.affected_rows = stmt.executeUpdate();
        }
        record(trace, stale.attempt(attempt));
        if (stale.affected_rows != 0) throw new SQLException("Old predicate matched after update");
        var fresh = Event.named("c_delete");
        fresh.deleted = rows.get(0);
        fresh.affected_rows = changeOne(c, delete, fresh.deleted.getKey(), fresh.deleted.getField0());
        record(trace, fresh.attempt(attempt));
        c.commit();
        record(trace, commit("c_commit").attempt(attempt));
        record(trace, read(a, plan, "a_read_3"));
        a.commit();
        record(trace, commit("a_commit"));
        if (d != null) {
            summary.put("attempts", Map.of("A", 1, "B", 1, "C", failures + 1, "D", 1));
            return Map.of("A", "committed", "B", "committed", "C", "committed", "D", "committed");
        }
        summary.put("attempts", Map.of("A", 1, "B", 1, "C", 2));
        return Map.of("A", "committed", "B", "committed", "C", "committed");
    }

    @Override
    protected void auditFinal(Connection setup, ScanPlan plan) throws SQLException {
        if (plan.update() != null && !read(setup, null).equals(((ScanHistory) history).mutatedTable(true, true))) {
            throw new SQLException("Final table disagrees with the committed update and delete");
        }
    }

    private Event writeRow(Connection writer, String name, Row row) throws SQLException {
        var event = Event.named(name);
        event.inserted = row;
        event.affected_rows = insert(writer, event.inserted);
        return event;
    }

    @Override protected Event commit(String name) { return Event.named(name); }

    private int insert(Connection session, Row row) throws SQLException {
        try (var statement = session.prepareStatement(insert)) {
            statement.setQueryTimeout(30);
            statement.setString(1, row.getKey());
            statement.setLong(2, row.getField0());
            int affected = statement.executeUpdate();
            if (affected != 1) throw new SQLException("Insert did not affect exactly one row");
            return affected;
        }
    }

    private List<Row> read(Connection session, ScanPlan plan) throws SQLException {
        try (PreparedStatement statement = session.prepareStatement(plan == null ? scan + " ORDER BY ycsb_key ASC" : query)) {
            statement.setQueryTimeout(30);
            if (plan != null) {
                statement.setString(1, plan.query().getStartKey());
                if (plan.minField0() != null) statement.setLong(2, plan.minField0());
                statement.setInt(plan.minField0() == null ? 2 : 3, plan.query().getRecordCount());
            }
            var rows = new ArrayList<Row>();
            try (var result = statement.executeQuery()) {
                while (result.next()) rows.add(new Row(result.getString(1), result.getLong(2)));
            }
            return rows;
        }
    }
}
