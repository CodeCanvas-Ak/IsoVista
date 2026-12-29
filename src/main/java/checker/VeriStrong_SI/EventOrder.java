package checker.VeriStrong_SI;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.PriorityQueue;

/** Strict event precedences, explicit 2-clauses, and implicit per-key segment ordering. */
final class EventOrder {
    private static final int MAX_DEPTH = 64;
    private static final int MAX_PASSES = 512;
    private static final int MAX_OVERLAP_CHECKS_PER_SEGMENT = 32;
    private static final int MAX_UNFORCED_READ_CHECKS_PER_KEY = 4096;

    private static final class Edge {
        final int from, to;

        Edge(int from, int to) {
            this.from = from;
            this.to = to;
        }
    }

    private static final class Choice {
        final Edge a, b;

        Choice(Edge a, Edge b) {
            this.a = a;
            this.b = b;
        }
    }

    static final class Segment {
        final int beginFirst, commitFirst, commitLast, readEnd;

        Segment(int beginFirst, int commitFirst, int commitLast, int readEnd) {
            this.beginFirst = beginFirst;
            this.commitFirst = commitFirst;
            this.commitLast = commitLast;
            this.readEnd = readEnd;
        }
    }

    private static final class Split {
        final Edge a1, a2, b1, b2;
        final boolean hasReader;

        Split(Edge a1, Edge a2, Edge b1, Edge b2, boolean hasReader) {
            this.a1 = a1;
            this.a2 = a2;
            this.b1 = b1;
            this.b2 = b2;
            this.hasReader = hasReader;
        }
    }

    private final List<Edge> required = new ArrayList<>();
    private final List<Choice> choices = new ArrayList<>();
    private final List<Segment[]> keySegments = new ArrayList<>();
    private final List<List<Integer>> outgoing = new ArrayList<>();
    private final BitSet[] reachable;
    private final int[] rank;
    private final int[] priority;
    private final int[] commitOf;
    private final int[] beginOf;
    private final boolean[] isWriter;
    private int remaining = MAX_PASSES;

    EventOrder(int events) {
        reachable = new BitSet[events];
        rank = new int[events];
        priority = new int[events];
        commitOf = new int[events];
        beginOf = new int[events];
        isWriter = new boolean[events];
        Arrays.fill(commitOf, -1);
        Arrays.fill(beginOf, -1);
        for (int i = 0; i < events; i++) {
            outgoing.add(new ArrayList<>());
        }
    }

    void setPriority(int event, int value) {
        priority[event] = value;
    }

    void pair(int beginEvent, int commitEvent, boolean writes) {
        commitOf[beginEvent] = commitEvent;
        beginOf[commitEvent] = beginEvent;
        isWriter[beginEvent] = writes;
    }

    void before(int from, int to) {
        required.add(new Edge(from, to));
    }

    void either(int a, int b, int c, int d) {
        choices.add(new Choice(new Edge(a, b), new Edge(c, d)));
    }

    void addKeySegments(List<Segment> segments) {
        if (segments.size() >= 2) {
            keySegments.add(segments.toArray(new Segment[0]));
        }
    }

    Optional<Boolean> feasible() {
        for (int i = 0; i < rank.length; i++) reachable[i] = new BitSet(rank.length);
        return search(0);
    }

    // A cycle in required edges rules out every schedule. A failed candidate
    // alone proves nothing, so leave it to the caller's fallback.
    Optional<Boolean> checkCandidate() {
        if (!topologicalOrder(false)) return Optional.of(false);
        for (var choice : choices) {
            if (rank[choice.a.from] >= rank[choice.a.to]
                    && rank[choice.b.from] >= rank[choice.b.to]) return Optional.empty();
        }
        for (var segments : keySegments) {
            Arrays.sort(segments, Comparator.comparingInt(s -> rank[s.beginFirst]));
            // Disjoint adjacent intervals order all later starts and commits.
            // The next first commit is thus the tightest tail-reader bound.
            for (int i = 1; i < segments.length; i++) {
                var prev = segments[i - 1];
                var next = segments[i];
                if (rank[prev.commitLast] >= rank[next.beginFirst]
                        || (prev.readEnd >= 0 && rank[prev.readEnd] >= rank[next.commitFirst])) {
                    return Optional.empty();
                }
            }
        }
        return Optional.of(true);
    }

