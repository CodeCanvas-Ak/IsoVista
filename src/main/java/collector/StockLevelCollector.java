package collector;

import generator.tpcc.StockLevelPlan;
import generator.tpcc.TpccGenerator;
import history.StockLevelHistory;
import history.StockLevelHistory.Event;
import history.StockLevelHistory.Input;
import history.StockLevelHistory.Line;
import history.StockLevelHistory.Stock;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** A repeats the Stock-Level predicate. B atomically changes a known subset of STOCK. */
public final class StockLevelCollector extends PredicateCollector<StockLevelPlan, Event> {
    private final String prefix = "dbtest.sl_" + UUID.randomUUID().toString().replace("-", "");
    private final String district = prefix + "_district";
    private final String lines = prefix + "_order_line";
    private final String stocks = prefix + "_stock";
    private final String next = "SELECT d_next_o_id FROM " + district + " WHERE d_w_id=? AND d_id=?";
    private final String window = "ol_w_id=? AND ol_d_id=? AND ol_o_id>=? AND ol_o_id<?";
    private final String lineQuery = "SELECT ol_w_id,ol_d_id,ol_o_id,ol_number,ol_i_id,ol_supply_w_id FROM " + lines;
    private final String lineOrder = " ORDER BY ol_w_id,ol_d_id,ol_o_id,ol_number";
    private final String stockColumns = "s_w_id,s_i_id,s_quantity,row_version";
    private final String stockQuery = "SELECT " + stockColumns + ",s_quantity < ? AS is_low,"
            + " COUNT(CASE WHEN s_quantity < ? THEN 1 END) OVER () AS low_stock FROM " + stocks
            + " WHERE s_w_id=? AND s_i_id IN (SELECT DISTINCT ol_i_id FROM " + lines
            + " WHERE " + window + ") ORDER BY s_i_id";
    private final String update = "UPDATE " + stocks + " SET s_quantity=?,row_version=?"
            + " WHERE s_w_id=? AND s_i_id=? AND row_version=0";

    public StockLevelCollector() {
        super(new StockLevelHistory(), StockLevelHistory.FORMAT);
        summary.put("district_sql", next);
        summary.put("lines_sql", lineQuery + " WHERE " + window + lineOrder);
        summary.put("stock_sql", stockQuery);
        summary.put("update_sql", update);
    }

    private static PreparedStatement prepare(Connection db, String sql, int... args) throws SQLException {
        var statement = db.prepareStatement(sql);
        try {
            statement.setQueryTimeout(30);
            for (int i = 0; i < args.length; i++) statement.setInt(i + 1, args[i]);
            return statement;
        } catch (SQLException failure) {
            statement.close();
            throw failure;
        }
    }

    private static void insert(Connection db, String sql, int... args) throws SQLException {
        try (var statement = prepare(db, sql, args)) {
            if (statement.executeUpdate() != 1) throw new SQLException("Unconfirmed Stock-Level preload");
        }
    }

    @Override
    protected Event initialize(Connection setup, StockLevelPlan plan, Tables tables) throws SQLException {
        tables.create(district, "d_w_id INT, d_id INT, d_next_o_id INT NOT NULL, PRIMARY KEY(d_w_id,d_id)");
        tables.create(lines, "ol_w_id INT, ol_d_id INT, ol_o_id INT, ol_number INT, ol_i_id INT NOT NULL,"
                + " ol_supply_w_id INT NOT NULL, PRIMARY KEY(ol_w_id,ol_d_id,ol_o_id,ol_number)");
        tables.create(stocks, "s_w_id INT, s_i_id INT, s_quantity INT NOT NULL, row_version INT NOT NULL,"
                + " PRIMARY KEY(s_w_id,s_i_id)");
        Input p = plan.input();
        insert(setup, "INSERT INTO " + district + " VALUES (?,?,?)", p.getWarehouse(), p.getDistrict(), TpccGenerator.NEXT_ORDER);
        var initialLines = TpccGenerator.lines(p);
        for (Line l : initialLines) {
            insert(setup, "INSERT INTO " + lines + " VALUES (?,?,?,?,?,?)", l.getWarehouse(), l.getDistrict(),
                    l.getOrderId(), l.getNumber(), l.getItem(), l.getSupply());
        }
        var initialStocks = TpccGenerator.stocks(p);
        for (Stock s : initialStocks) {
            insert(setup, "INSERT INTO " + stocks + " VALUES (?,?,?,?)",
                    s.getWarehouse(), s.getItem(), s.getQuantity(), s.getVersion());
        }
        var rows = new ArrayList<Stock>();
        try (var query = prepare(setup, "SELECT " + stockColumns + " FROM " + stocks + " ORDER BY s_w_id,s_i_id");
             var r = query.executeQuery()) {
            while (r.next()) rows.add(new Stock(r.getInt(1), r.getInt(2), r.getInt(3), r.getInt(4)));
        }
        var event = Event.scan("initial", p, nextOrder(setup, p), readLines(setup, lineQuery + lineOrder), rows);
        if (event.nextOrder != TpccGenerator.NEXT_ORDER || !initialLines.equals(event.lines) || !initialStocks.equals(rows)) {
            throw new SQLException("Stock-Level preload disagrees with plan");
        }
        return event;
    }

    private int nextOrder(Connection db, Input input) throws SQLException {
        try (var query = prepare(db, next, input.getWarehouse(), input.getDistrict()); var r = query.executeQuery()) {
            if (!r.next()) throw new SQLException("Missing district");
            return r.getInt(1);
        }
    }

    private List<Line> readLines(Connection db, String sql, int... args) throws SQLException {
        var rows = new ArrayList<Line>();
        try (var query = prepare(db, sql, args); var r = query.executeQuery()) {
            while (r.next()) rows.add(new Line(r.getInt(1), r.getInt(2), r.getInt(3), r.getInt(4), r.getInt(5), r.getInt(6)));
        }
        return rows;
    }

    @Override
    protected Event read(Connection reader, StockLevelPlan plan, String name) throws SQLException {
        Input p = plan.input();
        int w = p.getWarehouse(), d = p.getDistrict(), n = nextOrder(reader, p);
        var matched = readLines(reader, lineQuery + " WHERE " + window + lineOrder, w, d, n - 20, n);
        var rows = new ArrayList<Stock>();
        var low = new ArrayList<Integer>();
        int count = 0;
        try (var query = prepare(reader, stockQuery, p.getThreshold(), p.getThreshold(), w, w, d, n - 20, n);
             var r = query.executeQuery()) {
            while (r.next()) {
                rows.add(new Stock(r.getInt(1), r.getInt(2), r.getInt(3), r.getInt(4)));
                if (r.getBoolean(5)) low.add(r.getInt(2));
                count = r.getInt(6);
            }
        }
        var event = Event.scan(name, p, n, matched, rows);
        event.lowItems = low;
        event.lowStock = count;
        return event;
    }

    @Override
    protected Event write(Connection writer, StockLevelPlan plan) throws SQLException {
        var event = Event.named("b_update");
        event.updates = plan.updates();
        event.affected = 0;
        for (Stock s : event.updates) {
            try (var statement = prepare(writer, update, s.getQuantity(), s.getVersion(), s.getWarehouse(), s.getItem())) {
                if (statement.executeUpdate() != 1) throw new SQLException("Unconfirmed stock update");
                event.affected++;
            }
        }
        return event;
    }

    @Override protected Event commit(String name) { return Event.named(name); }
}
