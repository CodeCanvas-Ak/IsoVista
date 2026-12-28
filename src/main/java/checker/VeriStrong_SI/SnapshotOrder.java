package checker.VeriStrong_SI;

import history.History;
import history.Operation;
import history.Transaction;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** Exact snapshot feasibility for small, internally consistent register histories. */
final class SnapshotOrder {
    // At most 8! commit orders per group, including after projection.
    static final int MAX_TRANSACTIONS = 8;

    private final int[] required;
    private final int[] conflicts;
    private final int[][] overwrites;
    private final int[] order;

    private SnapshotOrder(int size) {
        required = new int[size];
        conflicts = new int[size];
        overwrites = new int[size][size];
        order = new int[size];
    }

    // Sessions stay intact. If two sessions touch a common key their snapshots
    // cannot be checked independently, so join them before applying the bound.
    private static final class Group {
        private Group parent = this;
        private int size;

        Group root() {
            Group node = this;
            while (node != node.parent) {
                node.parent = node.parent.parent;
                node = node.parent;
            }
            return node;
        }

        void join(Group other) {
            Group a = root();
            Group b = other.root();
            if (a == b) return;
            if (a.size < b.size) {
                a.parent = b;
                b.size += a.size;
            } else {
                b.parent = a;
                a.size += b.size;
            }
        }
    }

    static <K, V> boolean hasInfeasibleGroup(History<K, V> history) {
        if (history.getTransactions().size() <= MAX_TRANSACTIONS) {
            return !feasible(history.getFlatTransactions());
        }
        var owner = new HashMap<K, Group>();
        var sessions = new HashMap<Long, Group>();
        for (var session : history.getSessions().values()) {
            var group = new Group();
            sessions.put(session.getId(), group);
            group.size = session.getTransactions().size();
            for (var txn : session.getTransactions()) {
                for (var op : txn.getOps()) {
                    var previous = owner.putIfAbsent(op.getKey(), group);
                    if (previous != null) group.join(previous);
                }
            }
        }
        var groups = new HashMap<Group, List<Transaction<K, V>>>();
        for (var session : history.getSessions().values()) {
            var root = sessions.get(session.getId()).root();
            var members = groups.computeIfAbsent(root, ignored -> new ArrayList<>());
            if (root.size <= MAX_TRANSACTIONS) {
                members.addAll(session.getTransactions());
            } else {
                // Deleting read-only observers preserves every legal execution
                // of the writers, including their relative session order. An
                // impossible projection is a rejection, a feasible one proves nothing.
                for (var txn : session.getTransactions()) {
                    if (txn.getOps().stream().anyMatch(op -> op.getType() == Operation.Type.WRITE)) {
                        members.add(txn);
                    }
                }
            }
        }
        for (var group : groups.values()) {
            if (group.size() > MAX_TRANSACTIONS) dropUnobservedBlindWrites(group);
            if (group.size() <= MAX_TRANSACTIONS && !feasible(group)) return true;
        }
        return false;
    }

    // A legal execution stays legal after removing write-only transactions
    // whose versions no retained transaction reads. Keep the entire source
    // transaction even if only one of its writes was observed.
    private static <K, V> void dropUnobservedBlindWrites(List<Transaction<K, V>> writers) {
        var observed = new HashSet<Map.Entry<K, V>>();
        int readers = 0;
        for (var txn : writers) {
            if (txn.getOps().stream().noneMatch(op -> op.getType() == Operation.Type.READ)) continue;
            if (++readers > MAX_TRANSACTIONS) return;
            for (var op : txn.getOps()) {
                if (op.getType() == Operation.Type.READ) {
                    observed.add(Map.entry(op.getKey(), op.getValue()));
                }
            }
        }
        writers.removeIf(txn -> txn.getOps().stream().allMatch(op ->
                op.getType() == Operation.Type.WRITE && !observed.contains(Map.entry(op.getKey(), op.getValue()))));
    }

    private static <K, V> boolean feasible(List<Transaction<K, V>> txns) {
        var model = new SnapshotOrder(txns.size());
        var sources = new HashMap<Map.Entry<K, V>, Integer>();
        var writers = new HashMap<K, Integer>();
        var previous = new HashMap<Long, Integer>();
        // Both input paths preserve order within each session, including sparse IDs.
        int index = 0;
        for (var txn : txns) {
            int bit = 1 << index;
            long session = txn.getSession().getId();
            model.required[index] = previous.getOrDefault(session, 0);
            previous.put(session, bit);
            for (var op : txn.getOps()) {
                if (op.getType() == Operation.Type.WRITE) {
                    sources.put(Map.entry(op.getKey(), op.getValue()), bit);
                    writers.merge(op.getKey(), bit, (a, b) -> a | b);
                }
            }
            index++;
        }
        index = 0;
        for (var txn : txns) {
            for (var op : txn.getOps()) {
                int mask = writers.get(op.getKey());
                if (op.getType() == Operation.Type.WRITE) {
                    model.conflicts[index] |= mask;
                } else {
                    int source = sources.get(Map.entry(op.getKey(), op.getValue()));
                    if (source == (1 << index)) continue; // own writes checked internally
                    model.required[index] |= source;
                    while (mask != 0) {
                        int writer = Integer.numberOfTrailingZeros(mask);
                        model.overwrites[index][writer] |= source;
                        mask &= mask - 1;
                    }
                }
            }
            index++;
        }
        return model.search(0, 0);
    }

    private boolean search(int depth, int committed) {
        if (depth == order.length) return true;
        for (int next = 0; next < order.length; next++) {
            int bit = 1 << next;
            if ((committed & bit) != 0 || (required[next] & ~committed) != 0) continue;
            if (!canStart(next, committed)) continue;
            order[depth] = next;
            if (search(depth + 1, committed | bit)) return true;
        }
        return false;
    }

    private boolean canStart(int next, int committed) {
        // The earliest snapshot must include the session predecessor, all external
        // sources and every earlier conflicting writer. Once a source is overwritten
        // in that prefix, no later snapshot can restore its unique version.
        int needed = required[next] | (conflicts[next] & committed);
        int seen = 0;
        for (int i = 0; needed != 0; i++) {
            int writer = order[i];
            if ((overwrites[next][writer] & seen) != 0) return false;
            seen |= 1 << writer;
            needed &= ~seen;
        }
        return true;
    }
}
