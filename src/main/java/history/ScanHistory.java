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

/** YCSB JDBC scan subset. All reads use the same inclusive start and ordered prefix length. */
public final class ScanHistory extends PredicateHistory<ScanHistory.Event> {
    public static final String TYPE = "ycsb-scan";
    public static final String FORMAT = "ycsb-scan-history/v1";
    public static final String DUAL = "ycsb-scan-history/v2";
    public static final String MUTATION = "ycsb-scan-history/v3";
    public static final String RETRY = "ycsb-scan-history/v4";
    public static final String INTERLEAVED = "ycsb-scan-history/v5";

    @Value
    public static class Timing {
        int rollbackCount;
        int insertAfterRollback;

        @ConstructorProperties({"rollbackCount", "insertAfterRollback"})
        public Timing(int rollbackCount, int insertAfterRollback) {
            this.rollbackCount = rollbackCount;
            this.insertAfterRollback = insertAfterRollback;
        }

        public boolean valid() {
            return rollbackCount >= 2 && rollbackCount <= 8
                    && insertAfterRollback >= 1 && insertAfterRollback <= rollbackCount;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Timing timing;

    private static final List<String> RETRY_ORDER = List.of("initial", "a_read_1", "b_update",
            "c_delete_timeout", "c_rollback", "b_commit", "a_read_2", "c_retry_read",
            "c_stale_delete", "c_delete", "c_commit", "a_read_3", "a_commit");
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
        public Row updated;
        public Row deleted;
        public Integer affected_rows;
        public Row target;
        public String sql_state;
        public Integer vendor_code;
        public Integer attempt;

        public Event attempt(Integer number) {
            attempt = number;
            return this;
        }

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
        if (h == null || (!FORMAT.equals(h.format) && !DUAL.equals(h.format) && !MUTATION.equals(h.format) && !RETRY.equals(h.format) && !INTERLEAVED.equals(h.format))) throw new IOException("Unsupported YCSB Scan history");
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

    public static boolean validMutation(List<Row> initial, Row update, Row delete) {
        return validChange(initial, update, delete, false);
    }

    public static boolean validRetry(List<Row> initial, Row update, Row delete) {
        return validChange(initial, update, delete, true);
    }

    private static boolean validChange(List<Row> initial, Row update, Row delete, boolean sameKey) {
        if (initial == null || !validRow(update) || !validRow(delete) || update.key.equals(delete.key) != sameKey) return false;
        boolean changes = false;
        String last = "";
        for (var row : initial) {
            if (!validRow(row) || row.key.compareTo(last) <= 0) return false;
            last = row.key;
            if (row.key.equals(update.key)) changes = row.field0 != update.field0;
        }
        return changes && initial.contains(delete);
    }

    public static boolean lockTimeout(Event event, boolean postgres) {
        return postgres ? "55P03".equals(event.sql_state) && Integer.valueOf(0).equals(event.vendor_code)
                : "HYT00".equals(event.sql_state) && Integer.valueOf(50200).equals(event.vendor_code);
    }

    public boolean interleaved() { return INTERLEAVED.equals(format); }
    public boolean retry() { return RETRY.equals(format) || interleaved(); }
    private Event fromEnd(int offset) { return events.get(events.size() - offset); }
    private Event firstTimeout() { return events.get(interleaved() ? 4 : 3); }
    public List<Event> probes() {
        return events.stream().filter(e -> "a_read_probe".equals(e.event)).collect(Collectors.toList());
    }
    public boolean mutation() { return MUTATION.equals(format) || retry(); }
    private Event deletion() { return retry() ? fromEnd(4) : events.get(3); }
    public Event third() { return fromEnd(2); }
    public boolean updateFirst() { return retry() || "b_commit".equals(events.get(4).event); }
    public Event initial() { return events.get(0); }
    public Event first() { return events.get(1); }
    public Row inserted() { return events.get(2).inserted; }
    public boolean dual() { return DUAL.equals(format); }
    public Row secondInsert() { return dual() ? events.get(3).inserted : null; }
    public Event second() { return retry() ? fromEnd(7) : events.get(dual() ? 6 : mutation() ? 5 : 4); }

    private List<String> interleavedOrder() {
        var order = new ArrayList<>(List.of("initial", "a_read_1", "b_update", "d_insert"));
        for (int i = 1; i <= timing.rollbackCount; i++) {
            if (i > 1) order.add("c_retry_old");
            order.add("c_delete_timeout");
            order.add("c_rollback");
            if (i == timing.insertAfterRollback) order.add("d_commit");
            order.add("a_read_probe");
        }
        order.addAll(RETRY_ORDER.subList(RETRY_ORDER.indexOf("b_commit"), RETRY_ORDER.size()));
        return order;
    }

    public String incompleteReason() {
        if (interleaved() != (timing != null) || (timing != null && !timing.valid())) return "Invalid retry timing";
        var order = dual()
                ? List.of("initial", "a_read_1", "b_insert", "c_insert", "b_commit", "c_commit", "a_read_2", "a_commit")
                : List.of("initial", "a_read_1", "b_insert", "b_commit", "a_read_2", "a_commit");
        if (retry()) {
            order = interleaved() ? interleavedOrder() : RETRY_ORDER;
        } else if (mutation()) {
            if (events == null || events.size() != 9 || events.get(4) == null) return "Missing mutation observations";
            order = List.of("initial", "a_read_1", "b_update", "c_delete", updateFirst() ? "b_commit" : "c_commit",
                    "a_read_2", updateFirst() ? "c_commit" : "b_commit", "a_read_3", "a_commit");
        }
        if (events == null || events.size() != order.size()) return "Missing scan observations or commits";
        int attempt = 1;
        for (int i = 0; i < order.size(); i++) {
            var e = events.get(i);
            if (e == null || !order.get(i).equals(e.event)) return "Unconfirmed step " + order.get(i);
            boolean scan = e.event.startsWith("a_read_");
            boolean probe = e.event.equals("a_read_probe");
            if (interleaved() && (probe || e.event.startsWith("c_"))) {
                if (!Integer.valueOf(attempt).equals(e.attempt)) return "Wrong attempt at " + e.event;
                if (probe) attempt++;
            } else if (e.attempt != null) return "Unexpected attempt at " + e.event;
            boolean timeout = e.event.equals("c_delete_timeout");
            boolean stale = e.event.equals("c_stale_delete");
            boolean insert = e.event.endsWith("_insert");
            boolean update = e.event.equals("b_update");
            boolean delete = e.event.equals("c_delete");
            if (i == 0 || scan || e.event.equals("c_retry_read") || e.event.equals("c_retry_old")) {
                if (!Boolean.TRUE.equals(e.complete) || e.rows == null || !Integer.valueOf(e.rows.size()).equals(e.row_count)
                        || !e.rows.stream().allMatch(ScanHistory::validRow)) return "Incomplete result at " + e.event;
            } else if (e.rows != null || e.row_count != null || e.complete != null) {
                return "Unexpected result at " + e.event;
            }
            if (((dual() || mutation()) && scan) != (e.minField0 != null)) return "Unexpected or missing field bound at " + e.event;
            if (!scan && e.query != null) return "Unexpected predicate at " + e.event;
            if (update != (e.updated != null) || delete != (e.deleted != null) || insert != (e.inserted != null)
                    || (timeout || stale) != (e.target != null) || timeout != (e.sql_state != null)
                    || timeout != (e.vendor_code != null)) return "Unexpected write evidence at " + e.event;
            if (insert || update || delete || stale) {
                if (!Integer.valueOf(stale ? 0 : 1).equals(e.affected_rows)) return "Wrong row count at " + e.event;
            } else if (e.affected_rows != null) return "Unexpected affected rows at " + e.event;
        }
        if ((dual() || mutation()) && !first().minField0.equals(second().minField0)) return "Changed field bound";
        if (first().query == null || !first().query.valid() || !first().query.equals(second().query)) {
            return "Expected two identical ascending scans with positive recordCount";
        }
        if (mutation()) {
            if (!first().query.equals(third().query) || !first().minField0.equals(third().minField0)) return "Changed final scan";
            var updated = events.get(2).updated;
            if (retry()) {
                var timeout = firstTimeout();
                if (!lockTimeout(timeout, true) && !lockTimeout(timeout, false)) return "Unsupported lock failure";
                if (!validRetry(initial().rows, updated, timeout.target) || !timeout.target.equals(fromEnd(5).target)
                        || !fromEnd(6).rows.equals(List.of(updated)) || !updated.equals(deletion().deleted)) {
                    return "Inconsistent retry read or delete predicates";
                }
                if (interleaved()) {
                    if (!validSetup(initial().rows, events.get(3).inserted)) return "Invalid interleaved insert";
                    for (var e : events) {
                        if (e.event.equals("c_delete_timeout") && (!timeout.target.equals(e.target)
                                || !lockTimeout(e, lockTimeout(timeout, true)))) return "Inconsistent timeout";
                        if (e.event.equals("c_retry_old") && !e.rows.equals(List.of(timeout.target))) return "Wrong retry version";
                        if (e.event.equals("a_read_probe") && (!first().query.equals(e.query)
                                || !first().minField0.equals(e.minField0))) return "Changed probe predicate";
                    }
                }
            } else if (!validMutation(initial().rows, updated, deletion().deleted)) return "Invalid update or delete";
            return null;
        }
        if (!validSetup(initial().rows, inserted())) return "Expected an ordered initial table and a fresh insert";
        if (dual() && (!validSetup(initial().rows, secondInsert()) || inserted().key.equals(secondInsert().key))) {
            return "Expected a distinct successful second insert";
        }
        return null;
    }

    public List<Row> snapshot() { return first().query.window(initial().rows, first().minField0); }

    public List<Row> mutatedTable(boolean updated, boolean deleted) {
        var rows = new ArrayList<>(initial().rows);
        if (updated) {
            var replacement = events.get(2).updated;
            rows.replaceAll(row -> row.key.equals(replacement.key) ? replacement : row);
        }
        if (deleted) rows.remove(deletion().deleted);
        if (interleaved()) {
            rows.add(events.get(3).inserted);
            rows.sort(Comparator.comparing(Row::getKey));
        }
        return rows;
    }

    public List<Row> mutationWindow(boolean updated, boolean deleted) {
        return first().query.window(mutatedTable(updated, deleted), first().minField0);
    }

    public List<Row> intermediate() { return mutationWindow(updateFirst(), !updateFirst()); }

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
        if (mutation()) {
            var middle = intermediate();
            var end = mutationWindow(true, true);
            var diff = new LinkedHashMap<String, Object>();
            diff.put("query", first().query);
            diff.put("minField0", first().minField0);
            diff.put("commit_order", interleaved() ? "DBC" : updateFirst() ? "BC" : "CB");
            diff.put("updated", events.get(2).updated);
            diff.put("deleted", deletion().deleted);
            if (retry()) {
                if (interleaved()) {
                    diff.put("timing", timing);
                    diff.put("inserted", events.get(3).inserted);
                    diff.put("failed_deletes", events.stream().filter(e -> e.event.equals("c_delete_timeout")).collect(Collectors.toList()));
                    diff.put("probes", probes().stream().map(e -> e.rows).collect(Collectors.toList()));
                    diff.put("expected_after_insert", mutationWindow(false, false));
                } else diff.put("failed_delete", firstTimeout());
                diff.put("rollback_confirmed", true);
                diff.put("retry_read", fromEnd(6).rows);
                diff.put("stale_delete", fromEnd(5));
            }
            diff.put("expected_snapshot", before);
            diff.put(interleaved() ? "expected_after_update" : "expected_after_first_commit", middle);
            diff.put(interleaved() ? "expected_after_delete" : "expected_after_both", end);
            diff.put("first", first().rows);
            diff.put("second", second().rows);
            diff.put("third", third().rows);
            var insertedWindow = interleaved() ? mutationWindow(false, false) : before;
            boolean stable = !interleaved() || probes().stream().allMatch(e -> e.rows.equals(before));
            boolean current = !interleaved() || probes().stream().allMatch(e ->
                    e.rows.equals(e.attempt < timing.insertAfterRollback ? before : insertedWindow));
            diff.put("matches_snapshot", stable && first().rows.equals(before) && second().rows.equals(before) && third().rows.equals(before));
            diff.put("matches_committed", current && first().rows.equals(before) && second().rows.equals(middle) && third().rows.equals(end));
            return diff;
        }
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
