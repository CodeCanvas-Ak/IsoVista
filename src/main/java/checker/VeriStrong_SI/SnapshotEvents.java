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

/** Check an internally consistent register group without expanding quadratic writer pairs. */
final class SnapshotEvents {
    // Bound transaction and auxiliary reader-barrier events for the reachability matrix.
    private static final int MAX_TRANSACTIONS = 2048;
    private static final int MAX_EVENTS = 8192;
    // Larger groups can still check one schedule without a reachability matrix.
    private static final int MAX_CANDIDATE_TRANSACTIONS = 16384;
    private static final int MAX_CANDIDATE_EVENTS = 65536;

    private static final int PRIORITY_BARRIER = 0;
    private static final int PRIORITY_COMMIT = 1;
    private static final int PRIORITY_SEGMENT_CONTINUE = 2;
    private static final int PRIORITY_READ_ONLY = 3;
    private static final int PRIORITY_READ_WRITE = 4;
    private static final int PRIORITY_WRITE_ONLY = 5;

    private SnapshotEvents() {}

    static <K, V> Optional<Boolean> feasible(List<Transaction<K, V>> group) {
        return feasible(group, true);
    }

    static <K, V> Optional<Boolean> feasible(List<Transaction<K, V>> group, boolean allowSearch) {
        int n = group.size();
        if (n > MAX_CANDIDATE_TRANSACTIONS) return limited(n, "transaction count");
        var sources = new HashMap<Map.Entry<K, V>, Integer>();
        var keys = new LinkedHashMap<K, KeyOrder>();
        boolean[] hasRead = new boolean[n];
        boolean[] hasWrite = new boolean[n];

        for (int i = 0; i < n; i++) {
            for (var op : group.get(i).getOps()) {
                if (op.getType() == Operation.Type.WRITE) {
                    hasWrite[i] = true;
                    sources.put(Map.entry(op.getKey(), op.getValue()), i);
                    keys.computeIfAbsent(op.getKey(), key -> new KeyOrder()).writers.add(i);
                } else {
                    hasRead[i] = true;
                }
            }
        }

        // Collect RMW links and external readers of every write version.
        for (int i = 0; i < n; i++) {
            for (var op : group.get(i).getOps()) {
                if (op.getType() != Operation.Type.READ) continue;
                var key = keys.get(op.getKey());
                int source = sources.get(Map.entry(op.getKey(), op.getValue()));
                if (source == i) continue; // own reads checked by internal consistency
                if (key.writers.contains(i) && !key.link(source, i)) return Optional.of(false);
                key.externalReaders.computeIfAbsent(source, ignored -> new LinkedHashSet<>()).add(i);
            }
        }

        boolean[] continuesSegment = new boolean[n];
        int totalEvents = 2 * n;
        for (var key : keys.values()) {
            if (!key.partition(group)) return Optional.of(false);
            for (int follower : key.followers) continuesSegment[follower] = true;
            for (var chain : key.chains.values()) {
                for (var segment : chain) {
                    var readers = key.externalReaders.get(segment.last);
                    if (readers != null && readers.size() >= 2) {
                        if (++totalEvents > MAX_CANDIDATE_EVENTS) return limited(n, "event count");
                    }
                }
            }
        }

        var order = new EventOrder(totalEvents);
        var previous = new HashMap<Long, Integer>();
        for (int i = 0; i < n; i++) {
            int b = begin(i), c = commit(i);
            order.pair(b, c, hasWrite[i]);
            order.setPriority(c, PRIORITY_COMMIT);
            if (continuesSegment[i]) {
                order.setPriority(b, PRIORITY_SEGMENT_CONTINUE);
            } else if (!hasWrite[i]) {
                order.setPriority(b, PRIORITY_READ_ONLY);
            } else if (hasRead[i]) {
                order.setPriority(b, PRIORITY_READ_WRITE);
            } else {
                order.setPriority(b, PRIORITY_WRITE_ONLY);
            }
            order.before(b, c);
            var prev = previous.put(group.get(i).getSession().getId(), c);
            if (prev != null) order.before(prev, b);
        }

        int nextBarrier = 2 * n;
        for (var key : keys.values()) {
            // Add read-from edges and non-tail read upper bounds.
            for (var entry : key.externalReaders.entrySet()) {
                int source = entry.getKey();
                var next = key.next.get(source);
                for (int reader : entry.getValue()) {
                    order.before(commit(source), begin(reader));
                    if (next != null && next != reader) {
                        order.before(begin(reader), commit(next));
                    }
                }
            }

            // Build compact per-key segments with compressed tail reader barriers.
            var keySegments = new ArrayList<EventOrder.Segment>();
            for (var chain : key.chains.values()) {
                EventOrder.Segment previousSegment = null;
                for (var segment : chain) {
                    int readEnd = -1;
                    var readers = key.externalReaders.get(segment.last);
                    if (readers != null && !readers.isEmpty()) {
                        if (readers.size() == 1) {
                            readEnd = begin(readers.iterator().next());
                        } else {
                            readEnd = nextBarrier++;
                            order.setPriority(readEnd, PRIORITY_BARRIER);
                            for (int reader : readers) order.before(begin(reader), readEnd);
                        }
                    }
                    var current = new EventOrder.Segment(
                            begin(segment.first), commit(segment.first), commit(segment.last), readEnd);
                    // Session order fixes the order of segment heads, hence also their
                    // tails and tail-reader upper bounds within the same chain.
                    if (previousSegment != null) {
                        order.before(previousSegment.commitLast, current.beginFirst);
                        if (previousSegment.readEnd >= 0) {
                            order.before(previousSegment.readEnd, current.commitFirst);
                        }
                    }
                    keySegments.add(current);
                    previousSegment = current;
                }
            }
            order.addKeySegments(keySegments);
        }

        if (!allowSearch) return order.checkCandidate();
        boolean large = n > MAX_TRANSACTIONS || totalEvents > MAX_EVENTS;
        var result = large ? order.checkCandidate() : order.feasible();
        return result.isPresent() ? result : limited(n, large ? "inconclusive candidate" : "search budget");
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
        final Map<Integer, LinkedHashSet<Integer>> externalReaders = new LinkedHashMap<>();
        final Map<Long, List<Segment>> chains = new LinkedHashMap<>();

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
                chain.add(new Segment(first, last));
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
