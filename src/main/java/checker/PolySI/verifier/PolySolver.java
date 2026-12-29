package checker.PolySI.verifier;

import checker.PolySI.graph.Edge;
import checker.PolySI.graph.EdgeType;
import com.google.common.graph.EndpointPair;
import com.google.common.graph.MutableValueGraph;
import com.google.common.graph.ValueGraph;
import history.History;
import history.Transaction;
import monosat.Graph;
import monosat.Lit;
import monosat.Logic;
import monosat.Solver;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.commons.lang3.tuple.Triple;
import util.Profiler;

import java.util.*;
import java.util.function.Consumer;

@SuppressWarnings("UnstableApiUsage")
abstract class PolySolver<K, V> {
    final Solver solver = new Solver();

    // The literals of the known graph
    private final Map<Lit, Pair<EndpointPair<Transaction<K, V>>, Collection<Edge<K>>>> knownLiterals = new HashMap<>();

    private final Map<EndpointPair<Transaction<K, V>>, Lit> knownLiteralsReverse = new HashMap<>();

    // The literals asserting that exactly one set of edges exists in the graph
    // for each constraint
    private final Map<Lit, SIConstraint<K, V>> constraintLiterals = new HashMap<>();

    boolean solve() {
        var profiler = Profiler.getInstance();
        var lits = Utils.orderedAssumptions(knownLiterals.keySet(), constraintLiterals.keySet());

        profiler.startTick("SI_SOLVER_SOLVE");
        var result = solver.solve(lits);
        profiler.endTick("SI_SOLVER_SOLVE");

        return result;
    }

    Pair<Collection<Pair<EndpointPair<Transaction<K, V>>, Collection<Edge<K>>>>, Collection<SIConstraint<K, V>>> getConflicts() {
        var edges = new ArrayList<Pair<EndpointPair<Transaction<K, V>>, Collection<Edge<K>>>>();
        var constraints = new ArrayList<SIConstraint<K, V>>();

        solver.getConflictClause().stream().map(Logic::not).forEach(lit -> {
            if (knownLiterals.containsKey(lit)) {
                edges.add(knownLiterals.get(lit));
            } else {
                constraints.add(constraintLiterals.get(lit));
            }
        });
        return Pair.of(edges, constraints);
    }

    final Map<Transaction<K, V>, Integer> addGraphEdges(
            Graph graph, History<K, V> history,
            List<Triple<Transaction<K, V>, Transaction<K, V>, Lit>> knownEdges,
            List<Triple<Transaction<K, V>, Transaction<K, V>, Lit>> unknownEdges) {
        var nodes = new HashMap<Transaction<K, V>, Integer>();
        history.getTransactions().values().forEach(txn -> nodes.put(txn, graph.addNode()));
        Consumer<Triple<Transaction<K, V>, Transaction<K, V>, Lit>> addEdge =
                edge -> solver.assertEqual(edge.getRight(),
                        graph.addEdge(nodes.get(edge.getLeft()), nodes.get(edge.getMiddle())));
        knownEdges.forEach(addEdge);
        unknownEdges.forEach(addEdge);
        return nodes;
    }

    final MutableValueGraph<Transaction<K, V>, Collection<Lit>> createKnownGraph(
            History<K, V> history,
            ValueGraph<Transaction<K, V>, Collection<Edge<K>>> knownGraph) {
        var g = Utils.createEmptyGraph(history);
        for (var e : knownGraph.edges()) {
            if (knownLiteralsReverse.containsKey(e)) {
                var lit = knownLiteralsReverse.get(e);
                Utils.addEdge(g, e.source(), e.target(), lit);
                knownLiterals.get(lit).getRight().addAll(knownGraph.edgeValue(e).get());
                continue;
            }
            var lit = new Lit(solver);
            knownLiterals.put(lit, Pair.of(e, knownGraph.edgeValue(e).get()));
            knownLiteralsReverse.put(e, lit);
            Utils.addEdge(g, e.source(), e.target(), lit);
        }

        return g;
    }

    // SI keeps WW and RW edges separate. SER inserts both in the merged graph.
    final void addConstraints(
            Collection<SIConstraint<K, V>> constraints,
            MutableValueGraph<Transaction<K, V>, Collection<Lit>> ww,
            MutableValueGraph<Transaction<K, V>, Collection<Lit>> rw) {
        for (var constraint : constraints) {
            var first = encodeAlternative(constraint.getEdges1(), ww, rw);
            var second = encodeAlternative(constraint.getEdges2(), ww, rw);
            constraintLiterals.put(Logic.or(Logic.and(first.getLeft(), second.getRight()),
                    Logic.and(second.getLeft(), first.getRight())), constraint);
        }
    }

    // Return literals for all edges present and all edges absent, respectively.
    private Pair<Lit, Lit> encodeAlternative(
            Collection<SIEdge<K, V>> edges,
            MutableValueGraph<Transaction<K, V>, Collection<Lit>> ww,
            MutableValueGraph<Transaction<K, V>, Collection<Lit>> rw) {
        Lit all = Lit.True, none = Lit.True;
        for (var edge : edges) {
            var lit = new Lit(solver);
            var not = Logic.not(lit);
            all = Logic.and(all, lit);
            none = Logic.and(none, not);
            solver.setDecisionLiteral(lit, false);
            solver.setDecisionLiteral(not, false);
            solver.setDecisionLiteral(all, false);
            solver.setDecisionLiteral(none, false);
            Utils.addEdge(edge.getType() == EdgeType.WW ? ww : rw, edge.getFrom(), edge.getTo(), lit);
        }
        return Pair.of(all, none);
    }
}
