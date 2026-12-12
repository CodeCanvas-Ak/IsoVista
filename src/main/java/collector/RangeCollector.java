package collector;

import generator.RangePlan;
import history.RangeHistory;
import history.RangeHistory.Event;
import history.RangeHistory.Row;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class RangeCollector extends PredicateCollector<RangePlan, Event> {
    private final String table = "dbtest.range_" + UUID.randomUUID().toString().replace("-", "");
    private final String scan = "SELECT id, val FROM " + table;
    private final String query = scan + " WHERE id BETWEEN ? AND ? ORDER BY id";
    private final String insert = "INSERT INTO " + table + " (id, val) VALUES (?, ?)";

    public RangeCollector() {
        super(new RangeHistory(), RangeHistory.FORMAT);
        summary.put("select_sql", query);
        summary.put("insert_sql", insert);
    }

    @Override
    protected Event initialize(Connection setup, RangePlan plan, Tables tables) throws SQLException {
        tables.create(table, "id BIGINT PRIMARY KEY, val BIGINT NOT NULL");
        for (Row row : plan.initial()) insert(setup, row);
        List<Row> initial = read(setup, null);
        if (!initial.equals(plan.initial())) throw new SQLException("Initial table disagrees with plan");
        return Event.read("initial", null, null, initial);
    }

    @Override
    protected Event read(Connection reader, RangePlan plan, String name) throws SQLException {
        return Event.read(name, plan.lower(), plan.upper(), read(reader, plan));
    }

    @Override
    protected Event write(Connection writer, RangePlan plan) throws SQLException {
        var event = Event.named("b_insert");
        event.inserted = plan.insert();
        event.affected_rows = insert(writer, event.inserted);
        return event;
    }

    @Override protected Event commit(String name) { return Event.named(name); }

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
