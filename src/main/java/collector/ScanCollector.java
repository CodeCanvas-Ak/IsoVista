package collector;

import generator.ycsb.ScanPlan;
import history.ScanHistory;
import history.ScanHistory.Event;
import history.ScanHistory.Row;

import java.io.BufferedWriter;
import java.util.Map;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class ScanCollector extends PredicateCollector<ScanPlan, Event> {
    private final String table = "dbtest.scan_" + UUID.randomUUID().toString().replace("-", "");
    private final String scan = "SELECT ycsb_key, field0 FROM " + table;
    private String query;
    private final String insert = "INSERT INTO " + table + " (ycsb_key, field0) VALUES (?, ?)";

    private final String update = "UPDATE " + table + " SET field0 = ? WHERE ycsb_key = ?";
    private final String delete = "DELETE FROM " + table + " WHERE ycsb_key = ? AND field0 = ?";

    public ScanCollector() {
        super(new ScanHistory(), ScanHistory.FORMAT);
        summary.put("insert_sql", insert);
    }

    @Override
    protected Event initialize(Connection setup, ScanPlan plan, Tables tables) throws SQLException {
        boolean dual = plan.sessionCount() == 3;
        history.format = dual ? ScanHistory.DUAL : ScanHistory.FORMAT;
        if (plan.update() != null) {
            history.format = ScanHistory.MUTATION;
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
    protected Map<String, String> schedule(Connection a, Connection b, Connection c, ScanPlan plan, BufferedWriter trace)
            throws Exception {
        if (plan.update() == null) return super.schedule(a, b, c, plan, trace);
        record(trace, read(a, plan, "a_read_1"));
        var change = Event.named("b_update");
        change.updated = plan.update();
        change.affected_rows = changeOne(b, update, change.updated.getField0(), change.updated.getKey());
        record(trace, change);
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
