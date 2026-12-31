package checker.PolySI.verifier;


import util.TriFunction;
import checker.PolySI.graph.Edge;
import checker.PolySI.graph.EdgeType;
import checker.PolySI.util.Recursive;
import checker.PolySI.verifier.*;
import com.google.common.graph.EndpointPair;
import history.History;
import history.Transaction;
import org.apache.commons.lang3.tuple.Pair;

import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.stream.Collectors;

public class AnomalyInterpreter {
    private static final java.util.concurrent.atomic.AtomicLong SOLVE_PASSES = new java.util.concurrent.atomic.AtomicLong();

    /** Number of fresh SIVerifier/SERVerifier audit passes launched by explanation fallback (excludes reused evidence). */
    public static long getSolvePasses() {
        return SOLVE_PASSES.get();
    }

    public static void resetSolvePasses() {
        SOLVE_PASSES.set(0L);
    }

    private static <K, V> Comparator<Transaction<K, V>> txnComparator() {
        return Comparator.comparingLong((Transaction<K, V> t) -> t.getId())
                .thenComparingLong(t -> t.getSession() == null ? -1L : t.getSession().getId());
    }

    private static <K, V> Comparator<EndpointPair<Transaction<K, V>>> endpointComparator() {
        return (a, b) -> {
            int cmp = Long.compare(a.source().getId(), b.source().getId());
            if (cmp != 0) return cmp;
            cmp = Long.compare(a.target().getId(), b.target().getId());
            if (cmp != 0) return cmp;
            long sa = a.source().getSession() == null ? -1L : a.source().getSession().getId();
            long sb = b.source().getSession() == null ? -1L : b.source().getSession().getId();
            cmp = Long.compare(sa, sb);
            if (cmp != 0) return cmp;
            long ta = a.target().getSession() == null ? -1L : a.target().getSession().getId();
            long tb = b.target().getSession() == null ? -1L : b.target().getSession().getId();
            return Long.compare(ta, tb);
        };
    }

    private static <K> Comparator<Edge<K>> edgeComparator() {
        return (a, b) -> {
            int cmp = a.getType().name().compareTo(b.getType().name());
            if (cmp != 0) return cmp;
            return String.valueOf(a.getKey()).compareTo(String.valueOf(b.getKey()));
        };
    }

    private static <K, V> Comparator<SIEdge<K, V>> siEdgeComparator() {
        return (a, b) -> {
            int cmp = Long.compare(a.getFrom().getId(), b.getFrom().getId());
            if (cmp != 0) return cmp;
            cmp = Long.compare(a.getTo().getId(), b.getTo().getId());
            if (cmp != 0) return cmp;
            cmp = a.getType().name().compareTo(b.getType().name());
            if (cmp != 0) return cmp;
            cmp = String.valueOf(a.getKey()).compareTo(String.valueOf(b.getKey()));
            if (cmp != 0) return cmp;
            long sa = a.getFrom().getSession() == null ? -1L : a.getFrom().getSession().getId();
            long sb = b.getFrom().getSession() == null ? -1L : b.getFrom().getSession().getId();
            return Long.compare(sa, sb);
        };
    }

    private static <K, V> List<SIEdge<K, V>> sortedSIEdges(Collection<SIEdge<K, V>> edges) {
        List<SIEdge<K, V>> list = new ArrayList<>(edges);
        list.sort(siEdgeComparator());
        return list;
    }

    private static <K, V> int compareSIEdgeLists(List<SIEdge<K, V>> a, List<SIEdge<K, V>> b) {
        int cmp = Integer.compare(a.size(), b.size());
        if (cmp != 0) return cmp;
        Comparator<SIEdge<K, V>> ec = siEdgeComparator();
        for (int i = 0; i < a.size(); i++) {
            cmp = ec.compare(a.get(i), b.get(i));
            if (cmp != 0) return cmp;
        }
        return 0;
    }

