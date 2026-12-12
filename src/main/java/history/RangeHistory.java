package history;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Value;

import java.beans.ConstructorProperties;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Closed integer ranges, one immutable initial table, one successful fresh insert and no deletes. */
public final class RangeHistory {
    public static final String TYPE = "range";
    public static final String FORMAT = "range-insert-history/v1";
    public static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS);

    @Value
    public static class Row {
        long id;
        long val;

        @ConstructorProperties({"id", "val"})
        public Row(long id, long val) {
            this.id = id;
            this.val = val;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Event {
        public String event;
        public Long lower, upper;
        public List<Row> rows;
        public Integer row_count;
        public Boolean complete;
        public Row inserted;
        public Integer affected_rows;

        public static Event named(String name) {
            Event result = new Event();
            result.event = name;
            return result;
        }

        public static Event read(String name, Long low, Long high, List<Row> rows) {
            Event result = named(name);
            result.lower = low;
            result.upper = high;
            result.rows = rows;
            result.row_count = rows.size();
            result.complete = true;
            return result;
        }

        private boolean validRead() {
            return Boolean.TRUE.equals(complete) && sorted(rows) && Integer.valueOf(rows.size()).equals(row_count)
                    && inserted == null && affected_rows == null;
        }

        private boolean noRead() {
            return rows == null && complete == null && row_count == null && lower == null && upper == null;
        }
    }

    public String format;
    public List<Event> events;

    public static RangeHistory load(Path path) throws IOException {
        var result = JSON.readValue(path.toFile(), RangeHistory.class);
        if (result == null || !FORMAT.equals(result.format)) throw new IOException("Unsupported range history");
        return result;
    }

    public static boolean sorted(List<Row> rows) {
        if (rows == null || rows.stream().anyMatch(java.util.Objects::isNull)) return false;
        for (int i = 1; i < rows.size(); i++) if (rows.get(i - 1).id >= rows.get(i).id) return false;
        return true;
    }

    public Event initial() { return events.get(0); }
    public Event first() { return events.get(1); }
    public Event insert() { return events.get(2); }
    public Event second() { return events.get(4); }

    /** Missing evidence must never be interpreted as an empty result set. */
    public String incompleteReason() {
        var order = List.of("initial", "a_read_1", "b_insert", "b_commit", "a_read_2", "a_commit");
        if (events == null || events.size() != order.size()) return "Missing observations or commit confirmations";
        for (int i = 0; i < order.size(); i++) {
            Event e = events.get(i);
            if (e == null || !order.get(i).equals(e.event)) return "Unconfirmed interleaving at " + order.get(i);
            if (i == 0 || i == 1 || i == 4) {
                if (!e.validRead()) return "Incomplete or unordered result at " + e.event;
            } else if (!e.noRead() || (i != 2 && (e.inserted != null || e.affected_rows != null))) {
                return "Unexpected event payload at " + e.event;
            }
        }
        if (initial().lower != null || initial().upper != null) return "Initial table scan was bounded";
        if (first().lower == null || first().upper == null || first().lower > first().upper
                || !first().lower.equals(second().lower) || !first().upper.equals(second().upper)) {
            return "Expected two identical inclusive predicates";
        }
        if (!Integer.valueOf(1).equals(insert().affected_rows) || insert().inserted == null
                || initial().rows.stream().anyMatch(r -> r.id == insert().inserted.id)) {
            return "Expected one fresh insert affecting one row";
        }
        return null;
    }

    public boolean inRange(Row row) { return first().lower <= row.id && row.id <= first().upper; }

    public List<Row> initialMatches() {
        return initial().rows.stream().filter(this::inRange).collect(Collectors.toList());
    }

    /** Viper infers missing-key conflicts only for business writes, not all initial rows. */
    public String viperLimitation() {
        var before = initialMatches();
        if (!first().rows.equals(before)) return "Viper cannot validate the first scan against the initial table";
        if (second().rows.equals(before)) return null;
        Row added = insert().inserted;
        if (inRange(added)) {
            before.add(added);
            before.sort(Comparator.comparingLong(Row::getId));
            if (second().rows.equals(before)) return null;
        }
        return "Viper requires the initial range with at most the one fresh insert";
    }

    public Map<String, Object> difference() {
        var before = initialMatches();
        var diff = new LinkedHashMap<String, Object>();
        diff.put("expected_snapshot", before);
        diff.put("insert_in_range", inRange(insert().inserted));
        diff.put("missing_first", minus(before, first().rows));
        diff.put("unexpected_first", minus(first().rows, before));
        diff.put("missing_second", minus(before, second().rows));
        diff.put("unexpected_second", minus(second().rows, before));
        diff.put("added", minus(second().rows, first().rows));
        diff.put("removed", minus(first().rows, second().rows));
        return diff;
    }

    private static List<Row> minus(List<Row> left, List<Row> right) {
        var difference = new ArrayList<>(left);
        difference.removeAll(new java.util.HashSet<>(right));
        return difference;
    }
}
