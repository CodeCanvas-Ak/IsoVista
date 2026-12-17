package collector;

import generator.PredicatePlan;
import history.PredicateHistory;

import java.io.BufferedWriter;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;

/** A reads twice around B's single committed change. */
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
    protected abstract E commit(String name);

    @Override
    protected final Map<String, String> schedule(Connection a, Connection b, P plan, BufferedWriter trace)
            throws Exception {
        record(trace, read(a, plan, "a_read_1"));
        record(trace, write(b, plan));
        b.commit();
        record(trace, commit("b_commit"));
        record(trace, read(a, plan, "a_read_2"));
        a.commit();
        record(trace, commit("a_commit"));
        return Map.of("A", "committed", "B", "committed");
    }
}