    /**
     * Canonicalize solver conflict input before any graph traversal: sort known-edge groups by endpoints,
     * sort edge collections by (type, key), and materialize constraint alternatives in sorted lists so every
     * downstream collection iteration and tie-break is independent of JVM hash seeding or set iteration order.
     */
    static <K, V> Pair<Collection<Pair<EndpointPair<Transaction<K, V>>, Collection<Edge<K>>>>, Collection<SIConstraint<K, V>>> normalizeConflicts(
            Pair<Collection<Pair<EndpointPair<Transaction<K, V>>, Collection<Edge<K>>>>, Collection<SIConstraint<K, V>>> conflicts) {
        List<Pair<EndpointPair<Transaction<K, V>>, Collection<Edge<K>>>> left = new ArrayList<>();
        for (var entry : conflicts.getLeft()) {
            List<Edge<K>> sortedEdges = new ArrayList<>(entry.getRight());
            sortedEdges.sort(edgeComparator());
            left.add(Pair.of(entry.getLeft(), sortedEdges));
        }
        left.sort(Comparator.comparing(p -> p.getLeft(), endpointComparator()));

        List<SIConstraint<K, V>> right = new ArrayList<>();
        for (var c : conflicts.getRight()) {
            right.add(new SIConstraint<>(sortedSIEdges(c.getEdges1()), sortedSIEdges(c.getEdges2()),
                    c.getWriteTransaction1(), c.getWriteTransaction2(), c.getId()));
        }
        right.sort((a, b) -> {
            int cmp = Long.compare(a.getWriteTransaction1().getId(), b.getWriteTransaction1().getId());
            if (cmp != 0) return cmp;
            cmp = Long.compare(a.getWriteTransaction2().getId(), b.getWriteTransaction2().getId());
            if (cmp != 0) return cmp;
            cmp = Integer.compare(a.getId(), b.getId());
            if (cmp != 0) return cmp;
            return compareSIEdgeLists(sortedSIEdges(a.getEdges1()), sortedSIEdges(b.getEdges1()));
        });
        return Pair.of(left, right);
    }

    /** Find a real directed cycle on the final retained edge set using deterministic backtracking DFS. */
    private static <K, V> List<Pair<EndpointPair<Transaction<K, V>>, Collection<Edge<K>>>> findCycleInRemainingGraph(
            Map<EndpointPair<Transaction<K, V>>, Collection<Edge<K>>> edges) {
        Comparator<Transaction<K, V>> txnCmp = txnComparator();
        TreeMap<Transaction<K, V>, TreeMap<Transaction<K, V>, EndpointPair<Transaction<K, V>>>> adj = new TreeMap<>(txnCmp);
        for (var ep : edges.keySet()) {
            if (ep.source().equals(ep.target())) continue;
            adj.computeIfAbsent(ep.source(), k -> new TreeMap<>(txnCmp)).put(ep.target(), ep);
            adj.computeIfAbsent(ep.target(), k -> new TreeMap<>(txnCmp));
        }
        for (var start : new ArrayList<>(adj.keySet())) {
            List<Transaction<K, V>> path = new ArrayList<>();
            Set<Transaction<K, V>> onPath = new HashSet<>();
            List<EndpointPair<Transaction<K, V>>> cycleNodes = new ArrayList<>();
            if (dfsCycle(start, start, adj, path, onPath, cycleNodes)) {
                List<Pair<EndpointPair<Transaction<K, V>>, Collection<Edge<K>>>> result = new ArrayList<>();
                for (var ep : cycleNodes) {
                    if (edges.containsKey(ep)) {
                        result.add(Pair.of(ep, edges.get(ep)));
                    }
                }
                return result.isEmpty() ? null : result;
            }
        }
        return null;
    }

