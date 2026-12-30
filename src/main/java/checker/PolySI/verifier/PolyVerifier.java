package checker.PolySI.verifier;

import checker.PolySI.graph.Edge;
import checker.PolySI.graph.EdgeType;
import checker.PolySI.graph.KnownGraph;
import com.google.common.graph.EndpointPair;
import history.History;
import history.Operation;
import history.Transaction;
import lombok.Getter;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.tuple.Pair;
import util.AnomalyInterpreter;
import util.Profiler;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

@SuppressWarnings("UnstableApiUsage")
@Slf4j
abstract class PolyVerifier<K, V> {
    final History<K, V> history;
    final boolean elleHistory;
    private final String consistencyStage;

    @Getter
    private Pair<Collection<Pair<EndpointPair<Transaction<K, V>>, Collection<Edge<K>>>>, Collection<SIConstraint<K, V>>> conflicts;

    private Transaction<K, V> intConflict;

    @Getter
    private Map<String, Long> stageTime;

    PolyVerifier(History<K, V> history, boolean elleHistory, String consistencyStage) {
        this.history = history;
        this.elleHistory = elleHistory;
        this.consistencyStage = consistencyStage;
    }

    abstract PolySolver<K, V> encode(KnownGraph<K, V> graph, Collection<SIConstraint<K, V>> constraints);

    abstract String explainWithoutPruning();

    public boolean audit() {
        return audit(true);
    }

    public boolean audit(boolean prune) {
        var profiler = Profiler.getInstance();

        profiler.startTick("ONESHOT_CONS");
        profiler.startTick(consistencyStage);
        try {
            intConflict = Utils.verifyInternalConsistency(history);
        } catch (RuntimeException invalid) {
            profiler.endTick(consistencyStage);
            profiler.endTick("ONESHOT_CONS");
            throw invalid;
        }
        profiler.endTick(consistencyStage);
        if (intConflict != null) {
            profiler.endTick("ONESHOT_CONS");
            return false;
        }

        profiler.startTick("SI_GEN_PREC_GRAPH");
        var graph = new KnownGraph<>(history, elleHistory);
        profiler.endTick("SI_GEN_PREC_GRAPH");
        log.info("Known edges: {}", graph.getKnownGraphA().edges().size());

        profiler.startTick("SI_GEN_CONSTRAINTS");
        var constraints = generateConstraints(history, graph);
        profiler.endTick("SI_GEN_CONSTRAINTS");
        logConstraints("Before pruning", constraints);
        var constructionTime = profiler.endTick("ONESHOT_CONS");

        profiler.startTick("PRUNING");
        var hasLoop = prune && Pruning.pruneConstraints(graph, constraints, history);
        var pruningTime = profiler.endTick("PRUNING");
        if (hasLoop) {
            log.info("Cycle found in pruning");
        }
        logConstraints("After pruning", constraints);

        profiler.startTick("ONESHOT_ENCODING");
        var solver = encode(graph, constraints);
        var encodeTime = profiler.endTick("ONESHOT_ENCODING");

        profiler.startTick("ONESHOT_SOLVE");
        boolean accepted = solver.solve();
        var solveTime = profiler.endTick("ONESHOT_SOLVE");

        if (!accepted) {
            conflicts = solver.getConflicts();
        }
        this.stageTime = Map.of(
                "Construction", constructionTime,
                "Pruning", pruningTime,
                "Encoding", encodeTime,
                "Solving", solveTime
        );

        return accepted;
    }

    private static void logConstraints(String stage, Collection<? extends SIConstraint<?, ?>> constraints) {
        int edges = constraints.stream().mapToInt(c -> c.getEdges1().size() + c.getEdges2().size()).sum();
        log.info("{} constraints: count={}, edges={}", stage, constraints.size(), edges);
    }

    @SneakyThrows
    public void outputDotFile(String path) {
        if (intConflict != null) {
            var dotOutputStr = Utils.intConflictToDot(intConflict);
            Files.writeString(Path.of(path), dotOutputStr);
            return;
        }
        // Reuse this verifier's first-round UNSAT evidence before launching another full solve.
        String dotOutputStr = conflicts != null ? AnomalyInterpreter.interpretConflictsEvidence(conflicts) : "";
        if (dotOutputStr.isEmpty()) {
            dotOutputStr = explainWithoutPruning();
        }
        Files.writeString(Path.of(path), dotOutputStr);
    }

    // One constraint per unordered pair of writers, even if they share several keys.
    // Keep the original first-encounter order for constraint IDs and solver assumptions.
    private static <K, V> Collection<SIConstraint<K, V>> generateConstraints(
            History<K, V> history, KnownGraph<K, V> graph) {
        var writers = new HashMap<K, Set<Transaction<K, V>>>();
        for (var op : history.getOperations()) {
            if (op.getType() == Operation.Type.WRITE) {
                writers.computeIfAbsent(op.getKey(), key -> new HashSet<>()).add(op.getTransaction());
            }
        }

        var constraints = new HashSet<SIConstraint<K, V>>();
        var edges = new HashMap<Pair<Transaction<K, V>, Transaction<K, V>>, List<SIEdge<K, V>>>();
        writers.forEach((key, transactions) -> {
            var list = new ArrayList<>(transactions);
            for (int i = 0; i < list.size(); i++) {
                for (int j = i + 1; j < list.size(); j++) {
                    var a = list.get(i);
                    var c = list.get(j);
                    var forward = Pair.of(a, c);
                    var reverse = Pair.of(c, a);
                    if (!edges.containsKey(forward)) {
                        var ac = new ArrayList<SIEdge<K, V>>();
                        var ca = new ArrayList<SIEdge<K, V>>();
                        edges.put(forward, ac);
                        edges.put(reverse, ca);
                        constraints.add(new SIConstraint<>(ac, ca, a, c, constraints.size()));
                    }
                    edges.get(forward).add(new SIEdge<>(a, c, EdgeType.WW, key));
                    edges.get(reverse).add(new SIEdge<>(c, a, EdgeType.WW, key));
                }
            }
        });

        // If B read A's version, ordering A before another writer C also orders B before C.
        var readFrom = graph.getReadFrom();
        for (var a : history.getTransactions().values()) {
            for (var b : readFrom.successors(a)) {
                for (var edge : readFrom.edgeValue(a, b).orElseThrow()) {
                    for (var c : writers.get(edge.getKey())) {
                        if (a != c && b != c) {
                            edges.get(Pair.of(a, c)).add(new SIEdge<>(b, c, EdgeType.RW, edge.getKey()));
                        }
                    }
                }
            }
        }
        return constraints;
    }
}
