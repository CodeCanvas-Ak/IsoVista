package checker.VeriStrong_SI;

import history.Operation;
import history.Transaction;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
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
            if (!key.partition(group)) return Optional.of(false);
            int prior = 0;
            for (var chain : key.chains.values()) {
                terms += prior * chain.size() + chain.size() - 1;
                prior += chain.size();
            }
            if (terms > MAX_TERMS) return limited(n, "segment pairs");
        }
        for (var txn : group) {
            for (var op : txn.getOps()) {
                if (op.getType() != Operation.Type.READ) continue;
                var key = keys.get(op.getKey());
                int source = sources.get(Map.entry(op.getKey(), op.getValue()));
                if (key.next.containsKey(source)) terms++;
                else terms += 1 + key.tails.size() - key.tails.get(source).size();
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
            var prior = new ArrayList<Segment>();
            for (var chain : key.chains.values()) {
                Segment previousSegment = null;
                for (var current : chain) {
                    // Session order fixes the order of segment heads, hence
                    // also of their tails, even if a tail is in another session.
                    if (previousSegment != null) order.before(commit(previousSegment.last), begin(current.first));
                    for (var other : prior) {
                        order.either(commit(current.last), begin(other.first), commit(other.last), begin(current.first));
                    }
                    previousSegment = current;
                }
                prior.addAll(chain);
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
                // Other sessions may insert a segment between consecutive
                // heads. The next head alone bounds the read only in its chain.
                var own = key.tails.get(source);
                var following = key.following.get(source);
                if (following != null) order.before(begin(i), commit(following));
                for (var chain : key.chains.values()) {
                    if (chain == own) continue;
                    for (var other : chain) {
                        order.either(commit(other.last), commit(source), begin(i), commit(other.first));
                    }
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
        final Map<Long, List<Segment>> chains = new LinkedHashMap<>();
        final Map<Integer, List<Segment>> tails = new HashMap<>();
        final Map<Integer, Integer> following = new HashMap<>();

        // A committed read-modify-write must immediately follow its source
        // on this key. Repeated reads are fine, forks and joins are impossible.
        boolean link(int source, int writer) {
            var prior = next.putIfAbsent(source, writer);
            return prior == null ? followers.add(writer) : prior == writer;
        }

        boolean partition(List<? extends Transaction<?, ?>> group) {
            int visited = 0;
            for (int first : writers) {
                if (followers.contains(first)) continue;
                int last = first;
                visited++;
                while (next.containsKey(last)) {
                    last = next.get(last);
                    visited++;
                }
                long session = group.get(first).getSession().getId();
                var chain = chains.computeIfAbsent(session, ignored -> new ArrayList<>());
                if (!chain.isEmpty()) following.put(chain.get(chain.size() - 1).last, first);
                chain.add(new Segment(first, last));
                tails.put(last, chain);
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
