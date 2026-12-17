package collector;

import history.DutyHistory;
import history.DutyHistory.Event;
import history.DutyHistory.Input;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static history.DutyHistory.*;
import static org.junit.jupiter.api.Assertions.*;

class CockroachDutyTest {
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp;
    private final Map<String, Object> summary = new HashMap<>();
    private final List<Event> events = new ArrayList<>();
    private final List<String> calls = new ArrayList<>();

    private Connection session(String who, String failure) {
        return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    String call = who + "." + method.getName();
                    boolean first = !calls.contains(call);
                    calls.add(call);
                    if (first && failure != null && method.getName().equals("commit")) {
                        throw new SQLException("injected", failure);
                    }
                    return null;
                });
    }

    @Test
    void rollbackFailureKeepsTheOriginalConflictAndStopsRetries() {
        var broken = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> { throw new SQLException("rollback failed", "08006"); });
        var duty = new CockroachDuty(broken, session("B", null), summary,
                (db, id) -> { throw new SQLException("conflict", "40001"); },
                (db, name) -> fail("must not count"), events::add, temp.resolve("commits.jsonl"));
        var error = assertThrows(SQLException.class, () -> duty.run(new Input("serial", 2)));
        assertEquals("40001", error.getSQLState());
        assertEquals("08006", summary.get("rollback_sql_state"));
        assertEquals("a_update", summary.get("failed_step"));
        assertEquals(1, summary.get("failed_attempt"));
        assertEquals(1, error.getSuppressed().length);
    }

    @Test
    void failedTraceDoesNotLoseCommitOrSkipRollback() throws Exception {
        for (String state : List.of("40001", "ok")) {
            calls.clear();
            var journal = temp.resolve(state);
            var duty = new CockroachDuty(session("A", state.equals("ok") ? null : state), session("B", null),
                    summary, (db, id) -> 1, (db, name) -> Event.count(name, 1, List.of(2)),
                    event -> { if (event.outcome != null) throw new java.io.IOException("disk full"); }, journal);
            assertThrows(java.io.IOException.class, () -> duty.run(new Input("serial", 2)));
            var lines = java.nio.file.Files.readAllLines(journal);
            assertEquals(2, lines.size());
            assertEquals("intent", JSON.readTree(lines.get(0)).get("phase").asText());
            assertEquals(state.equals("ok") ? COMMIT : ABORT, JSON.readTree(lines.get(1)).get("phase").asText());
            assertEquals(!state.equals("ok"), calls.contains("A.rollback"));
            assertEquals("a_end", summary.get("failed_step"));
        }
    }

    @Test
    void commitConflictStartsOverAndCanReverseTheWinner() throws Exception {
        var input = new Input("concurrent", 2);
        events.add(Event.roster("initial", input, List.of(1, 2), List.of()));
        var duty = new CockroachDuty(session("A", "40001"), session("B", null), summary,
                (db, id) -> 1, (db, name) -> {
                    if (calls.contains("B.commit")) return Event.count(name, 0, List.of());
                    return Event.count(name, 1, List.of(name.startsWith("a") ? 2 : 1));
                }, events::add, temp.resolve("commits.jsonl"));
        assertEquals(Map.of("A", ROLLBACK, "B", COMMIT), duty.run(input));
        assertEquals(List.of("A.commit", "A.rollback", "B.commit", "A.rollback"), calls);
        assertEquals(false, summary.get("schedule_complete"));
        events.add(Event.roster("final", input, List.of(1), List.of(2)));
        var history = new DutyHistory();
        history.format = ATTEMPT_FORMAT;
        history.events = events;
        assertNull(history.incompleteReason());
        assertEquals(List.of(), history.difference().get("seen_by_a"));
        assertEquals(2, history.step("a_update").attempt);
        history.step("a_count").onDuty = List.of(2);
        assertNotNull(history.incompleteReason());
    }

    @Test
    void unknownCommitIsNeverReplayed() {
        for (String state : List.of("40003", "08006", "57014")) {
            calls.clear();
            var duty = new CockroachDuty(session("A", state), session("B", null), summary,
                    (db, id) -> 1, (db, name) -> Event.count(name, 1, List.of(2)), events::add, temp.resolve("commits.jsonl"));
            assertEquals(state, assertThrows(SQLException.class, () -> duty.run(new Input("serial", 2))).getSQLState());
            assertEquals(1, summary.get("outcome_unknown"));
            assertEquals("a_end", summary.get("failed_step"));
            assertEquals(List.of("A.commit"), calls);
        }
    }

    @Test
    void failureAtUpdateOrCountExhaustsBudgetWithoutInventingRows() {
        for (boolean atUpdate : List.of(true, false)) {
            events.clear();
            calls.clear();
            var duty = new CockroachDuty(session("A", null), session("B", null), summary,
                    (db, id) -> {
                        if (atUpdate && id == 2) throw new SQLException("restart", "40001");
                        return 1;
                    }, (db, name) -> {
                        if (name.equals("b_count")) throw new SQLException("restart", "40001");
                        return Event.count(name, 1, List.of(2));
                    }, events::add, temp.resolve("commits.jsonl"));
            assertThrows(SQLException.class, () -> duty.run(new Input("concurrent", 2)));
            assertEquals(2, summary.get("retry_exhausted"));
            int n = 0;
            for (Event e : events) {
                if (!ABORT.equals(e.outcome)) continue;
                assertEquals(++n, e.attempt);
                assertEquals(atUpdate ? "b_update" : "b_count", e.event);
                assertNull(e.count);
                assertNull(e.onDuty);
                assertNull(e.affected);
            }
            assertEquals(3, n);
            assertEquals(3, calls.stream().filter("B.rollback"::equals).count());
        }
    }
}
