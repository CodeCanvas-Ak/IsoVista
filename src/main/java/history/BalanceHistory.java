package history;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Value;

import java.beans.ConstructorProperties;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** Fixed SmallBank population and one Amalgamate. Money and write versions are independent. */
public final class BalanceHistory extends PredicateHistory<BalanceHistory.Event> {
    public static final String TYPE = "smallbank-balance";
    public static final String FORMAT = "smallbank-balance-history/v1";
    public static final String SAVINGS = "savings", CHECKING = "checking";
    private static final List<String> NAMES = List.of("alice", "bob", "carol", "dave");

    @Value
    @AllArgsConstructor(onConstructor_ = @ConstructorProperties({"mode", "customer", "source", "target"}))
    public static class Input {
        String mode, customer, source, target;

        public boolean pair() { return "pair".equals(mode); }

        public boolean valid() {
            if (source == null || target == null || customer == null || !NAMES.contains(source)
                    || !NAMES.contains(target) || !NAMES.contains(customer) || source.equals(target)) return false;
            // Pair reads the named customer and the next customer in the fixed population.
            if (pair()) return NAMES.indexOf(customer) + 1 < NAMES.size();
            // A read of only the target's unchanged savings cannot pin B after A in a version graph.
            return "split".equals(mode) && !customer.equals(target);
        }

        public String peer() { return NAMES.get(NAMES.indexOf(customer) + 1); }
    }

    @Value
    @AllArgsConstructor(onConstructor_ = @ConstructorProperties({"id", "name", "kind", "cents", "version"}))
    public static class Row {
        int id;
        String name, kind;
        long cents;
        int version;

        public long key() { return 2L * id - (SAVINGS.equals(kind) ? 1 : 0); }

        public boolean sameAccount(Row other) {
            return id == other.id && name.equals(other.name) && kind.equals(other.kind);
        }
    }

    public static List<Row> preload() {
        var rows = new ArrayList<Row>();
        for (int id = 1; id <= NAMES.size(); id++) {
            String name = NAMES.get(id - 1);
            rows.add(new Row(id, name, SAVINGS, 1000L * id, 0));
            rows.add(new Row(id, name, CHECKING, 200L * id, 0));
        }
        return rows;
    }

    public static long sum(List<Row> rows) {
        long total = 0;
        for (Row row : rows) total = Math.addExact(total, row.cents);
        return total;
    }

    public static List<Row> transferRows(List<Row> rows, Input p) {
        return rows.stream().filter(r -> r.name.equals(p.source)
                || (r.name.equals(p.target) && CHECKING.equals(r.kind))).collect(Collectors.toList());
    }