    private Optional<Boolean> search(int depth) {
        // All branches share the pass budget. Each pass rebuilds the closure
        // from required edges, so only that list needs rollback on backtracking.
        while (remaining-- > 0) {
            if (!topologicalOrder(true)) return Optional.of(false);
            int mark = required.size();
            var addedThisPass = new HashSet<Long>();
            Split split = null;

            for (var choice : choices) {
                Edge a = choice.a, b = choice.b;
                if (rank[a.from] < rank[a.to] || rank[b.from] < rank[b.to]) continue;
                // This candidate schedule violates the clause. A reverse path
                // rules out an alternative in every extension of the current DAG.
                if (blocks(a.from, a.to)) {
                    if (blocks(b.from, b.to)) return Optional.of(false);
                    addForced(b.from, b.to, addedThisPass);
                } else if (blocks(b.from, b.to)) {
                    addForced(a.from, a.to, addedThisPass);
                } else if (split == null) {
                    split = new Split(a, null, b, null, false);
                }
            }

            for (var segments : keySegments) {
                var result = checkKey(segments, addedThisPass, split);
                if (result == KeyCheck.UNSAT) return Optional.of(false);
                if (result.split != null) split = result.split;
            }

            if (required.size() != mark) continue;
            if (split == null) return Optional.of(true);
            if (depth >= MAX_DEPTH) return Optional.empty();
            addOption(split.a1, split.a2);
            var result = search(depth + 1);
            if (result.isEmpty() || result.get()) return result;
            required.subList(mark, required.size()).clear();
            addOption(split.b1, split.b2);
        }
        return Optional.empty();
    }

    private static final class KeyCheck {
        static final KeyCheck UNSAT = new KeyCheck(null);
        final Split split;

        KeyCheck(Split split) {
            this.split = split;
        }
    }

    private KeyCheck checkKey(Segment[] segments, HashSet<Long> addedThisPass, Split currentSplit) {
        Arrays.sort(segments, Comparator.comparingInt(s -> rank[s.beginFirst]));
        Split split = currentSplit;
        boolean hadOverlap = false;

        // Sweep 1: detect overlapping segment intervals in O(m log m).
        var active = new ArrayList<Segment>();
        Segment rightmost = null;
        for (var current : segments) {
            int startRank = rank[current.beginFirst];
            if (rightmost == null || rank[rightmost.commitLast] < startRank) {
                active.clear();
                active.add(current);
                rightmost = current;
                continue;
            }
            hadOverlap = true;
            // Prune segments that already ended before current begins.
            int write = 0;
            int checked = 0;
            for (int i = 0; i < active.size(); i++) {
                var earlier = active.get(i);
                if (rank[earlier.commitLast] < startRank) continue;
                active.set(write++, earlier);
                if (checked < MAX_OVERLAP_CHECKS_PER_SEGMENT) {
                    checked++;
                    var outcome = evaluatePair(earlier, current, addedThisPass, split);
                    if (outcome == PairOutcome.UNSAT) return KeyCheck.UNSAT;
                    if (outcome.split != null) split = outcome.split;
                }
            }
            active.subList(write, active.size()).clear();
            active.add(current);
            if (rank[current.commitLast] > rank[rightmost.commitLast]) rightmost = current;
        }

        // Sweep 2: detect tail-read visibility violations against later segments.
        int unforcedChecks = 0;
        if (!hadOverlap) {
            for (int i = 0; i < segments.length; i++) {
                var source = segments[i];
                if (source.readEnd < 0) continue;
                int readRank = rank[source.readEnd];
                for (int j = i + 1; j < segments.length; j++) {
                    var later = segments[j];
                    if (rank[later.commitFirst] >= readRank) break;
                    var outcome = evaluatePair(source, later, addedThisPass, split);
                    if (outcome == PairOutcome.UNSAT) return KeyCheck.UNSAT;
                    if (outcome.split != null) split = outcome.split;
                    if (!outcome.forced && split != null && ++unforcedChecks >= MAX_UNFORCED_READ_CHECKS_PER_KEY) {
                        break;
                    }
                }
            }
        } else if (addedThisPass.isEmpty()) {
            // Even when segments overlap, harvest forced read-visibility edges before branching.
            var byFirstCommit = segments.clone();
            Arrays.sort(byFirstCommit, Comparator.comparingInt(s -> rank[s.commitFirst]));
            for (var source : segments) {
                if (source.readEnd < 0) continue;
                int readRank = rank[source.readEnd];
                int sourceEndRank = rank[source.commitLast];
                for (var other : byFirstCommit) {
                    if (rank[other.commitFirst] >= readRank) break;
                    if (other == source || rank[other.commitLast] < sourceEndRank) continue;
                    var outcome = evaluatePair(source, other, addedThisPass, split);
                    if (outcome == PairOutcome.UNSAT) return KeyCheck.UNSAT;
                    if (outcome.split != null) split = outcome.split;
                    if (!outcome.forced && split != null && ++unforcedChecks >= MAX_UNFORCED_READ_CHECKS_PER_KEY) {
                        break;
                    }
                }
            }
        }
        return new KeyCheck(split);
    }

    private static final class PairOutcome {
        static final PairOutcome UNSAT = new PairOutcome(false, null);
        static final PairOutcome FORCED = new PairOutcome(true, null);
        final boolean forced;
        final Split split;

        PairOutcome(boolean forced, Split split) {
            this.forced = forced;
            this.split = split;
        }
    }

