package collector;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import history.History;
import history.Operation;
import lombok.Value;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Cross-session gates for a single collection. Operation numbers start at 1. Zero denotes commit. */
final class Schedule {
    @Value
    private static class Event {
        long txn;
        int op;
    }

    private static class Rule {
        public long before_txn;
        public int before_op;
        public long after_txn;
        public Integer after_op;
    }

    private final Map<Event, Event> waits = new HashMap<>();
    private final Set<Event> signals = new HashSet<>();
    private final Set<Event> received = new HashSet<>();
    private final Set<Long> participants = new HashSet<>();
    private boolean cancelled;

    Schedule(byte[] input, History<Long, Long> history) throws IOException {
        Rule[] rules = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
                .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).readValue(input, Rule[].class);
        if (rules == null || rules.length == 0) throw new IOException("Empty schedule");
        for (var rule : rules) {
            if (rule == null || rule.after_op == null) throw new IOException("Missing schedule rule");
            var before = history.getTransaction(rule.before_txn);
            var after = history.getTransaction(rule.after_txn);
            if (before == null || after == null || before.getSession() == after.getSession()
                    || rule.before_op < 1 || rule.before_op > before.getOps().size()
                    || rule.after_op < 0 || rule.after_op > after.getOps().size()
                    || (rule.after_op != 0 && after.getOps().get(rule.after_op - 1).getType() != Operation.Type.READ)) {
                throw new IOException("Expected a cross-session read or commit signal");
            }
            var target = new Event(rule.before_txn, rule.before_op);
            var source = new Event(rule.after_txn, rule.after_op);
            if (waits.put(target, source) != null) throw new IOException("Duplicate wait point");
            signals.add(source);
            participants.add(rule.before_txn);
            participants.add(rule.after_txn);
        }
        // Simulate only the order of the referenced operations, without issuing SQL.
        var remaining = new HashMap<Long, java.util.Queue<Event>>();
        for (var session : history.getSessions().values()) {
            var queue = new java.util.ArrayDeque<Event>();
            for (var txn : session.getTransactions()) {
                for (int i = 1; i <= txn.getOps().size(); i++) {
                    var event = new Event(txn.getId(), i);
                    if (signals.contains(event) || waits.containsKey(event)) queue.add(event);
                }
                var commit = new Event(txn.getId(), 0);
                if (signals.contains(commit)) queue.add(commit);
            }
            if (!queue.isEmpty()) remaining.put(session.getId(), queue);
        }
        var seen = new HashSet<Event>();
        while (!remaining.isEmpty()) {
            int count = seen.size();
            for (var queue : remaining.values()) {
                while (!queue.isEmpty() && (!waits.containsKey(queue.peek()) || seen.contains(waits.get(queue.peek())))) {
                    seen.add(queue.remove());
                }
            }
            if (count == seen.size()) throw new IOException("Cyclic schedule");
            remaining.values().removeIf(java.util.Queue::isEmpty);
        }
    }

    boolean waitsAt(long txn, int op) {
        return waits.containsKey(new Event(txn, op));
    }

    synchronized void await(long txn, int op) throws InterruptedException {
        Event signal = waits.get(new Event(txn, op));
        if (signal == null) return;
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!cancelled && !received.contains(signal)) {
            long remaining = end - System.nanoTime();
            if (remaining <= 0) {
                cancel();
                throw new IllegalStateException("Schedule timed out");
            }
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
        if (cancelled) throw new IllegalStateException("Schedule cancelled");
    }

    synchronized void signal(long txn, int op) {
        var event = new Event(txn, op);
        if (signals.contains(event)) {
            received.add(event);
            notifyAll();
        }
    }

    synchronized void abort(long txn) {
        if (participants.contains(txn)) cancel();
    }

    synchronized void cancel() {
        cancelled = true;
        notifyAll();
    }

    synchronized boolean complete() {
        return !cancelled && received.containsAll(signals);
    }
}
