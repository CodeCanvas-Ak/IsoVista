package history;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Value;

import java.beans.ConstructorProperties;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Collectors;

/** Cahill et al., SIGMOD 2008, Example 1. A and B each update one distinct doctor on shift 1. */
public final class DutyHistory extends PredicateHistory<DutyHistory.Event> {
    public static final String TYPE = "doctor-duty";
    public static final String FORMAT = "doctor-duty-history/v1";
    public static final String ATTEMPT_FORMAT = "doctor-duty-history/v2";
    public static final int MAX_ATTEMPTS = 3;
    public static final String COMMIT = "committed";
    public static final String ROLLBACK = "rolled_back";
    public static final String DEADLOCK = "deadlock";
    public static final String ABORT = "serialization_failure";
    public static final String YDB_ABORT = "ydb_aborted";

    @Value
    @AllArgsConstructor(onConstructor_ = @ConstructorProperties({"schedule", "doctors"}))
    public static class Input {
        String schedule;
        int doctors;

        public boolean valid() {
            return schedule != null && Set.of("concurrent", "staggered", "serial").contains(schedule)
                    && (doctors == 2 || doctors == 3);
        }

        public List<Integer> roster() {
            return IntStream.rangeClosed(1, doctors).boxed().collect(Collectors.toList());
        }

        public List<String> steps() {
            switch (schedule) {
                case "concurrent": return List.of("a_update", "b_update", "a_count", "b_count", "a_end", "b_end");
                case "staggered": return List.of("a_update", "b_update", "a_count", "a_end", "b_count", "b_end");
                case "serial": return List.of("a_update", "a_count", "a_end", "b_update", "b_count", "b_end");
                default: throw new IllegalArgumentException("Unknown duty schedule");
            }
        }
    }

    @EqualsAndHashCode
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Event {
        public String event, outcome, sqlState;
        public Input input;
        public Integer doctor, affected, count, errorCode, attempt;
        public List<Integer> onDuty, reserve;
        public Boolean complete;

        private static Event named(String name) {
            Event e = new Event();
            e.event = name;
            e.complete = true;
            return e;
        }

        public static Event roster(String name, Input input, List<Integer> onDuty, List<Integer> reserve) {
            Event e = named(name);
            e.input = input;
            e.onDuty = onDuty;
            e.reserve = reserve;
            return e;
        }

        public static Event update(String name, int doctor, int affected) {
            Event e = named(name);
            e.doctor = doctor;
            e.affected = affected;
            return e;
        }

        public static Event count(String name, int count, List<Integer> ids) {
            Event e = named(name);
            e.count = count;
            e.onDuty = ids;
            return e;
        }

        public static Event deadlock(String name) {
            Event e = end(name, DEADLOCK, "40001");
            e.errorCode = 1213;
            return e;
        }

        public static Event end(String name, String outcome, String state) {
            Event e = named(name);
            e.outcome = outcome;
            e.sqlState = state;
            return e;
        }
    }

    public static DutyHistory load(Path path) throws IOException {
        var h = JSON.readValue(path.toFile(), DutyHistory.class);
        if (h == null || !(FORMAT.equals(h.format) || ATTEMPT_FORMAT.equals(h.format))) {
            throw new IOException("Unsupported doctor duty history");
        }
        return h;
    }

    public Input input() { return events.get(0).input; }
    public Event step(String name) {
        // A validated v2 history always ends each actor with one complete, non-aborted attempt.
        return events.stream().filter(e -> name.equals(e.event)).reduce((first, last) -> last).orElseThrow();
    }

    @Override
    public String incompleteReason() {
        if (ATTEMPT_FORMAT.equals(format)) return DutyAttempts.validate(this);
        if (events == null || events.size() != 8 || events.stream().anyMatch(java.util.Objects::isNull) || input() == null || !input().valid()) {
            return "Missing or invalid duty observations";
        }
        var initial = input().roster();
        if (!Event.roster("initial", input(), initial, List.of()).equals(events.get(0))) return "Unknown initial shift";
        var remaining = new ArrayList<>(initial);
        List<Integer> reserve = new ArrayList<>();
        var steps = new ArrayList<>(input().steps());
        boolean concurrent = "concurrent".equals(input().schedule);
        if (concurrent && "b_count".equals(events.get(3).event)) java.util.Collections.swap(steps, 2, 3);
        int i = 1;
        for (String name : steps) {
            Event e = events.get(i++);
            int id = name.startsWith("a_") ? 1 : 2;
            Event expected;
            if (name.endsWith("_update")) {
                expected = Event.update(name, id, 1);
            } else if (name.endsWith("_count") && concurrent && DEADLOCK.equals(e.outcome)) {
                expected = Event.deadlock(name);
            } else if (name.endsWith("_count")) {
                // The fixed roster and single conditional update per doctor determine all possible versions.
                var old = new ArrayList<>(initial);
                var current = new ArrayList<>(remaining);
                old.remove(Integer.valueOf(id));
                current.remove(Integer.valueOf(id));
                if (!current.equals(e.onDuty) && !("staggered".equals(input().schedule) && old.equals(e.onDuty))) {
                    return "Unconfirmed duty membership at " + name;
                }
                expected = Event.count(name, e.onDuty.size(), e.onDuty);
            } else {
                var read = step(name.substring(0, 2) + "count");
                if (DEADLOCK.equals(read.outcome)) {
                    expected = Event.end(name, DEADLOCK, "40001");
                } else if (read.count == 0) {
                    expected = Event.end(name, ROLLBACK, null);
                } else if (ABORT.equals(e.outcome) && "concurrent".equals(input().schedule)) {
                    expected = Event.end(name, ABORT, "40001");
                } else {
                    expected = Event.end(name, COMMIT, null);
                    remaining.remove(Integer.valueOf(id));
                    reserve.add(id);
                }
            }
            if (!expected.equals(e)) return "Incomplete or inconsistent " + name;
        }
        if (reserve.isEmpty()) return "No confirmed commit";
        return Event.roster("final", input(), remaining, reserve).equals(events.get(7)) ? null : "Unconfirmed final shift";
    }

    @Override public String diffFile() { return "duty_diff.json"; }

    @Override
    public Map<String, Object> difference() {
        var diff = new LinkedHashMap<String, Object>();
        diff.put("input", input());
        diff.put("initial", events.get(0).onDuty);
        diff.put("seen_by_a", step("a_count").onDuty);
        diff.put("seen_by_b", step("b_count").onDuty);
        diff.put("outcomes", Map.of("A", step("a_end").outcome, "B", step("b_end").outcome));
        if (ATTEMPT_FORMAT.equals(format)) {
            diff.put("attempts", Map.of("A", step("a_end").attempt, "B", step("b_end").attempt));
        }
        diff.put("final_on_duty", step("final").onDuty);
        diff.put("covered", !step("final").onDuty.isEmpty());
        return diff;
    }
}
