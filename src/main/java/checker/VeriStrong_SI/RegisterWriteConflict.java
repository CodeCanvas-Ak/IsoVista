package checker.VeriStrong_SI;

import history.History;
import history.Operation;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Necessary SI condition for committed register histories after internal consistency checks. */
final class RegisterWriteConflict {
    private RegisterWriteConflict() {}

    static <K, V> boolean exists(History<K, V> history) {
        var origins = new HashMap<Map.Entry<K, V>, Long>();
        var writes = new HashMap<Long, Set<K>>();
        for (var txn : history.getTransactions().values()) {
            for (var op : txn.getOps()) {
                if (op.getType() == Operation.Type.WRITE) {
                    origins.put(Map.entry(op.getKey(), op.getValue()), txn.getId());
                    writes.computeIfAbsent(txn.getId(), ignored -> new HashSet<>()).add(op.getKey());
                }
            }
        }

        // Group external reads by the transaction that produced the observed version.
        // Transaction 0 has no special ordering semantics for imported histories.
        var groups = new HashMap<Long, Map<Long, Set<K>>>();
        for (var txn : history.getTransactions().values()) {
            if (!writes.containsKey(txn.getId())) continue;
            for (var op : txn.getOps()) {
                if (op.getType() != Operation.Type.READ) continue;
                long source = origins.get(Map.entry(op.getKey(), op.getValue()));
                if (source != txn.getId()) {
                    groups.computeIfAbsent(source, ignored -> new HashMap<>())
                            .computeIfAbsent(txn.getId(), ignored -> new HashSet<>()).add(op.getKey());
                }
            }
        }

        // A and B both see S. If A finished before B started, B could not
        // read S's version of a key A wrote. The reverse rules out B before A.
        // They must overlap, which SI forbids only if they also share a write.
        for (var reads : groups.values()) {
            if (reads.size() < 2) continue;
            var readers = new HashMap<K, Set<Long>>();
            reads.forEach((id, keys) -> keys.forEach(key ->
                    readers.computeIfAbsent(key, ignored -> new HashSet<>()).add(id)));
            for (long a : reads.keySet()) {
                var written = writes.get(a);
                for (K key : written) {
                    for (long b : readers.getOrDefault(key, Collections.emptySet())) {
                        if (a < b && !Collections.disjoint(reads.get(a), writes.get(b))
                                && !Collections.disjoint(written, writes.get(b))) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }
}
