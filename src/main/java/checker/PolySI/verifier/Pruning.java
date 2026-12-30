package checker.PolySI.verifier;

import checker.PolySI.graph.Edge;
import checker.PolySI.graph.EdgeType;
import checker.PolySI.graph.KnownGraph;
import checker.PolySI.graph.MatrixGraph;
import history.History;
import history.Transaction;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.tuple.Pair;
import util.Profiler;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collection;

@Slf4j
public class Pruning {
    @Getter
    @Setter
    private static double stopThreshold = 0.01;

    static <KeyType, ValueType> boolean pruneConstraints(KnownGraph<KeyType, ValueType> knownGraph,
                                                         Collection<SIConstraint<KeyType, ValueType>> constraints, History<KeyType, ValueType> history) {

        var profiler = Profiler.getInstance();
        profiler.startTick("SI_PRUNE");

        int rounds = 1, solvedConstraints = 0, totalConstraints = constraints.size();
        boolean hasCycle = false;
        while (!hasCycle) {
            log.debug("Pruning round {}", rounds);
            var result = pruneConstraintsWithPostChecking(knownGraph, constraints, history);

            hasCycle = result.getRight();
            solvedConstraints += result.getLeft();

            if (result.getLeft() <= stopThreshold * totalConstraints
                    || totalConstraints - solvedConstraints <= stopThreshold * totalConstraints) {
                break;
            }
            rounds++;
        }

        profiler.endTick("SI_PRUNE");
        log.info("Pruned {} rounds, solved {} constraints; graphA edges: {}, graphB edges: {}", rounds,
                solvedConstraints, knownGraph.getKnownGraphA().edges().size(),
                knownGraph.getKnownGraphB().edges().size());
        return hasCycle;
    }

    private static <KeyType, ValueType> Pair<Integer, Boolean> pruneConstraintsWithPostChecking(
            KnownGraph<KeyType, ValueType> knownGraph, Collection<SIConstraint<KeyType, ValueType>> constraints,
            History<KeyType, ValueType> history) {
        var profiler = Profiler.getInstance();

        profiler.startTick("SI_PRUNE_POST_GRAPH_A_B");
        var graphA = new MatrixGraph<>(knownGraph.getKnownGraphA().asGraph());
        var graphB = new MatrixGraph<>(knownGraph.getKnownGraphB().asGraph(), graphA.getNodeMap());
        var orderInSession = Utils.getOrderInSession(history);
        profiler.endTick("SI_PRUNE_POST_GRAPH_A_B");

        profiler.startTick("SI_PRUNE_POST_GRAPH_C");
        var graphC = graphA.composition(graphB);
        profiler.endTick("SI_PRUNE_POST_GRAPH_C");

        if (graphC.hasLoops()) {
            return Pair.of(0, true);
        }

        profiler.startTick("SI_PRUNE_POST_REACHABILITY");
        var reachability = Utils.reduceEdges(graphA.union(graphC), orderInSession).reachability();
        log.debug("Reachability matrix sparsity: {}",
                1 - reachability.nonZeroElements() / Math.pow(reachability.nodes().size(), 2));
        profiler.endTick("SI_PRUNE_POST_REACHABILITY");

        var solvedConstraints = new ArrayList<SIConstraint<KeyType, ValueType>>();
        profiler.startTick("SI_PRUNE_POST_CHECK");
        var knownA = knownGraph.getKnownGraphA();
        BitSet[] predA = new BitSet[reachability.size()];
        for (int i = 0; i < predA.length; i++) predA[i] = new BitSet(predA.length);
        for (var u : knownA.nodes()) for (var v : knownA.successors(u)) predA[reachability.idOf(v)].set(reachability.idOf(u));
        for (var c : constraints) {
            if (checkConflict(c.getEdges1(), reachability, predA) != null) {
                addToKnownGraph(knownGraph, c.getEdges2(), reachability, predA);
                solvedConstraints.add(c);
                continue;
            }
            if (checkConflict(c.getEdges2(), reachability, predA) != null) {
                addToKnownGraph(knownGraph, c.getEdges1(), reachability, predA);
                solvedConstraints.add(c);
            }
        }
        profiler.endTick("SI_PRUNE_POST_CHECK");

        log.debug("Solved {} constraints in current round", solvedConstraints.size());
        // Remove individually rather than Collection.removeAll, which has poor performance here.
        solvedConstraints.forEach(constraints::remove);
        return Pair.of(solvedConstraints.size(), false);
    }

    private static <KeyType, ValueType> void addToKnownGraph(KnownGraph<KeyType, ValueType> knownGraph,
            Collection<SIEdge<KeyType, ValueType>> edges, MatrixGraph<Transaction<KeyType, ValueType>> reachability,
            BitSet[] predA) {
        for (var e : edges) {
            switch (e.getType()) {
            case WW:
                knownGraph.putEdge(e.getFrom(), e.getTo(), new Edge<KeyType>(EdgeType.WW, e.getKey()));
                predA[reachability.idOf(e.getTo())].set(reachability.idOf(e.getFrom()));
                break;
            case RW:
                knownGraph.putEdge(e.getFrom(), e.getTo(), new Edge<KeyType>(EdgeType.RW, e.getKey()));
                break;
            default:
                throw constraintEdgeError(e);
            }
        }
    }

    private static <KeyType, ValueType> SIEdge<KeyType, ValueType> checkConflict(
            Collection<SIEdge<KeyType, ValueType>> edges, MatrixGraph<Transaction<KeyType, ValueType>> reachability,
            BitSet[] predA) {
        for (var e : edges) {
            switch (e.getType()) {
            case WW:
                if (reachability.hasEdgeIds(reachability.idOf(e.getTo()), reachability.idOf(e.getFrom()))) return e;
                break;
            case RW:
                if (reachability.rowIntersects(reachability.idOf(e.getTo()), predA[reachability.idOf(e.getFrom())])) return e;
                break;
            default:
                throw constraintEdgeError(e);
            }
        }
        return null;
    }

    private static IllegalStateException constraintEdgeError(SIEdge<?, ?> edge) {
        return new IllegalStateException("Constraint edges must be WW or RW, got " + edge.getType());
    }
}
