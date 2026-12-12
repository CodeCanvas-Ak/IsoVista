package collector;

import generator.smallbank.SmallBankPlan;
import history.History;
import history.Operation;
import history.Transaction;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

import static java.lang.Math.addExact;
import static java.lang.Math.subtractExact;

/** Balance evidence is kept separate from the version history consumed by checkers. */
final class SmallBankLedger {
    static final class InsufficientSavings extends SQLException {}

    private final SmallBankPlan plan;
    private final Map<Long, Attempt> commits = new ConcurrentHashMap<>();

    SmallBankLedger(SmallBankPlan plan) { this.plan = plan; }

    Attempt start(Transaction<Long, Long> txn) { return new Attempt(txn.getId()); }

    final class Attempt {
        private final long id;
        private final List<Long> reads = new ArrayList<>();
        private final List<Long> writes = new ArrayList<>();
        private long delta;
        private Long balance;
        private long penalty;

        Attempt(long id) { this.id = id; }

        void read(long cents) { reads.add(cents); }

        long write(int index) throws InsufficientSavings {
            if (writes.isEmpty()) {
                long first = reads.get(0);
                switch (plan.kind(id)) {
                    case DEPOSIT_CHECKING:
                    case TRANSACT_SAVINGS:
                        delta = plan.amount(id);
                        long next = addExact(first, delta);
                        if (next < 0 && plan.kind(id) == SmallBankPlan.Kind.TRANSACT_SAVINGS) {
                            throw new InsufficientSavings();
                        }
                        writes.add(next);
                        break;
                    case AMALGAMATE:
                        writes.add(0L);
                        writes.add(0L);
                        writes.add(addExact(reads.get(2), addExact(first, reads.get(1))));
                        break;
                    case WRITE_CHECK:
                        long amount = plan.amount(id);
                        penalty = addExact(first, reads.get(1)) < amount ? 100 : 0;
                        delta = subtractExact(-amount, penalty);
                        writes.add(addExact(reads.get(1), delta));
                        break;
                    default: throw new IllegalStateException("Unexpected SmallBank write");
                }
            }
            return writes.get(index - reads.size());
        }

        void beforeCommit() {
            if (plan.kind(id) == SmallBankPlan.Kind.BALANCE) balance = addExact(reads.get(0), reads.get(1));
        }

        void committed() { commits.put(id, this); }
    }

    void reconcile(Connection connection, String table, History<Long, Long> history, Capture capture)
            throws SQLException {
        long expected = Math.multiplyExact(plan.keys(), plan.initialCents());
        var versions = new HashMap<List<Long>, Long>();
        var overwritten = new HashSet<List<Long>>();
        var results = new TreeMap<Long, Object>();
        for (long key = 1; key <= plan.keys(); key++) versions.put(List.of(key, 0L), plan.initialCents());
        for (var txn : history.getTransactions().values()) {
            long id = txn.getId();
            var attempt = commits.get(id);
            if (txn.isSuccess() != (attempt != null)) throw new IllegalStateException("Unconfirmed bank transaction");
            if (attempt == null) continue;
            expected = addExact(expected, attempt.delta);
            var entry = new LinkedHashMap<String, Object>();
            entry.put("type", plan.kind(id));
            entry.put("delta_cents", attempt.delta);
            entry.put("penalty_cents", attempt.penalty);
            if (attempt.balance != null) entry.put("balance_cents", attempt.balance);
            results.put(id, entry);
            int index = 0;
            var previous = new HashMap<Long, Long>();
            for (var op : txn.getOps()) {
                if (op.getType() == Operation.Type.READ) {
                    previous.put(op.getKey(), op.getValue());
                } else {
                    // FOR UPDATE gives each key a single successor, even when cents did not change.
                    if (!overwritten.add(List.of(op.getKey(), previous.get(op.getKey())))) {
                        throw new IllegalStateException("SmallBank version overwritten twice");
                    }
                    versions.put(List.of(op.getKey(), id), attempt.writes.get(index++));
                }
            }
        }
        for (var txn : history.getTransactions().values()) {
            if (!txn.isSuccess()) continue;
            int index = 0;
            for (var op : txn.getOps()) {
                if (op.getType() == Operation.Type.READ && !commits.get(txn.getId()).reads.get(index++)
                        .equals(versions.get(List.of(op.getKey(), op.getValue())))) {
                    throw new IllegalStateException("Balance disagrees with source version");
                }
            }
        }
        var accounts = new TreeMap<Long, Object>();
        long total = 0;
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery("SELECT var, val, cents FROM " + table)) {
            while (rows.next()) {
                long key = rows.getLong(1), version = rows.getLong(2), cents = rows.getLong(3);
                var source = List.of(key, version);
                if (overwritten.contains(source) || !Long.valueOf(cents).equals(versions.get(source))
                        || (key % 2 == 1 && cents < 0)) {
                    throw new IllegalStateException("Invalid final SmallBank row");
                }
                accounts.put(key, Map.of("version", version, "cents", cents));
                total = addExact(total, cents);
            }
        }
        if (accounts.size() != plan.keys() || total != expected) throw new IllegalStateException("SmallBank totals differ");
        capture.bankReport(Map.of("initial_cents_per_key", plan.initialCents(), "committed", results,
                "expected_total_cents", expected, "actual_total_cents", total, "final_rows", accounts));
    }
}
