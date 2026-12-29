package checker.PolySI.verifier;

import checker.PolySI.graph.KnownGraph;
import checker.PolySI.graph.MatrixGraph;
import history.History;
import monosat.Graph;
import org.apache.commons.lang3.tuple.Pair;
import util.Profiler;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/** Check A union (A composed with B), factoring composition paths through auxiliary nodes. */
@SuppressWarnings("UnstableApiUsage")
final class SISolver<K, V> extends PolySolver<K, V> {
    SISolver(History<K, V> history,
              KnownGraph<K, V> precedenceGraph,
              Collection<SIConstraint<K, V>> constraints) {
        var profiler = Profiler.getInstance();

        profiler.startTick("SI_SOLVER_GEN");
        profiler.startTick("SI_SOLVER_GEN_GRAPH_A_B");
        var graphA = createKnownGraph(history,
                precedenceGraph.getKnownGraphA());
        var graphB = createKnownGraph(history,
                precedenceGraph.getKnownGraphB());
        profiler.endTick("SI_SOLVER_GEN_GRAPH_A_B");

        profiler.startTick("SI_SOLVER_GEN_REACHABILITY");
        // The reachability information is used to delete unneeded edges from
        // the generated graph
        var matA = new MatrixGraph<>(graphA.asGraph());
        var orderInSession = Utils.getOrderInSession(history);
        var matAC = Utils.reduceEdges(
                matA.union(
                        matA.composition(new MatrixGraph<>(graphB.asGraph(), matA.getNodeMap()))),
                orderInSession);
        var reachability = matAC.reachability();
        profiler.endTick("SI_SOLVER_GEN_REACHABILITY");

        profiler.startTick("SI_SOLVER_GEN_GRAPH_A_UNION_C");
        // Known edges and unknown edges are collected separately
        var knownEdges = Utils.getKnownEdges(graphA, graphB, matAC);
        addConstraints(constraints, graphA, graphB);
        var unknownEdges = Utils.getUnknownEdges(graphA, reachability);
        profiler.endTick("SI_SOLVER_GEN_GRAPH_A_UNION_C");

        List.of(Pair.of('A', graphA), Pair.of('B', graphB)).forEach(p -> {
            var g = p.getRight();
            var edgesSize = g.edges().stream()
                    .map(e -> g.edgeValue(e).get().size()).reduce(Integer::sum)
                    .orElse(0);
            System.err.printf("Graph %s edges count: %d\n", p.getLeft(),
                    edgesSize);
        });

        profiler.startTick("SI_SOLVER_GEN_MONO_GRAPH");
        var monoGraph = new Graph(solver);
        var nodeMap = addGraphEdges(monoGraph, history, knownEdges, unknownEdges);
        for (var middle : graphA.nodes()) {
            var targets = new ArrayList<>(graphB.successors(middle));
            if (targets.isEmpty()) continue;
            targets.sort(Comparator.comparingInt(reachability.getNodeMap()::get));
            Composition.blocks(graphA.predecessors(middle), targets,
                    (p, s) -> p == s || !reachability.hasEdgeConnecting(p, s),
                    (left, right) -> Composition.addBlock(solver, monoGraph, nodeMap, left, right,
                            p -> graphA.edgeValue(p, middle).orElseThrow(),
                            s -> graphB.edgeValue(middle, s).orElseThrow()));
        }
        System.err.printf("Graph A union C edges count: %d\n", monoGraph.getEdgeVars().size());
        solver.assertTrue(monoGraph.acyclic());

        profiler.endTick("SI_SOLVER_GEN_MONO_GRAPH");
        profiler.endTick("SI_SOLVER_GEN");
    }
}