    private static <K, V> boolean dfsCycle(Transaction<K, V> current, Transaction<K, V> target,
            TreeMap<Transaction<K, V>, TreeMap<Transaction<K, V>, EndpointPair<Transaction<K, V>>>> adj,
            List<Transaction<K, V>> path, Set<Transaction<K, V>> onPath,
            List<EndpointPair<Transaction<K, V>>> cycleEdges) {
        path.add(current);
        onPath.add(current);
        Map<Transaction<K, V>, EndpointPair<Transaction<K, V>>> nextMap = adj.get(current);
        if (nextMap != null) {
            for (var nextEntry : nextMap.entrySet()) {
                var next = nextEntry.getKey();
                if (next.equals(target) && !current.equals(target)) {
                    cycleEdges.clear();
                    for (int i = 0; i + 1 < path.size(); i++) {
                        Transaction<K, V> u = path.get(i), v = path.get(i + 1);
                        var uRow = adj.get(u);
                        if (uRow != null && uRow.containsKey(v)) {
                            cycleEdges.add(uRow.get(v));
                        }
                    }
                    cycleEdges.add(nextEntry.getValue());
                    return true;
                }
                if (onPath.contains(next)) continue;
                if (dfsCycle(next, target, adj, path, onPath, cycleEdges)) {
                    return true;
                }
            }
        }
        path.remove(path.size() - 1);
        onPath.remove(current);
        return false;
    }
    static <KeyType, ValueType> Pair<Boolean, String> interpretConflicts(int attempt, Pair<Collection<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Collection<Edge<KeyType>>>>, Collection<SIConstraint<KeyType, ValueType>>> conflicts) {
        // result graph
        conflicts = normalizeConflicts(conflicts);
        var txns = new LinkedHashSet<Transaction<KeyType, ValueType>>();
        var edges = new LinkedHashMap<EndpointPair<Transaction<KeyType, ValueType>>, Collection<Edge<KeyType>>>();
        var adj = new TreeMap<Transaction<KeyType, ValueType>, Set<Transaction<KeyType, ValueType>>>(txnComparator());
        var oppositeEdges = new LinkedHashMap<EndpointPair<Transaction<KeyType, ValueType>>, Collection<Edge<KeyType>>>();
        var similarEdgesMap = new LinkedHashMap<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Edge<KeyType>>, Collection<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Edge<KeyType>>>>();
        var oppositeEdgesMap = new LinkedHashMap<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Edge<KeyType>>, Collection<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Edge<KeyType>>>>();
        var txnRelateToMap = new LinkedHashMap<Transaction<KeyType, ValueType>, Collection<EndpointPair<Transaction<KeyType, ValueType>>>>();
        var edgeRelateToMap = new LinkedHashMap<EndpointPair<Transaction<KeyType, ValueType>>, Collection<EndpointPair<Transaction<KeyType, ValueType>>>>();

        List<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Collection<Edge<KeyType>>>> mainCycle = new ArrayList<>();

        Function<SIEdge<KeyType, ValueType>, Pair<EndpointPair<Transaction<KeyType, ValueType>>, Edge<KeyType>>> SIEdgeToPair = e ->
                Pair.of(EndpointPair.ordered(e.getFrom(), e.getTo()), new Edge<>(e.getType(), e.getKey()));
        Function<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Edge<KeyType>>, SIEdge<KeyType, ValueType>> PairToSIEdge = e -> new SIEdge<>(e.getLeft().source(), e.getLeft().target(), e.getRight().getType(), e.getRight().getKey());


        // construct opposite edges map
        for (var c : conflicts.getRight()) {
            for (var eitherEdge : c.getEdges1()) {
                similarEdgesMap.put(SIEdgeToPair.apply(eitherEdge), c.getEdges1().stream()
                        .map(SIEdgeToPair)
                        .collect(Collectors.toList()));
                oppositeEdgesMap.put(SIEdgeToPair.apply(eitherEdge), c.getEdges2().stream()
                        .map(SIEdgeToPair)
                        .collect(Collectors.toList()));
            }
            for (var orEdge : c.getEdges2()) {
                similarEdgesMap.put(SIEdgeToPair.apply(orEdge), c.getEdges2().stream()
                        .map(SIEdgeToPair)
                        .collect(Collectors.toList()));
                oppositeEdgesMap.put(SIEdgeToPair.apply(orEdge), c.getEdges1().stream()
                        .map(SIEdgeToPair)
                        .collect(Collectors.toList()));
            }
        }


        // add edges and nodes to known edge
        Function<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Collection<Edge<KeyType>>>, Void> addEdgeCollectionToKnownGraph = (edge) -> {
            txns.add(edge.getLeft().source());
            txns.add(edge.getLeft().target());
            edges.computeIfAbsent(edge.getLeft(), k -> new LinkedHashSet<>()).addAll(edge.getRight());
            adj.computeIfAbsent(edge.getLeft().source(), k -> new LinkedHashSet<>()).add(edge.getLeft().target());
            return null;
        };

        Function<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Edge<KeyType>>, Void> addEdgeToKnownGraph = (edge) -> {
            txns.add(edge.getLeft().source());
            txns.add(edge.getLeft().target());
            edges.computeIfAbsent(edge.getLeft(), k -> new LinkedHashSet<>()).add(edge.getRight());
            adj.computeIfAbsent(edge.getLeft().source(), k -> new LinkedHashSet<>()).add(edge.getLeft().target());
            return null;
        };

        // add edges and nodes to known edge
        Function<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Edge<KeyType>>, Void> removeEdgeInKnownGraph = (edge) -> {
            edges.computeIfAbsent(edge.getLeft(), k -> new LinkedHashSet<>()).remove(edge.getRight());
            if (edges.get(edge.getLeft()).isEmpty()) {
                edges.remove(edge.getLeft());
                adj.computeIfAbsent(edge.getLeft().source(), k -> new LinkedHashSet<>()).remove(edge.getLeft().target());
            }
            if (edges.keySet().stream().noneMatch(e -> e.source().equals(edge.getLeft().source()) || e.target().equals(edge.getLeft().source()))) {
                txns.remove(edge.getLeft().source());
            }
            if (edges.keySet().stream().noneMatch(e -> e.source().equals(edge.getLeft().target()) || e.target().equals(edge.getLeft().target()))) {
                txns.remove(edge.getLeft().target());
            }
            return null;
        };

        conflicts.getLeft().forEach(addEdgeCollectionToKnownGraph::apply);
        conflicts.getRight().forEach(c -> {
            boolean chooseEdges1;
            if (c.getWriteTransaction1().getId() == 0 || c.getWriteTransaction2().getId() == 0) {
                if (c.getWriteTransaction1().getId() == 0) {
                    chooseEdges1 = true;
                } else {
                    chooseEdges1 = false;
                }
            } else {
                chooseEdges1 = new Random(31L * c.getWriteTransaction1().getId()
                        + c.getWriteTransaction2().getId() + 1000003L * attempt).nextBoolean();
            }
            if (chooseEdges1) {
                c.getEdges1().stream().map(SIEdgeToPair).forEach(e -> addEdgeCollectionToKnownGraph.apply(Pair.of(e.getLeft(), Collections.singleton(e.getRight()))));
            } else {
                c.getEdges2().stream().map(SIEdgeToPair).forEach(e -> addEdgeCollectionToKnownGraph.apply(Pair.of(e.getLeft(), Collections.singleton(e.getRight()))));
            }
        });

        Recursive<TriFunction<Transaction<KeyType, ValueType>, Transaction<KeyType, ValueType>, Set<Transaction<KeyType, ValueType>>, List<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Collection<Edge<KeyType>>>>>> getPathEdges = new Recursive<>();
        getPathEdges.func = (source, target, visited) -> {
            if (visited.contains(source)) {
                return null;
            }
            visited.add(source);
            if (source.equals(target)) {
                return new LinkedList<>();
            }
            for (var next : adj.getOrDefault(source, Collections.emptySet())) {
                var result = getPathEdges.func.apply(next, target, visited);
                if (result == null) {
                    continue;
                }
                result.add(0, Pair.of(EndpointPair.ordered(source, next), edges.get(EndpointPair.ordered(source, next))));
                return result;
            }
            return null;
        };


        Function<Void, List<List<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Collection<Edge<KeyType>>>>>> checkCyclic = (ignore) -> {
            var result = new ArrayList<List<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Collection<Edge<KeyType>>>>>();
            for (var e : edges.keySet()) {
                var cycle = getPathEdges.func.apply(e.target(), e.source(), new HashSet<>());
                if (cycle != null) {
                    cycle.add(Pair.of(e, edges.get(e)));
                    cycle.sort((o1, o2) -> {
                        int compare = Long.compare(o1.getLeft().source().getId(), o2.getLeft().source().getId());
                        if (compare != 0) {
                            return compare;
                        }
                        return Long.compare(o1.getLeft().target().getId(), o2.getLeft().target().getId());
                    });
                    if (result.stream().anyMatch(c -> c.equals(cycle))) {
                        continue;
                    }
                    result.add(cycle);
                }
            }
            return result;
        };

        var cycleList = checkCyclic.apply(null);
        if (cycleList.isEmpty()) {
            return Pair.of(false, "");
        }
        mainCycle = cycleList.get(0);

        Function<List<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Collection<Edge<KeyType>>>>,
                Collection<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Edge<KeyType>>>> getInferredEdges = cycle -> {
            var result = new ArrayList<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Edge<KeyType>>>();
            cycle.forEach(edgeCollection -> {
                if (edgeCollection.getRight().stream().anyMatch(e -> e.getType().equals(EdgeType.WR) || e.getType().equals(EdgeType.SO))) {
                    return;
                }
                edgeCollection.getRight().stream()
                        .filter(e -> e.getType().equals(EdgeType.WW) || e.getType().equals(EdgeType.RW))
                        // Known WW/RW facts in left-hand known edges have no constraint alternative group;
                        // they are already-established dependencies and stay on the cycle instead of being
                        // looked up in similarEdgesMap (which is keyed only by constraint group edges).
                        .filter(e -> similarEdgesMap.containsKey(Pair.of(edgeCollection.getLeft(), e)))
                        .forEach(e -> result.add(Pair.of(edgeCollection.getLeft(), e)));
            });
            return result;
        };

        var explainedEdges = new HashSet<EndpointPair<Transaction<KeyType, ValueType>>>();
        var toExplainEdges = new ArrayList<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Edge<KeyType>>>();
        for (var cycle : cycleList) {
            toExplainEdges.addAll(getInferredEdges.apply(cycle));
        }

        TriFunction<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Edge<KeyType>>, Boolean, EndpointPair<Transaction<KeyType, ValueType>>, Void> handleRWEdge = (rw, addWW, relateTo) -> {
            var wwEdges = similarEdgesMap.get(rw).stream()
                    .filter(ww -> ww.getRight().getType().equals(EdgeType.WW) && ww.getRight().getKey().equals(rw.getRight().getKey()))
                    .collect(Collectors.toList());
            assert wwEdges.size() == 1;
            var wwEdge = wwEdges.get(0);

            addEdgeToKnownGraph.apply(Pair.of(EndpointPair.ordered(wwEdge.getLeft().source(), rw.getLeft().source()), new Edge<>(EdgeType.WR, rw.getRight().getKey())));
            if (relateTo != null) {
                txnRelateToMap.computeIfAbsent(wwEdge.getLeft().source(), k -> new LinkedHashSet<>()).add(relateTo);
                txnRelateToMap.computeIfAbsent(rw.getLeft().source(), k -> new LinkedHashSet<>()).add(relateTo);
                edgeRelateToMap.computeIfAbsent(EndpointPair.ordered(wwEdge.getLeft().source(), rw.getLeft().source()), k -> new LinkedHashSet<>()).add(relateTo);
            }
            if (addWW) {
                addEdgeToKnownGraph.apply(wwEdge);
                explainedEdges.add(wwEdge.getLeft());
                if (relateTo != null) {
                    txnRelateToMap.computeIfAbsent(wwEdge.getLeft().target(), k -> new LinkedHashSet<>()).add(relateTo);
                    edgeRelateToMap.computeIfAbsent(wwEdge.getLeft(), k -> new LinkedHashSet<>()).add(relateTo);
                }
            }
            if (relateTo != null) {
                txnRelateToMap.computeIfAbsent(relateTo.source(), k -> new LinkedHashSet<>()).remove(relateTo);
                txnRelateToMap.computeIfAbsent(relateTo.target(), k -> new LinkedHashSet<>()).remove(relateTo);
            }
            return null;
        };

        BiFunction<EndpointPair<Transaction<KeyType, ValueType>>, EndpointPair<Transaction<KeyType, ValueType>>, Void> addEdgeToRelateTo = (edge, relateTo) -> {
            txnRelateToMap.computeIfAbsent(edge.source(), k -> new LinkedHashSet<>()).add(relateTo);
            txnRelateToMap.computeIfAbsent(edge.target(), k -> new LinkedHashSet<>()).add(relateTo);
            edgeRelateToMap.computeIfAbsent(edge, k -> new LinkedHashSet<>()).add(relateTo);
            return null;
        };

        Recursive<BiFunction<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Edge<KeyType>>, Set<EndpointPair<Transaction<KeyType, ValueType>>>, Void>> explainInducedEdge = new Recursive<>();
        explainInducedEdge.func = (edge, visited) -> {
            if (edge.getRight().getType() == EdgeType.WR || edge.getRight().getType() == EdgeType.SO) {
                return null;
            }
            if (visited.contains(edge.getLeft())) {
                return null;
            }

            similarEdgesMap.get(edge).forEach(removeEdgeInKnownGraph::apply);
            oppositeEdgesMap.get(edge).forEach(addEdgeToKnownGraph::apply);
            for (var oppositeEdge : oppositeEdgesMap.get(edge)) {
                var pathEdges = getPathEdges.func.apply(oppositeEdge.getLeft().target(), oppositeEdge.getLeft().source(), new HashSet<>());
                if (pathEdges == null) {
                    continue;
                }
                visited.add(edge.getLeft());
                oppositeEdges.computeIfAbsent(oppositeEdge.getLeft(), k -> new LinkedHashSet<>()).add(oppositeEdge.getRight());
                addEdgeToRelateTo.apply(oppositeEdge.getLeft(), edge.getLeft());
                if (edge.getRight().getType() == EdgeType.RW) {
                    handleRWEdge.apply(edge, true, edge.getLeft());
                }
                if (oppositeEdge.getRight().getType() == EdgeType.RW) {
                    handleRWEdge.apply(oppositeEdge, false, edge.getLeft());
                }

                for (var inducedEdge : getInferredEdges.apply(pathEdges)) {
                    explainInducedEdge.func.apply(inducedEdge, visited);
                }

                pathEdges.forEach(addEdgeCollectionToKnownGraph::apply);
                pathEdges.stream().map(Pair::getLeft).forEach(e -> {
                    addEdgeToRelateTo.apply(e, edge.getLeft());
                });
                txnRelateToMap.computeIfAbsent(edge.getLeft().source(), k -> new LinkedHashSet<>()).remove(edge.getLeft());
                txnRelateToMap.computeIfAbsent(edge.getLeft().target(), k -> new LinkedHashSet<>()).remove(edge.getLeft());
                break;
            }
            similarEdgesMap.get(edge).forEach(addEdgeToKnownGraph::apply);
            oppositeEdgesMap.get(edge).forEach(removeEdgeInKnownGraph::apply);
            return null;
        };


        int retry = 0, MAX_RETRY = 10000;
        while (!toExplainEdges.isEmpty() && ++retry < MAX_RETRY) {
            var edge = toExplainEdges.remove(0);
            if (explainedEdges.contains(edge.getLeft())) {
                continue;
            }
            explainInducedEdge.func.apply(edge, explainedEdges);
            if (!explainedEdges.contains(edge.getLeft())) {
                toExplainEdges.add(edge);
            }
        }
        boolean success = retry < MAX_RETRY;
        if (!success) return Pair.of(false, "");

        // clean up
        edges.entrySet().removeIf(e -> e.getValue().isEmpty());
        txns.removeIf(t -> edges.keySet().stream().noneMatch(e -> e.source().equals(t) || e.target().equals(t)));

        // Remove nodes with only one incident edge
        txns.removeIf(t -> edges.keySet().stream().filter(e -> e.source().equals(t) || e.target().equals(t)).count() == 1);
        edges.entrySet().removeIf(e -> !txns.contains(e.getKey().source()) || !txns.contains(e.getKey().target()));

        // Never emit a misleading DOT: require a real directed cycle on the final retained edges and mark only that cycle.
        List<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Collection<Edge<KeyType>>>> verifiedCycle =
                findCycleInRemainingGraph(edges);
        if (verifiedCycle == null || verifiedCycle.isEmpty()) {
            return Pair.of(false, "");
        }
        mainCycle = verifiedCycle;

        String anomaly = "Anomaly";
        var dotOutputStr = Utils.conflictsToDot(anomaly, txns, edges, txnRelateToMap, edgeRelateToMap, oppositeEdges, mainCycle);
        if (dotOutputStr == null || !dotOutputStr.contains("digraph") || !dotOutputStr.contains("in_cycle=true")) {
            return Pair.of(false, "");
        }
        return Pair.of(true, dotOutputStr);
    }

