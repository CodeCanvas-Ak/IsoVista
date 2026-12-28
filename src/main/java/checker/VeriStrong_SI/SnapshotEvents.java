package checker.VeriStrong_SI;

import history.Operation;
import history.Transaction;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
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
        var keys = new HashMap<K, KeyOrder>();
        int terms = 2 * n; // begin before commit, plus at most one session predecessor
        for (int i = 0; i < n; i++) {
            var txn = group.get(i);
            if (txn.getOps().size() > MAX_TERMS - terms) return limited(n, "operations");
            terms += txn.getOps().size();
            for (var op : txn.getOps()) {
                if (op.getType() != Operation.Type.WRITE) continue;
                sources.put(Map.entry(op.getKey(), op.getValue()), i);
                keys.computeIfAbsent(op.getKey(), key -> new KeyOrder()).writers.add(i);
            }
        }
        for (int i = 0; i < n; i++) {
            for (var op : group.get(i).getOps()) {
                if (op.getType() != Operation.Type.READ) continue;
                var key = keys.get(op.getKey());
                if (!key.writers.contains(i)) continue;
                int source = sources.get(Map.entry(op.getKey(), op.getValue()));
                if (source != i && !key.link(source, i)) return Optional.of(false);
            }
        }
        for (var key : keys.values()) {
            if (!key.partition()) return Optional.of(false);
            int count = key.segments.size();
            terms += count * (count - 1) / 2;
            if (terms > MAX_TERMS) return limited(n, "segment pairs");
        }
        for (var txn : group) {
            for (var op : txn.getOps()) {
                if (op.getType() != Operation.Type.READ) continue;
                var key = keys.get(op.getKey());
                int source = sources.get(Map.entry(op.getKey(), op.getValue()));
                terms += key.next.containsKey(source) ? 1 : key.segments.size();
                if (terms > MAX_TERMS) return limited(n, "read/segment pairs");
            }
        }

        var order = new EventOrder(2 * n);
        var previous = new HashMap<Long, Integer>();
        for (int i = 0; i < n; i++) {
            order.before(begin(i), commit(i));
            var prev = previous.put(group.get(i).getSession().getId(), commit(i));
            if (prev != null) order.before(prev, begin(i));
        }
        // No writer of the key can fit between two adjacent updates.
        // Different segments must therefore be ordered as whole units.
        for (var key : keys.values()) {
            for (int a = 0; a < key.segments.size(); a++) {
                var left = key.segments.get(a);
                for (int b = 0; b < a; b++) {
                    var right = key.segments.get(b);
                    order.either(commit(left.last), begin(right.first), commit(right.last), begin(left.first));
                }
            }
        }
        for (int i = 0; i < n; i++) {
            for (var op : group.get(i).getOps()) {
                if (op.getType() != Operation.Type.READ) continue;
                int source = sources.get(Map.entry(op.getKey(), op.getValue()));
                if (source == i) continue; // own reads checked by internal consistency
                order.before(commit(source), begin(i));
                var key = keys.get(op.getKey());
                var next = key.next.get(source);
                if (next != null) {
                    if (next != i) order.before(begin(i), commit(next));
                    continue;
                }
                // At a segment tail, every other segment must either precede
                // the source or make its first commit after this snapshot.
                for (var other : key.segments) {
                    if (other.last == source) continue;
                    order.either(commit(other.last), commit(source), begin(i), commit(other.first));
                }
            }
        }
        var result = order.feasible();
        return result.isPresent() ? result : limited(n, "search budget");
    }

    private static final class Segment {
        final int first, last;

        Segment(int first, int last) {
            this.first = first;
            this.last = last;
        }
    }

    private static final class KeyOrder {
        final LinkedHashSet<Integer> writers = new LinkedHashSet<>();
        final Map<Integer, Integer> next = new HashMap<>();
        final HashSet<Integer> followers = new HashSet<>();
        final List<Segment> segments = new ArrayList<>();

        // A committed read-modify-write must immediately follow its source
        // on this key. Repeated reads are fine, forks and joins are impossible.
        boolean link(int source, int writer) {
            var prior = next.putIfAbsent(source, writer);
            return prior == null ? followers.add(writer) : prior == writer;
        }

        boolean partition() {
            int visited = 0;
            for (int first : writers) {
                if (followers.contains(first)) continue;
                int last = first;
                visited++;
                while (next.containsKey(last)) {
                    last = next.get(last);
                    visited++;
                }
                segments.add(new Segment(first, last));
            }
            // Every vertex has at most one predecessor and successor. Only
            // directed cycles are unreachable from a head.
            return visited == writers.size();
        }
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
