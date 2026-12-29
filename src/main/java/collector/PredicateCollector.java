package collector;

import generator.PredicatePlan;
import history.PredicateHistory;

import java.io.BufferedWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

/** A reads twice around one or two committed changes. */
public abstract class PredicateCollector<P extends PredicatePlan, E> extends ScheduledCollector<P, E> {
    protected PredicateCollector(PredicateHistory<E> history, String format) {
        super(history, format);
    }

    protected void auditFinal(Connection setup, P plan) throws SQLException {}

    @Override
    protected final void auditFinal(Connection setup, P plan, BufferedWriter trace) throws SQLException {
        auditFinal(setup, plan);
    }

    protected abstract E read(Connection reader, P plan, String name) throws SQLException;
    protected abstract E write(Connection writer, P plan) throws SQLException;
    protected E secondWrite(Connection writer, P plan) throws SQLException {
        throw new UnsupportedOperationException("No second writer for this plan");
    }
    protected abstract E commit(String name);

    @Override
    protected Map<String, String> schedule(List<Connection> sessions, P plan, BufferedWriter trace)
            throws Exception {
        var a = sessions.get(0);
        var b = sessions.get(1);
        var c = sessions.size() == 3 ? sessions.get(2) : null;
        record(trace, read(a, plan, "a_read_1"));
        record(trace, write(b, plan));
        if (c != null) record(trace, secondWrite(c, plan));
        b.commit();
        record(trace, commit("b_commit"));
        if (c != null) {
            c.commit();
            record(trace, commit("c_commit"));
        }
        record(trace, read(a, plan, "a_read_2"));
        a.commit();
        record(trace, commit("a_commit"));
        return c == null ? Map.of("A", "committed", "B", "committed")
                : Map.of("A", "committed", "B", "committed", "C", "committed");
    }
}