    /**
     * Explain already-extracted UNSAT evidence without running any new solver pass.
     * Returns "" when conflicts are absent or cannot be turned into a cycle-consistent DOT.
     */
    public static <K, V> String interpretConflictsEvidence(
            Pair<Collection<Pair<EndpointPair<Transaction<K, V>>, Collection<Edge<K>>>>, Collection<SIConstraint<K, V>>> conflicts) {
        if (conflicts == null || (conflicts.getLeft().isEmpty() && conflicts.getRight().isEmpty())) {
            return "";
        }
        for (int attempt = 0; attempt < 100; attempt++) {
            try {
                var result = interpretConflicts(attempt, conflicts);
                if (Boolean.TRUE.equals(result.getLeft()) && result.getRight() != null && !result.getRight().isEmpty()) {
                    return result.getRight();
                }
            } catch (RuntimeException | AssertionError ignored) {
                // Incomplete alternative group structure for this candidate choice: try the next attempt.
            }
        }
        return "";
    }

    private static <K, V> String unprunedSolveAndExplain(History<K, V> history, boolean elle) {
        SOLVE_PASSES.incrementAndGet();
        var verifier = new SIVerifier<>(history, elle);
        verifier.audit(false);
        if (verifier.getConflicts() == null) {
            return "";
        }
        String dot = interpretConflictsEvidence(verifier.getConflicts());
        if (dot.isEmpty()) {
            throw new IllegalStateException("Could not establish a counterexample from solver conflicts");
        }
        return dot;
    }

