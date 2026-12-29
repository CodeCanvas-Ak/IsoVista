package checker.PolySI.verifier;

import checker.PolySI.graph.KnownGraph;
import checker.PolySI.graph.MatrixGraph;
import history.History;
import monosat.Graph;
import util.Profiler;

import java.util.Collection;

/** Check all dependencies together by merging the known and conditional WW and RW edges. */
@SuppressWarnings("UnstableApiUsage")
final class SERSolver<K, V> extends PolySolver<K, V> {
    SERSolver(History<K, V> history,
              KnownGraph<K, V> precedenceGraph,
              Collection<SIConstraint<K, V>> constraints) {
        var profiler = Profiler.getInstance();

        profiler.startTick("SI_SOLVER_GEN");
        profiler.startTick("SI_SOLVER_GEN_GRAPH_A_B");
        var graphA = createKnownGraph(history,
                precedenceGraph.getKnownGraphA());
        var graphB = createKnownGraph(history,
                precedenceGraph.getKnownGraphB());
        var graph = Utils.mergeGraph(graphA, graphB);
        profiler.endTick("SI_SOLVER_GEN_GRAPH_A_B");

        profiler.startTick("SI_SOLVER_GEN_REACHABILITY");
        // The reachability information is used to delete unneeded edges from
        // the generated graph
        var mat = new MatrixGraph<>(graph.asGraph());
        var orderInSession = Utils.getOrderInSession(history);
        mat = Utils.reduceEdges(mat, orderInSession);
        var reachability = mat.reachability();
        profiler.endTick("SI_SOLVER_GEN_REACHABILITY");

        profiler.startTick("SI_SOLVER_GEN_GRAPH_A_UNION_C");
        // Known edges and unknown edges are collected separately
        var knownEdges = Utils.getKnownEdges(graph, mat);
        addConstraints(constraints, graph, graph);
        var unknownEdges = Utils.getUnknownEdges(graph, reachability);
        profiler.endTick("SI_SOLVER_GEN_GRAPH_A_UNION_C");

        profiler.startTick("SI_SOLVER_GEN_MONO_GRAPH");
        var monoGraph = new Graph(solver);
        addGraphEdges(monoGraph, history, knownEdges, unknownEdges);
        solver.assertTrue(monoGraph.acyclic());

        profiler.endTick("SI_SOLVER_GEN_MONO_GRAPH");
        profiler.endTick("SI_SOLVER_GEN");
    }
}
