package collector;

import generator.ycsb.ScanPlan;
import history.ScanHistory;
import history.ScanHistory.Event;
import history.ScanHistory.Row;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class ScanCollector extends PredicateCollector<ScanPlan, Event> {
    private final String table = "dbtest.scan_" + UUID.randomUUID().toString().replace("-", "");
    private final String scan = "SELECT ycsb_key, field0 FROM " + table;
    private final String query = scan + " WHERE ycsb_key >= ? ORDER BY ycsb_key ASC LIMIT ?";
    private final String insert = "INSERT INTO " + table + " (ycsb_key, field0) VALUES (?, ?)";

    public ScanCollector() {
        super(new ScanHistory(), ScanHistory.FORMAT);
        summary.put("select_sql", query);
        summary.put("insert_sql", insert);
    }

    @Override
    protected Event initialize(Connection setup, ScanPlan plan, Tables tables) throws SQLException {
        String collation = "PostgreSQL".equals(setup.getMetaData().getDatabaseProductName()) ? " COLLATE \"C\"" : "";
        tables.create(table, "ycsb_key VARCHAR(24)" + collation + " PRIMARY KEY, field0 BIGINT NOT NULL");
        for (Row row : plan.initial()) insert(setup, row);
        List<Row> initial = read(setup, null);
        if (!initial.equals(plan.initial())) throw new SQLException("Initial table disagrees with plan");
        return Event.read("initial", null, initial);
    }

    @Override
    protected Event read(Connection reader, ScanPlan plan, String name) throws SQLException {
        return Event.read(name, plan.query(), read(reader, plan));
    }

    @Override
    protected Event write(Connection writer, ScanPlan plan) throws SQLException {
        var event = Event.named("b_insert");
        event.inserted = plan.insert();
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
                statement.setInt(2, plan.query().getRecordCount());
            }
            var rows = new ArrayList<Row>();
            try (var result = statement.executeQuery()) {
                while (result.next()) rows.add(new Row(result.getString(1), result.getLong(2)));
            }
            return rows;
        }
    }
}
