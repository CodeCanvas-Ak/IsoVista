package collector;

import generator.smallbank.BalancePlan;
import history.BalanceHistory;
import history.BalanceHistory.Event;
import history.BalanceHistory.Input;
import history.BalanceHistory.Row;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import static history.BalanceHistory.CHECKING;
import static history.BalanceHistory.SAVINGS;

/** Non-locking Balance reads and one atomic Amalgamate on three private SmallBank tables. */
public final class BalanceCollector extends PredicateCollector<BalancePlan, Event> {
    private final String prefix = "dbtest.sb_" + UUID.randomUUID().toString().replace("-", "");
    private final String accounts = prefix + "_account";
    private final String savings = prefix + "_savings";
    private final String checking = prefix + "_checking";
    private final String joined = "SELECT a.id,a.customer,s.cents,s.ver,c.cents,c.ver FROM " + accounts
            + " a JOIN " + savings + " s ON s.id=a.id JOIN " + checking + " c ON c.id=a.id";
    private final String pair = joined + " WHERE a.customer IN (?,?) ORDER BY a.id";

    public BalanceCollector() {
        super(new BalanceHistory(), BalanceHistory.FORMAT);
        summary.put("pair_sql", pair);
        summary.put("savings_sql", lookup(savings));
        summary.put("checking_sql", lookup(checking));
        summary.put("update_sql", List.of(update(savings), update(checking)));
    }

    private String lookup(String table) {
        return "SELECT a.id,a.customer,b.cents,b.ver FROM " + accounts
                + " a JOIN " + table + " b ON b.id=a.id WHERE a.customer=?";
    }

    private static String update(String table) {
        return "UPDATE " + table + " SET cents=?,ver=1 WHERE id=? AND ver=0";
    }

    private List<Row> balances(Connection db, Input p) throws SQLException {
        var rows = new ArrayList<Row>();
        try (var q = p == null ? prepareSql(db, joined + " ORDER BY a.id") : prepareSql(db, pair, p.getCustomer(), p.peer());
             var r = q.executeQuery()) {
            while (r.next()) {
                rows.add(new Row(r.getInt(1), r.getString(2), SAVINGS, r.getLong(3), r.getInt(4)));
                rows.add(new Row(r.getInt(1), r.getString(2), CHECKING, r.getLong(5), r.getInt(6)));
            }
        }
        return rows;
    }

    private Row account(Connection db, String customer, String kind) throws SQLException {
        try (var q = prepareSql(db, lookup(SAVINGS.equals(kind) ? savings : checking), customer);
             var r = q.executeQuery()) {
            if (!r.next()) throw new SQLException("Missing SmallBank account");
            return new Row(r.getInt(1), r.getString(2), kind, r.getLong(3), r.getInt(4));
        }
    }

    @Override
    protected Event initialize(Connection setup, BalancePlan plan, Tables tables) throws SQLException {
        tables.create(accounts, "id INT PRIMARY KEY, customer VARCHAR(32) UNIQUE NOT NULL");
        for (var table : List.of(savings, checking)) {
            tables.create(table, "id INT PRIMARY KEY, cents BIGINT NOT NULL, ver INT NOT NULL");
        }
        for (var row : BalanceHistory.preload()) {
            boolean saving = SAVINGS.equals(row.getKind());
            if (saving) changeOne(setup, "INSERT INTO " + accounts + " VALUES (?,?)", row.getId(), row.getName());
            changeOne(setup, "INSERT INTO " + (saving ? savings : checking) + " VALUES (?,?,0)", row.getId(), row.getCents());
        }
        var rows = balances(setup, null);
        if (!rows.equals(BalanceHistory.preload())) throw new SQLException("SmallBank preload mismatch");
        return Event.observed("initial", plan.input(), rows);
    }

    @Override
    protected Event read(Connection reader, BalancePlan plan, String name) throws SQLException {
        var p = plan.input();
        var rows = p.pair() ? balances(reader, p)
                : List.of(account(reader, p.getCustomer(), "a_read_1".equals(name) ? SAVINGS : CHECKING));
        return Event.observed(name, p, rows);
    }

    @Override
    protected Event write(Connection writer, BalancePlan plan) throws SQLException {
        var p = plan.input();
        var fromSavings = account(writer, p.getSource(), SAVINGS);
        var fromChecking = account(writer, p.getSource(), CHECKING);
        var toChecking = account(writer, p.getTarget(), CHECKING);
        var before = new ArrayList<>(List.of(fromSavings, fromChecking, toChecking));
        before.sort(Comparator.comparingLong(Row::key));
        var event = Event.observed("b_amalgamate", p, before);
        long moved = Math.addExact(fromSavings.getCents(), fromChecking.getCents());
        changeOne(writer, update(savings), 0L, fromSavings.getId());
        changeOne(writer, update(checking), 0L, fromChecking.getId());
        changeOne(writer, update(checking), Math.addExact(toChecking.getCents(), moved), toChecking.getId());
        event.affected = 3;
        var written = new ArrayList<>(List.of(account(writer, p.getSource(), SAVINGS),
                account(writer, p.getSource(), CHECKING), account(writer, p.getTarget(), CHECKING)));
        written.sort(Comparator.comparingLong(Row::key));
        if (!written.equals(BalanceHistory.afterTransfer(before, p))) throw new SQLException("Unexpected Amalgamate writes");
        event.updates = written;
        return event;
    }

    @Override
    protected void auditFinal(Connection setup, BalancePlan plan) throws SQLException {
        var rows = balances(setup, null);
        if (!BalanceHistory.afterTransfer(BalanceHistory.preload(), plan.input()).equals(rows)) {
            throw new SQLException("Committed Amalgamate disagrees with the ledger");
        }
        summary.put("final_balances", rows);
        summary.put("final_cents", BalanceHistory.sum(rows));
    }

    @Override protected Event commit(String name) { return Event.named(name); }
}