    // For two segments on the same key, either a precedes b (so a.commitLast < b.beginFirst
    // and a.readEnd < b.commitFirst) or b precedes a symmetrically.
    private PairOutcome evaluatePair(Segment a, Segment b, HashSet<Long> addedThisPass, Split currentSplit) {
        boolean aBeforeBBlocked = blocks(a.commitLast, b.beginFirst)
                || (a.readEnd >= 0 && blocks(a.readEnd, b.commitFirst));
        boolean bBeforeABlocked = blocks(b.commitLast, a.beginFirst)
                || (b.readEnd >= 0 && blocks(b.readEnd, a.commitFirst));
        if (aBeforeBBlocked && bBeforeABlocked) return PairOutcome.UNSAT;
        if (aBeforeBBlocked) {
            addForced(b.commitLast, a.beginFirst, addedThisPass);
            if (b.readEnd >= 0) addForced(b.readEnd, a.commitFirst, addedThisPass);
            return PairOutcome.FORCED;
        }
        if (bBeforeABlocked) {
            addForced(a.commitLast, b.beginFirst, addedThisPass);
            if (a.readEnd >= 0) addForced(a.readEnd, b.commitFirst, addedThisPass);
            return PairOutcome.FORCED;
        }
        boolean hasReader = a.readEnd >= 0 || b.readEnd >= 0;
        if (currentSplit == null || (hasReader && !currentSplit.hasReader)) {
            var split = new Split(
                    new Edge(a.commitLast, b.beginFirst),
                    a.readEnd >= 0 ? new Edge(a.readEnd, b.commitFirst) : null,
                    new Edge(b.commitLast, a.beginFirst),
                    b.readEnd >= 0 ? new Edge(b.readEnd, a.commitFirst) : null,
                    hasReader);
            return new PairOutcome(false, split);
        }
        return new PairOutcome(false, null);
    }

    private boolean blocks(int from, int to) {
        return from == to || reachable[to].get(from);
    }

    private void addForced(int from, int to, HashSet<Long> addedThisPass) {
        if (reachable[from].get(to)) return;
        long key = (((long) from) << 32) | (to & 0xffffffffL);
        if (addedThisPass.add(key)) {
            required.add(new Edge(from, to));
        }
    }

    private void addOption(Edge first, Edge second) {
        required.add(first);
        if (second != null) required.add(second);
    }

    private boolean topologicalOrder(boolean computeClosure) {
        int n = rank.length;
        int[] incoming = new int[n], order = new int[n];
        for (var list : outgoing) list.clear();
        for (Edge edge : required) {
            outgoing.get(edge.from).add(edge.to);
            incoming[edge.to]++;
        }
        Comparator<Integer> byPriority = (a, b) -> {
            int cmp = Integer.compare(priority[a], priority[b]);
            return cmp != 0 ? cmp : Integer.compare(a, b);
        };
        // Defer opening a transaction whose commit still waits on other events
        // so unrelated transactions execute as non-overlapping atomic intervals.
        // Schedule pure sinks (transactions with no dependents) last so their
        // writes never needlessly overwrite versions needed by active readers.
        var ready = new PriorityQueue<Integer>(byPriority);
        var deferred = new PriorityQueue<Integer>(byPriority);
        var sinks = new PriorityQueue<Integer>(byPriority);
        boolean[] inDeferred = new boolean[n];
        for (int i = 0; i < n; i++) {
            if (incoming[i] != 0) continue;
            int commit = commitOf[i];
            if (commit >= 0 && incoming[commit] > 1) {
                deferred.add(i);
                inDeferred[i] = true;
            } else if (commit >= 0 && isWriter[i] && outgoing.get(i).size() == 1 && outgoing.get(commit).isEmpty()) {
                sinks.add(i);
            } else {
                ready.add(i);
            }
        }
        for (int i = 0; i < n; i++) {
            Integer picked = ready.poll();
            while (picked == null && !deferred.isEmpty()) {
                int candidate = deferred.remove();
                if (inDeferred[candidate]) {
                    inDeferred[candidate] = false;
                    picked = candidate;
                }
            }
            if (picked == null) picked = sinks.poll();
            if (picked == null) return false;
            int node = picked;
            order[i] = node;
            rank[node] = i;
            for (int next : outgoing.get(node)) {
                int rem = --incoming[next];
                if (rem == 0) {
                    int commit = commitOf[next];
                    boolean sink = commit >= 0 && isWriter[next] && outgoing.get(next).size() == 1 && outgoing.get(commit).isEmpty();
                    if (commit >= 0 && incoming[commit] > 1) {
                        deferred.add(next);
                        inDeferred[next] = true;
                    } else if (sink) {
                        sinks.add(next);
                    } else {
                        ready.add(next);
                    }
                } else if (rem == 1) {
                    int begin = beginOf[next];
                    if (begin >= 0 && inDeferred[begin]) {
                        inDeferred[begin] = false;
                        if (isWriter[begin] && outgoing.get(begin).size() == 1 && outgoing.get(next).isEmpty()) {
                            sinks.add(begin);
                        } else {
                            ready.add(begin);
                        }
                    }
                }
            }
        }
        if (!computeClosure) return true;
        for (int i = n - 1; i >= 0; i--) {
            int node = order[i];
            reachable[node].clear();
            for (int next : outgoing.get(node)) {
                reachable[node].set(next);
                reachable[node].or(reachable[next]);
            }
        }
        return true;
    }
}