    /** Fallback used by SIVerifier.outputDotFile when its first-round pruned conflicts yield no explanation. */
    public static <K, V> String interpretSIFallback(History<K, V> history, boolean elle) {
        return unprunedSolveAndExplain(history, elle);
    }

    /** Fallback used by SERVerifier.outputDotFile when its first-round conflicts yield no explanation. */
    public static <K, V> String interpretSERFallback(History<K, V> history) {
        SOLVE_PASSES.incrementAndGet();
        var verifier = new SERVerifier<>(history);
        verifier.audit(false);
        if (verifier.getConflicts() == null) {
            return "";
        }
        String dot = interpretConflictsEvidence(verifier.getConflicts());
        if (dot.isEmpty()) {
            throw new IllegalStateException("Could not establish a counterexample from solver conflicts");
        }
        return dot;
    }

    public static <KeyType, ValueType> String interpretSER(History<KeyType, ValueType> history) {
        // Native SMT explain entry point: try pruned audit first, then full unpruned audit before failing.
        SOLVE_PASSES.incrementAndGet();
        var pruned = new SERVerifier<>(history);
        pruned.audit(true);
        String dot = interpretConflictsEvidence(pruned.getConflicts());
        if (!dot.isEmpty()) {
            return dot;
        }
        return interpretSERFallback(history);
    }

    public static <KeyType, ValueType> String interpretSI(History<KeyType, ValueType> history) {
        return interpretSI(history, false);
    }

    public static <K, V> String interpretSI(History<K, V> history, boolean elle) {
        SOLVE_PASSES.incrementAndGet();
        var pruned = new SIVerifier<>(history, elle);
        pruned.audit(true);
        String dot = interpretConflictsEvidence(pruned.getConflicts());
        if (!dot.isEmpty()) {
            return dot;
        }
        return interpretSIFallback(history, elle);
    }
}
