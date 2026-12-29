package checker.VeriStrong_SI;

import history.History;
import history.Operation;
import history.Transaction;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Snapshot confirmation for internally consistent register histories. */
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
        private int size = 1;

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
        var txns = new ArrayList<Transaction<K, V>>(history.getTransactions().size());
        for (var session : history.getSessions().values()) txns.addAll(session.getTransactions());
        return checkGroups(txns);
    }

    // Keep sessions contiguous and ordered, also when regrouping a projection.
    private static <K, V> boolean checkGroups(List<Transaction<K, V>> txns) {
        var owner = new HashMap<K, Group>();
        var sessions = new HashMap<Long, Group>();
        for (var txn : txns) {
            var group = sessions.computeIfAbsent(txn.getSession().getId(), ignored -> new Group());
            for (var op : txn.getOps()) {
                var previous = owner.putIfAbsent(op.getKey(), group);
                if (previous != null) group.join(previous);
            }
        }
        var groups = new HashMap<Group, List<Transaction<K, V>>>();
        for (var txn : txns) {
            var root = sessions.get(txn.getSession().getId()).root();
            groups.computeIfAbsent(root, ignored -> new ArrayList<>()).add(txn);
        }
        for (var group : groups.values()) {
            if (group.size() <= MAX_TRANSACTIONS) {
                if (!feasible(group)) return true;
                continue;
            }
            var result = SnapshotEvents.feasible(group);
            if (result.isPresent()) {
                if (!result.get()) return true;
                continue;
            }
            if (revisitsVersion(group)) return true;
            // Retry only after a strict reduction. Removing observers can split
            // a group. Further reductions drop unobserved blind writes, then
            // unobserved writers that read only single-writer keys, and finally
            // any remaining unobserved writers. Every step preserves feasibility.
            boolean reduced = group.removeIf(txn -> txn.getOps().stream()
                    .noneMatch(op -> op.getType() == Operation.Type.WRITE));
            if (!reduced) reduced = dropUnobservedBlindWrites(group);
            if (!reduced) reduced = dropUnobservedWriters(group, true);
            if (!reduced) reduced = dropUnobservedWriters(group, false);
            if (reduced && checkGroups(group)) return true;
        }
        return false;
    }

    // Monotone snapshots and unique versions forbid seeing A, then B, then A
    // on one key in one session. Check before projecting away any observers.
    private static <K, V> boolean revisitsVersion(List<Transaction<K, V>> group) {
        var latest = new HashMap<K, V>();
        var seen = new HashSet<Map.Entry<K, V>>();
        long session = group.get(0).getSession().getId();
        for (var txn : group) {
            if (session != txn.getSession().getId()) {
                session = txn.getSession().getId();
                latest = new HashMap<>();
                seen = new HashSet<>();
            }
            for (var op : txn.getOps()) {
                var previous = latest.put(op.getKey(), op.getValue());
                if (!Objects.equals(previous, op.getValue()) && !seen.add(Map.entry(op.getKey(), op.getValue()))) {
                    return true;
                }
            }
        }
        return false;
    }

    // A legal execution stays legal after removing write-only transactions
    // whose versions no retained transaction reads. Keep the entire source
    // transaction even if only one of its writes was observed.
    private static <K, V> boolean dropUnobservedBlindWrites(List<Transaction<K, V>> writers) {
        var observed = new HashSet<Map.Entry<K, V>>();
        for (var txn : writers) {
            for (var op : txn.getOps()) {
                if (op.getType() == Operation.Type.READ) {
                    observed.add(Map.entry(op.getKey(), op.getValue()));
                }
            }
        }
        return writers.removeIf(txn -> txn.getOps().stream().allMatch(op ->
                op.getType() == Operation.Type.WRITE && !observed.contains(Map.entry(op.getKey(), op.getValue()))));
    }

    // Deleting any transaction whose writes are never read by another
    // transaction preserves session order, write disjointness and every
    // remaining transaction's snapshot visibility.
    private static <K, V> boolean dropUnobservedWriters(List<Transaction<K, V>> txns, boolean uncontestedReadsOnly) {
        var origins = new HashMap<Map.Entry<K, V>, Long>();
        var keyWriters = new HashMap<K, HashSet<Long>>();
        for (var txn : txns) {
            for (var op : txn.getOps()) {
                if (op.getType() == Operation.Type.WRITE) {
                    origins.put(Map.entry(op.getKey(), op.getValue()), txn.getId());
                    keyWriters.computeIfAbsent(op.getKey(), ignored -> new HashSet<>()).add(txn.getId());
                }
            }
        }
        var externallyObserved = new HashSet<Long>();
        for (var txn : txns) {
            for (var op : txn.getOps()) {
                if (op.getType() != Operation.Type.READ) continue;
                Long source = origins.get(Map.entry(op.getKey(), op.getValue()));
                if (source != null && !source.equals(txn.getId())) {
                    externallyObserved.add(source);
                }
            }
        }
        return txns.removeIf(txn -> {
            if (externallyObserved.contains(txn.getId())) return false;
            if (!uncontestedReadsOnly) return true;
            for (var op : txn.getOps()) {
                if (op.getType() == Operation.Type.READ && keyWriters.get(op.getKey()).size() > 1) {
                    return false;
                }
            }
            return true;
        });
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
