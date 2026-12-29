package checker.PolySI.verifier;

import monosat.Graph;
import monosat.Lit;
import monosat.Logic;
import monosat.Solver;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Function;

/** Partition permitted A-then-B paths through one middle transaction. */
final class Composition {
    private Composition() {}

    // Bound temporary storage per source. Sources can share a block even
    // when their reachability differs outside this window of destinations.
    private static final int WIDTH = 16;

    static <T> void blocks(Iterable<T> sources, List<T> targets, BiPredicate<T, T> permitted,
                           BiConsumer<List<T>, List<T>> emit) {
        for (int start = 0; start < targets.size(); start += WIDTH) {
            int width = Math.min(WIDTH, targets.size() - start);
            var groups = new LinkedHashMap<Integer, List<T>>();
            for (T source : sources) {
                int mask = 0;
                for (int bit = 0; bit < width; bit++) {
                    if (permitted.test(source, targets.get(start + bit))) mask |= 1 << bit;
                }
                if (mask != 0) groups.computeIfAbsent(mask, ignored -> new ArrayList<>()).add(source);
            }
            for (var group : groups.entrySet()) {
                var selected = new ArrayList<T>(Integer.bitCount(group.getKey()));
                for (int bits = group.getKey(); bits != 0; bits &= bits - 1) {
                    selected.add(targets.get(start + Integer.numberOfTrailingZeros(bits)));
                }
                emit.accept(group.getValue(), selected);
            }
        }
    }

    // For each permitted pair the old graph had one edge per (a AND b).
    // The same reachability is (OR incoming literals) AND (OR outgoing literals).
    // Never share a bridge between blocks: that would create extra paths.
    static <T> void addBlock(Solver solver, Graph graph, Map<T, Integer> nodes,
                              List<T> left, List<T> right,
                              Function<T, Collection<Lit>> incoming, Function<T, Collection<Lit>> outgoing) {
        if (left.size() == 1 || right.size() == 1) {
            for (T from : left) {
                var a = any(solver, incoming.apply(from));
                for (T to : right) {
                    var both = Logic.and(a, any(solver, outgoing.apply(to)));
                    solver.setDecisionLiteral(both, false);
                    solver.assertEqual(both, graph.addEdge(nodes.get(from), nodes.get(to)));
                }
            }
            return;
        }
        int bridge = graph.addNode();
        for (T from : left) solver.assertEqual(any(solver, incoming.apply(from)), graph.addEdge(nodes.get(from), bridge));
        for (T to : right) solver.assertEqual(any(solver, outgoing.apply(to)), graph.addEdge(bridge, nodes.get(to)));
    }

    private static Lit any(Solver solver, Collection<Lit> alternatives) {
        return alternatives.size() == 1 ? alternatives.iterator().next() : solver.or(alternatives);
    }
}