    public static List<Row> afterTransfer(List<Row> rows, Input p) {
        long amount = sum(rows.stream().filter(r -> r.name.equals(p.source)).collect(Collectors.toList()));
        var result = new ArrayList<Row>();
        for (Row row : rows) {
            if (row.name.equals(p.source)) result.add(new Row(row.id, row.name, row.kind, 0, 1));
            else if (row.name.equals(p.target) && CHECKING.equals(row.kind)) {
                result.add(new Row(row.id, row.name, row.kind, Math.addExact(row.cents, amount), 1));
            } else result.add(row);
        }
        return result;
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Event {
        public String event;
        public Input input;
        public List<Row> rows, updates;
        public Integer rowCount, affected;
        public Boolean complete;
        public Long totalCents;

        public static Event named(String name) {
            var e = new Event();
            e.event = name;
            return e;
        }

        public static Event observed(String name, Input p, List<Row> rows) {
            var e = named(name);
            e.input = p;
            e.rows = rows;
            e.rowCount = rows.size();
            e.complete = true;
            e.totalCents = sum(rows);
            return e;
        }

        private boolean validRead() {
            if (!Boolean.TRUE.equals(complete) || input == null || !input.valid() || rows == null
                    || !Integer.valueOf(rows.size()).equals(rowCount) || totalCents == null
                    || rows.stream().anyMatch(Objects::isNull)) return false;
            try {
                sum(rows);
                return true;
            } catch (ArithmeticException invalid) {
                return false;
            }
        }
    }

    public static BalanceHistory load(Path path) throws IOException {
        var h = JSON.readValue(path.toFile(), BalanceHistory.class);
        if (h == null || !FORMAT.equals(h.format)) throw new IOException("Unsupported SmallBank balance history");
        return h;
    }

    public Event initial() { return events.get(0); }
    public Event first() { return events.get(1); }
    public Event writer() { return events.get(2); }
    public Event second() { return events.get(4); }
    public String diffFile() { return "balance_diff.json"; }

    @Override
    public String incompleteReason() {
        var order = List.of("initial", "a_read_1", "b_amalgamate", "b_commit", "a_read_2", "a_commit");
        if (events == null || events.size() != order.size()) return "Missing Balance observations or commits";
        for (int i = 0; i < order.size(); i++) {
            var e = events.get(i);
            if (e == null || !order.get(i).equals(e.event)) return "Unconfirmed step " + order.get(i);
            if (i == 3 || i == 5) {
                if (e.input != null || e.rows != null || e.complete != null || e.rowCount != null
                        || e.totalCents != null) return "Unexpected commit payload";
            } else if (!e.validRead() || !initial().input.equals(e.input)) {
                return "Incomplete or mismatched " + e.event;
            }
            if (i != 2 && (e.updates != null || e.affected != null)) return "Unexpected update at " + e.event;
        }
        var p = initial().input;
        var table = initial().rows;
        if (!preload().equals(table) || initial().totalCents != sum(table)) return "Unconfirmed initial balances";
        var b = writer();
        if (!Integer.valueOf(3).equals(b.affected) || !transferRows(table, p).equals(b.rows)
                || !transferRows(afterTransfer(table, p), p).equals(b.updates) || b.totalCents != sum(b.rows)) {
            return "Amalgamate needs all three old balances and confirmed new versions";
        }
        if (!p.pair()) {
            try {
                Math.addExact(first().totalCents, second().totalCents);
            } catch (ArithmeticException overflow) {
                return "Balance outside signed 64-bit cents";
            }
        }
        return null;
    }

    public List<Row> expected(boolean second, boolean transferred) {
        var p = initial().input;
        var table = transferred ? afterTransfer(initial().rows, p) : initial().rows;
        return table.stream().filter(r -> p.pair() ? r.name.equals(p.customer) || r.name.equals(p.peer())
                : r.name.equals(p.customer) && r.kind.equals(second ? CHECKING : SAVINGS)).collect(Collectors.toList());
    }

    public boolean matchesSnapshot() {
        return first().rows.equals(expected(false, false)) && second().rows.equals(expected(true, false))
                && first().totalCents == sum(first().rows) && second().totalCents == sum(second().rows);
    }

    @Override
    public Map<String, Object> difference() {
        var diff = new LinkedHashMap<String, Object>();
        diff.put("input", initial().input);
        diff.put("first", first().rows);
        diff.put("second", second().rows);
        diff.put("expected_first", expected(false, false));
        diff.put("expected_second", expected(true, false));
        diff.put("second_after_transfer", expected(true, true));
        diff.put("writer_before", writer().rows);
        diff.put("writer_after", writer().updates);
        diff.put("matches_snapshot", matchesSnapshot());
        if (initial().input.pair()) {
            diff.put("first_cents", first().totalCents);
            diff.put("second_cents", second().totalCents);
        } else {
            diff.put("balance_cents", Math.addExact(first().totalCents, second().totalCents));
            diff.put("before_cents", sum(expected(false, false)) + sum(expected(true, false)));
            diff.put("after_cents", sum(expected(false, true)) + sum(expected(true, true)));
        }
        return diff;
    }
}
