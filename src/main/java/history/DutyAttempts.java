package history;

import history.DutyHistory.Event;

import java.util.ArrayList;
import java.util.List;

import static history.DutyHistory.*;

/** Replay the two actors' first interleaving and bounded, serial retries against the frozen observations. */
final class DutyAttempts {
    private final DutyHistory history;
    private final List<Integer> active;
    private int next = 1;
    private String abortKind;

    private DutyAttempts(DutyHistory history) {
        this.history = history;
        active = new ArrayList<>(history.input().roster());
    }

    static String validate(DutyHistory h) {
        if (h.events == null || h.events.size() < 8 || h.events.size() > 2 + 6 * MAX_ATTEMPTS
                || h.events.stream().anyMatch(java.util.Objects::isNull)
                || h.input() == null || !h.input().valid()
                || !Event.roster("initial", h.input(), h.input().roster(), List.of()).equals(h.events.get(0))) {
            return "Missing duty attempts or invalid initial roster";
        }
        return new DutyAttempts(h).validate();
    }

    private String validate() {
        Actor a = new Actor(1), b = new Actor(2);
        for (String name : history.input().steps()) {
            Actor actor = name.startsWith("a_") ? a : b;
            if (!actor.aborted && !actor.consume(name)) return "Invalid first attempt at " + name;
        }
        for (Actor actor : List.of(a, b)) {
            while (actor.aborted) {
                if (++actor.attempt > MAX_ATTEMPTS) return "Retry budget exceeded";
                actor.aborted = false;
                actor.remaining = null;
                for (String op : List.of("update", "count", "end")) {
                    if (!actor.consume((actor.id == 1 ? "a_" : "b_") + op)) return "Invalid retry at " + op;
                    if (actor.aborted) break;
                }
            }
        }
        var reserve = history.input().roster();
        reserve.removeAll(active);
        if (reserve.isEmpty() || next != history.events.size() - 1
                || !Event.roster("final", history.input(), active, reserve).equals(history.events.get(next))) {
            return "Unconfirmed final shift or extra attempt";
        }
        return null;
    }

    private final class Actor {
        final int id;
        int attempt = 1;
        boolean aborted;
        Integer remaining;

        Actor(int id) { this.id = id; }

        boolean consume(String name) {
            if (next >= history.events.size() - 1) return false;
            Event e = history.events.get(next++);
            Event expected;
            if (ABORT.equals(e.outcome) || YDB_ABORT.equals(e.outcome)) {
                if (name.endsWith("_end") && remaining == 0) return false;
                if (abortKind != null && !abortKind.equals(e.outcome)) return false;
                abortKind = e.outcome;
                if (YDB_ABORT.equals(abortKind)) {
                    // Native ABORTED only. UNDETERMINED (400170) cannot authorize another attempt.
                    expected = Event.end(name, YDB_ABORT, null);
                    expected.errorCode = 400040;
                } else {
                    expected = Event.end(name, ABORT, "40001");
                }
                aborted = true;
            } else if (name.endsWith("_update")) {
                expected = Event.update(name, id, 1);
            } else if (name.endsWith("_count")) {
                List<Integer> visible = new ArrayList<>(active);
                visible.remove(Integer.valueOf(id));
                if (attempt == 1 && "staggered".equals(history.input().getSchedule()) && id == 2
                        && !visible.equals(e.onDuty)) {
                    visible = history.input().roster();
                    visible.remove(Integer.valueOf(id));
                }
                remaining = visible.size();
                expected = Event.count(name, remaining, visible);
            } else {
                expected = Event.end(name, remaining == 0 ? ROLLBACK : COMMIT, null);
                if (remaining > 0) active.remove(Integer.valueOf(id));
            }
            expected.attempt = attempt;
            return expected.equals(e);
        }
    }
}
