package history;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Value;

import java.beans.ConstructorProperties;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** YCSB JDBC scan subset. Both reads use the same inclusive start and ordered prefix length. */
public final class ScanHistory extends PredicateHistory<ScanHistory.Event> {
    public static final String TYPE = "ycsb-scan";
    public static final String FORMAT = "ycsb-scan-history/v1";
    public static final String DUAL = "ycsb-scan-history/v2";
    private static final Pattern KEY = Pattern.compile("user[0-9]{1,20}");

    @Value
    public static class Row {
        String key;
        long field0;

        @ConstructorProperties({"key", "field0"})
        public Row(String key, long field0) {
            this.key = key;
            this.field0 = field0;
        }
    }

    @Value
    public static class Query {
        String startKey;
        int recordCount;
        String order;

        @ConstructorProperties({"startKey", "recordCount", "order"})
        public Query(String startKey, int recordCount, String order) {
            this.startKey = startKey;
            this.recordCount = recordCount;
            this.order = order;
        }

        public boolean valid() {
            return startKey != null && KEY.matcher(startKey).matches() && recordCount > 0 && "key_asc".equals(order);
        }

        public List<Row> window(List<Row> rows, Long minimum) {
            return rows.stream().filter(r -> r.key.compareTo(startKey) >= 0)
                    .filter(r -> minimum == null || r.field0 >= minimum)
                    .limit(recordCount).collect(Collectors.toList());
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Event {
        public String event;
        public Query query;
        public Long minField0;
        public List<Row> rows;
        public Integer row_count;
        public Boolean complete;
        public Row inserted;
        public Integer affected_rows;

        public static Event named(String name) {
            Event e = new Event();
            e.event = name;
            return e;
        }

        public static Event read(String name, Query query, List<Row> rows) {
            Event e = named(name);
            e.query = query;
            e.rows = rows;
            e.row_count = rows.size();
            e.complete = true;
            return e;
        }
    }

    public String diffFile() { return "scan_diff.json"; }

    public static ScanHistory load(Path path) throws IOException {
        var h = JSON.readValue(path.toFile(), ScanHistory.class);
        if (h == null || (!FORMAT.equals(h.format) && !DUAL.equals(h.format))) throw new IOException("Unsupported YCSB Scan history");
        return h;
    }

    private static boolean validRow(Row row) {
        return row != null && row.key != null && KEY.matcher(row.key).matches();
    }

    public static boolean validSetup(List<Row> initial, Row insert) {
        if (initial == null || !validRow(insert)) return false;
        String last = "";
        for (var row : initial) {
            if (!validRow(row) || row.key.compareTo(last) <= 0 || row.key.equals(insert.key)) return false;
            last = row.key;
        }
        return true;
    }

    public Event initial() { return events.get(0); }
    public Event first() { return events.get(1); }
    public Row inserted() { return events.get(2).inserted; }
    public boolean dual() { return DUAL.equals(format); }
    public Row secondInsert() { return dual() ? events.get(3).inserted : null; }
    public Event second() { return events.get(dual() ? 6 : 4); }

    public String incompleteReason() {
        var order = dual()
                ? List.of("initial", "a_read_1", "b_insert", "c_insert", "b_commit", "c_commit", "a_read_2", "a_commit")
                : List.of("initial", "a_read_1", "b_insert", "b_commit", "a_read_2", "a_commit");
        if (events == null || events.size() != order.size()) return "Missing scan observations or commits";
        for (int i = 0; i < order.size(); i++) {
            var e = events.get(i);
            if (e == null || !order.get(i).equals(e.event)) return "Unconfirmed step " + order.get(i);
            boolean scan = i == 1 || i == order.size() - 2;
            boolean write = i == 2 || (dual() && i == 3);
            if (i == 0 || scan) {
                if (!Boolean.TRUE.equals(e.complete) || e.rows == null || !Integer.valueOf(e.rows.size()).equals(e.row_count)
                        || !e.rows.stream().allMatch(ScanHistory::validRow)) return "Incomplete result at " + e.event;
            } else if (e.rows != null || e.row_count != null || e.complete != null) {
                return "Unexpected result at " + e.event;
            }
            if ((dual() && scan) != (e.minField0 != null)) return "Unexpected or missing field bound at " + e.event;
            if (!scan && e.query != null) return "Unexpected predicate at " + e.event;
            if (!write && (e.inserted != null || e.affected_rows != null)) return "Unexpected write at " + e.event;
        }
        if (dual() && !first().minField0.equals(second().minField0)) return "Changed field bound";
        if (first().query == null || !first().query.valid() || !first().query.equals(second().query)) {
            return "Expected two identical ascending scans with positive recordCount";
        }
        if (!Integer.valueOf(1).equals(events.get(2).affected_rows) || !validSetup(initial().rows, inserted())) {
            return "Expected an ordered initial table and a successful fresh insert";
        }
        if (dual() && (!Integer.valueOf(1).equals(events.get(3).affected_rows)
                || !validSetup(initial().rows, secondInsert()) || inserted().key.equals(secondInsert().key))) {
            return "Expected a distinct successful second insert";
        }
        return null;
    }

    public List<Row> snapshot() { return first().query.window(initial().rows, first().minField0); }

    public List<Row> afterInsert() {
        var rows = new ArrayList<>(initial().rows);
        rows.add(inserted());
        if (dual()) rows.add(secondInsert());
        rows.sort(Comparator.comparing(Row::getKey));
        return first().query.window(rows, first().minField0);
    }

    private static List<Row> minus(List<Row> left, List<Row> right) {
        var rows = new ArrayList<>(left);
        rows.removeAll(new HashSet<>(right));
        return rows;
    }

    public Map<String, Object> difference() {
        var before = snapshot();
        var after = afterInsert();
        var first = first().rows;
        var second = second().rows;
        var diff = new LinkedHashMap<String, Object>();
        diff.put("query", first().query);
        diff.put("inserted", inserted());
        if (dual()) {
            diff.put("minField0", first().minField0);
            diff.put("second_inserted", secondInsert());
        }
        diff.put("expected_snapshot", before);
        diff.put("expected_after_insert", after);
        diff.put("first", first);
        diff.put("second", second);
        diff.put("added", minus(second, first));
        diff.put("removed", minus(first, second));
        // A displaced tail is explained only by a complete transition to the recomputed prefix.
        boolean shifted = first.equals(before) && second.equals(after) && !before.equals(after);
        diff.put("displaced", shifted ? minus(before, after) : List.of());
        diff.put("first_matches_snapshot", first.equals(before));
        diff.put("second_matches_snapshot", second.equals(before));
        diff.put("second_matches_after_insert", second.equals(after));
        return diff;
    }
}
