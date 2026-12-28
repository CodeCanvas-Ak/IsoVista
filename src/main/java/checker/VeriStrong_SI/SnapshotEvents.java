package checker.VeriStrong_SI;

import history.Operation;
import history.Transaction;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Check an internally consistent register group without enumerating commit permutations. */
final class SnapshotEvents {
    // Bound the reachability matrix and the expansion of hot-key pairs separately.
    private static final int MAX_TRANSACTIONS = 2048;
    private static final int MAX_TERMS = 32768;

    private SnapshotEvents() {}

    static <K, V> Optional<Boolean> feasible(List<Transaction<K, V>> group) {
        int n = group.size();
        if (n > MAX_TRANSACTIONS) return limited(n, "transaction count");
        var sources = new HashMap<Map.Entry<K, V>, Integer>();
        var writers = new HashMap<K, List<Integer>>();
        int terms = 2 * n; // begin before commit, plus at most one session predecessor
        for (int i = 0; i < n; i++) {
            var txn = group.get(i);
            if (txn.getOps().size() > MAX_TERMS - terms) return limited(n, "operations");
            terms += txn.getOps().size();
            for (var op : txn.getOps()) {
                if (op.getType() != Operation.Type.WRITE) continue;
                sources.put(Map.entry(op.getKey(), op.getValue()), i);
                var ids = writers.computeIfAbsent(op.getKey(), key -> new ArrayList<>());
                if (!ids.isEmpty() && ids.get(ids.size() - 1) == i) continue;
                terms += ids.size();
                if (terms > MAX_TERMS) return limited(n, "writer pairs");
                ids.add(i);
            }
        }
        for (var txn : group) {
            for (var op : txn.getOps()) {
                if (op.getType() == Operation.Type.READ) {
                    terms += writers.get(op.getKey()).size();
                    if (terms > MAX_TERMS) return limited(n, "read/write pairs");
                }
            }
        }

        var order = new EventOrder(2 * n);
        var previous = new HashMap<Long, Integer>();
        for (int i = 0; i < n; i++) {
            order.before(begin(i), commit(i));
            var prev = previous.put(group.get(i).getSession().getId(), commit(i));
            if (prev != null) order.before(prev, begin(i));
        }
        // Two committed writers of the same key cannot overlap under SI.
        for (var ids : writers.values()) {
            for (int a = 0; a < ids.size(); a++) {
                int i = ids.get(a);
                for (int b = 0; b < a; b++) {
                    int j = ids.get(b);
                    order.either(commit(i), begin(j), commit(j), begin(i));
                }
            }
        }
        for (int i = 0; i < n; i++) {
            for (var op : group.get(i).getOps()) {
                if (op.getType() != Operation.Type.READ) continue;
                int source = sources.get(Map.entry(op.getKey(), op.getValue()));
                if (source == i) continue; // own reads checked by internal consistency
                order.before(commit(source), begin(i));
                // The source must still be the latest committed version at begin(i).
                // An overwrite after begin(i) need not wait for this reader to commit.
                for (int other : writers.get(op.getKey())) {
                    if (other == i || other == source) continue;
                    order.either(commit(other), commit(source), begin(i), commit(other));
                }
            }
        }
        var result = order.feasible();
        return result.isPresent() ? result : limited(n, "search budget");
    }

    private static int begin(int i) {
        return 2 * i;
    }

    private static int commit(int i) {
        return 2 * i + 1;
    }

    private static Optional<Boolean> limited(int n, String reason) {
        System.err.printf("SMT_SI: incomplete event check for %d transactions (%s), trying projection%n", n, reason);
        return Optional.empty();
    }
}
