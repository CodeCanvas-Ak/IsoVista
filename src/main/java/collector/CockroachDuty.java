package collector;

import history.DutyHistory.Event;
import history.DutyHistory.Input;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import static history.DutyHistory.*;

/** Finish the planned interleaving before retrying a rejected transaction from its UPDATE. */
final class CockroachDuty {
    interface Update { int execute(Connection db, int doctor) throws SQLException; }
    interface Count { Event execute(Connection db, String name) throws SQLException; }
    interface Trace { void record(Event event) throws IOException; }

    private final Map<String, Object> summary;
    private final Update update;
    private final Count count;
    private final Trace trace;
    private final Path journal;
    private final Actor a, b;

    CockroachDuty(Connection a, Connection b, Map<String, Object> summary, Update update, Count count, Trace trace,
                  Path journal) {
        this.journal = journal;
        this.summary = summary;
        this.update = update;
        this.count = count;
        this.trace = trace;
        this.a = new Actor(a, 1, "a_");
        this.b = new Actor(b, 2, "b_");
    }

    Map<String, String> run(Input input) throws Exception {
        summary.put("max_attempts", MAX_ATTEMPTS);
        summary.put("schedule_complete", false);
        for (String name : input.steps()) {
            (name.startsWith("a_") ? a : b).step(name);
        }
        summary.put("schedule_complete", !ABORT.equals(a.outcome) && !ABORT.equals(b.outcome));
        for (var actor : List.of(a, b)) {
            while (ABORT.equals(actor.outcome)) {
                if (actor.attempt >= MAX_ATTEMPTS) {
                    summary.put("retry_exhausted", actor.id);
                    throw new SQLException("CockroachDB retry budget exhausted", "40001");
                }
                Thread.sleep(10L << (actor.attempt - 1));
                actor.attempt++;
                actor.outcome = null;
                actor.remaining = null;
                for (String op : List.of("update", "count", "end")) actor.step(actor.prefix + op);
            }
        }
        summary.put("attempts", Map.of("A", a.attempt, "B", b.attempt));
        return Map.of("A", a.outcome, "B", b.outcome);
    }

    private final class Actor {
        final Connection db;
        final int id;
        final String prefix;
        int attempt = 1;
        Integer remaining;
        String outcome;

        Actor(Connection db, int id, String prefix) {
            this.db = db;
            this.id = id;
            this.prefix = prefix;
        }

        void step(String name) throws Exception {
            if (outcome != null) return;
            try {
                execute(name);
            } catch (IOException | SQLException failure) {
                summary.put("failed_step", name);
                summary.put("failed_attempt", attempt);
                if (outcome != null) summary.put("failed_step_outcome", outcome);
                throw failure;
            }
        }

        // Separate from the observation stream. An unmatched intent never proves a commit.
        void journal(String phase) throws IOException {
            var entry = Map.of("doctor", id, "attempt", attempt, "phase", phase);
            var bytes = ByteBuffer.wrap((JSON.writeValueAsString(entry) + "\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            try (var file = FileChannel.open(journal, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                while (bytes.hasRemaining()) file.write(bytes);
                file.force(true);
            }
        }

        void execute(String name) throws SQLException, IOException {
            Event e;
            boolean committing = name.endsWith("_end") && remaining != null && remaining > 0;
            try {
                if (name.endsWith("_update")) {
                    e = Event.update(name, id, update.execute(db, id));
                } else if (name.endsWith("_count")) {
                    e = count.execute(db, name);
                    remaining = e.count;
                } else {
                    if (committing) {
                        journal("intent");
                        db.commit();
                    } else db.rollback();
                    outcome = committing ? COMMIT : ROLLBACK;
                    if (committing) journal(COMMIT);
                    e = Event.end(name, outcome, null);
                }
            } catch (SQLException failure) {
                String state = failure.getSQLState();
                if (!"40001".equals(state) || (name.endsWith("_end") && !committing)) {
                    if (committing || "40003".equals(state)) summary.put("outcome_unknown", id);
                    throw failure;
                }
                outcome = ABORT;
                try {
                    db.rollback();
                } catch (SQLException cleanup) {
                    summary.put("rollback_sql_state", cleanup.getSQLState());
                    failure.addSuppressed(cleanup);
                    throw failure;
                }
                if (committing) journal(ABORT);
                e = Event.end(name, ABORT, state);
            }
            e.attempt = attempt;
            trace.record(e);
        }
    }
}
