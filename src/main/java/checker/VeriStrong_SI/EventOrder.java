package checker.VeriStrong_SI;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Optional;
import java.util.PriorityQueue;

/** Strict event precedences and disjunctions of two such precedences. */
final class EventOrder {
    private static final int MAX_DEPTH = 64;
    private static final int MAX_PASSES = 256;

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

    private final List<Edge> required = new ArrayList<>();
    private final List<Choice> choices = new ArrayList<>();
    private final List<List<Integer>> outgoing = new ArrayList<>();
    private final BitSet[] reachable;
    private final int[] rank;
    private int remaining = MAX_PASSES;

    EventOrder(int events) {
        reachable = new BitSet[events];
        rank = new int[events];
        for (int i = 0; i < events; i++) {
            outgoing.add(new ArrayList<>());
            reachable[i] = new BitSet(events);
        }
    }

    void before(int from, int to) {
        required.add(new Edge(from, to));
    }

    void either(int a, int b, int c, int d) {
        choices.add(new Choice(new Edge(a, b), new Edge(c, d)));
    }

    Optional<Boolean> feasible() {
        return search(0);
    }

    private Optional<Boolean> search(int depth) {
        // All branches share the pass budget. Each pass rebuilds the closure
        // from required edges, so only that list needs rollback on backtracking.
        while (remaining-- > 0) {
            if (!topologicalOrder()) return Optional.of(false);
            int mark = required.size();
            Choice split = null;
            for (var choice : choices) {
                Edge a = choice.a, b = choice.b;
                if (rank[a.from] < rank[a.to] || rank[b.from] < rank[b.to]) continue;
                // This candidate schedule violates the clause. A reverse path
                // rules out an alternative in every extension of the current DAG.
                if (reachable[a.to].get(a.from)) {
                    if (reachable[b.to].get(b.from)) return Optional.of(false);
                    required.add(b);
                } else if (reachable[b.to].get(b.from)) {
                    required.add(a);
                } else if (split == null) {
                    split = choice;
                }
            }
            if (required.size() != mark) continue;
            if (split == null) return Optional.of(true);
            if (depth >= MAX_DEPTH) return Optional.empty();
            required.add(split.a);
            var result = search(depth + 1);
            if (result.isEmpty() || result.get()) return result;
            required.subList(mark, required.size()).clear();
            required.add(split.b);
        }
        return Optional.empty();
    }

    private boolean topologicalOrder() {
        int n = rank.length;
        int[] incoming = new int[n], order = new int[n];
        for (var list : outgoing) list.clear();
        for (Edge edge : required) {
            outgoing.get(edge.from).add(edge.to);
            incoming[edge.to]++;
        }
        var ready = new PriorityQueue<Integer>();
        for (int i = 0; i < n; i++) {
            if (incoming[i] == 0) ready.add(i);
        }
        for (int i = 0; i < n; i++) {
            if (ready.isEmpty()) return false;
            int node = ready.remove();
            order[i] = node;
            rank[node] = i;
            for (int next : outgoing.get(node)) {
                if (--incoming[next] == 0) ready.add(next);
            }
        }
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
