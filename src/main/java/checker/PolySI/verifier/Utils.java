package checker.PolySI.verifier;

import checker.PolySI.graph.Edge;
import checker.PolySI.graph.EdgeType;
import checker.PolySI.graph.KnownGraph;
import checker.PolySI.graph.MatrixGraph;
import com.google.common.collect.Sets;
import com.google.common.collect.Streams;
import com.google.common.graph.EndpointPair;
import com.google.common.graph.MutableValueGraph;
import com.google.common.graph.ValueGraphBuilder;
import history.History;
import history.Operation;
import history.Session;
import history.Transaction;
import history.loader.ElleHistoryLoader;
import lombok.extern.slf4j.Slf4j;
import monosat.Lit;
import monosat.Logic;
import org.apache.commons.lang3.tuple.Pair;
import org.apache.commons.lang3.tuple.Triple;

import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

@Slf4j
public class Utils {
    static List<Lit> orderedAssumptions(Collection<Lit> known, Collection<Lit> constraints) {
        // Lit uses identity hashing. HashMap iteration order can change which conflict MonoSAT returns.
        var assumptions = new ArrayList<Lit>(known.size() + constraints.size());
        assumptions.addAll(known);
        assumptions.addAll(constraints);
        assumptions.sort(Comparator.comparingInt(Lit::toInt));
        return assumptions;
    }

    public static <KeyType, ValueType> Transaction<KeyType, ValueType> verifyInternalConsistency(History<KeyType, ValueType> history) {
        var writes = new HashMap<Pair<KeyType, ValueType>, Pair<Operation<KeyType, ValueType>, Integer>>();
        var txnWrites = new HashMap<Pair<Transaction<KeyType, ValueType>, KeyType>, ArrayList<Integer>>();
        var getEvents = ((Function<Operation.Type, Stream<Pair<Integer, Operation<KeyType, ValueType>>>>) type -> history
                .getTransactions().values().stream().flatMap(txn -> {
                    var events = txn.getOps();
                    return IntStream.range(0, events.size()).mapToObj(i -> Pair.of(i, events.get(i)))
                            .filter(p -> p.getRight().getType() == type);
                }));

        getEvents.apply(Operation.Type.WRITE).forEach(p -> {
            var i = p.getLeft();
            var ev = p.getRight();
            if (writes.putIfAbsent(Pair.of(ev.getKey(), scalarWriteValue(ev.getValue())), Pair.of(ev, i)) != null) {
                throw new IllegalArgumentException("Cannot infer read sources: requires unique write values per key");
            }
            txnWrites.computeIfAbsent(Pair.of(ev.getTransaction(), ev.getKey()), k -> new ArrayList()).add(i);
        });

        for (var p : getEvents.apply(Operation.Type.READ).collect(Collectors.toList())) {
            var i = p.getLeft();
            var ev = p.getRight();
            var writeEv = writes.get(Pair.of(ev.getKey(), scalarWriteValue(ev.getValue())));

            if (writeEv == null) {
                log.info("{} has no corresponding write", ev);
                return ev.getTransaction();
            }

            var myWriteIndices = txnWrites.getOrDefault(Pair.of(ev.getTransaction(), ev.getKey()), new ArrayList<>());
            var writeIndices = txnWrites.get(Pair.of(writeEv.getLeft().getTransaction(), writeEv.getLeft().getKey()));
            var j = Collections.binarySearch(writeIndices, writeEv.getRight());

            if (writeEv.getLeft().getTransaction() == ev.getTransaction()) {
                if (j != writeIndices.size() - 1 && writeIndices.get(j + 1) < i) {
                    log.info("{} not reading from latest write: {}", ev, writeEv.getLeft());
                    return ev.getTransaction();
                } else if (writeEv.getRight() > i) {
                    log.info("{} reads from a write after it: {}", ev, writeEv.getLeft());
                    return ev.getTransaction();
                }
            } else if (j != writeIndices.size() - 1 || (!myWriteIndices.isEmpty() && myWriteIndices.get(0) < i)) {
                log.info("{} not reading from latest write: {}", ev, writeEv.getLeft());
                return ev.getTransaction();
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static <V> V scalarWriteValue(V value) {
        if (value instanceof ElleHistoryLoader.ElleValue) {
            return (V) new ElleHistoryLoader.ElleValue(((ElleHistoryLoader.ElleValue) value).getLastElement(), null);
        }
        return value;
    }

    /**
     * Collect unknown edges
     *
     * @param graph        graph containing known and unknown edges
     * @param reachability known reachable node pairs. Edges that connect reachable
     *                     pairs are not collected
     */
    static <KeyType, ValueType> List<Triple<Transaction<KeyType, ValueType>, Transaction<KeyType, ValueType>, Lit>> getUnknownEdges(
            MutableValueGraph<Transaction<KeyType, ValueType>, Collection<Lit>> graph,
            MatrixGraph<Transaction<KeyType, ValueType>> reachability) {
        var edges = new ArrayList<Triple<Transaction<KeyType, ValueType>, Transaction<KeyType, ValueType>, Lit>>();

        for (var p : graph.nodes()) {
            for (var n : graph.successors(p)) {
                var predEdges = graph.edgeValue(p, n).get();

                if (p == n || !reachability.hasEdgeConnecting(p, n)) {
                    predEdges.forEach(e -> edges.add(Triple.of(p, n, e)));
                }
            }
        }

        return edges;
    }

    /**
     * Collect known edges in A union C
     *
     * @param graphA known graph A
     * @param graphB known graph B
     * @param AC     the graph containing the edges to collect
     */
    private static Lit firstLit(Optional<Collection<Lit>> values) {
        return values.get().iterator().next();
    }

    static <KeyType, ValueType> List<Triple<Transaction<KeyType, ValueType>, Transaction<KeyType, ValueType>, Lit>> getKnownEdges(
            MutableValueGraph<Transaction<KeyType, ValueType>, Collection<Lit>> graphA,
            MutableValueGraph<Transaction<KeyType, ValueType>, Collection<Lit>> graphB,
            MatrixGraph<Transaction<KeyType, ValueType>> AC) {
        return AC.edges().stream().map(e -> {
            var n = e.source();
            var m = e.target();
            var direct = graphA.edgeValue(n, m);
            if (direct.isPresent()) {
                return Triple.of(n, m, firstLit(direct));
            }

            var middle = Sets.intersection(graphA.successors(n), graphB.predecessors(m)).iterator().next();
            return Triple.of(n, m, Logic.and(firstLit(graphA.edgeValue(n, middle)), firstLit(graphB.edgeValue(middle, m))));
        }).collect(Collectors.toList());
    }

    /**
     * Collect known edges
     *
     * @param graph known graph
     * @param AC     the graph containing the edges to collect
     */
    static <KeyType, ValueType> List<Triple<Transaction<KeyType, ValueType>, Transaction<KeyType, ValueType>, Lit>> getKnownEdges(
            MutableValueGraph<Transaction<KeyType, ValueType>, Collection<Lit>> graph,
            MatrixGraph<Transaction<KeyType, ValueType>> AC) {
        return AC.edges().stream().map(e -> {
            var n = e.source();
            var m = e.target();
            var direct = graph.edgeValue(n, m);
            if (direct.isPresent()) {
                return Triple.of(n, m, firstLit(direct));
            } else {
                throw new RuntimeException("Can not reach here");
            }
        }).collect(Collectors.toList());
    }

    static <KeyType, ValueType> Map<Transaction<KeyType, ValueType>, Integer> getOrderInSession(
            History<KeyType, ValueType> history) {
        // @formatter:off
        return history.getSessions().values().stream()
                .flatMap(s -> Streams.zip(
                    s.getTransactions().stream(),
                    IntStream.range(0, s.getTransactions().size()).boxed(),
                    Pair::of))
                .collect(Collectors.toMap(Pair::getKey, Pair::getValue));
        // @formatter:on
    }

    static <KeyType, ValueType> MutableValueGraph<Transaction<KeyType, ValueType>, Collection<Lit>> createEmptyGraph(
            History<KeyType, ValueType> history) {
        MutableValueGraph<Transaction<KeyType, ValueType>, Collection<Lit>> g = ValueGraphBuilder.directed()
                .allowsSelfLoops(true).build();

        history.getTransactions().values().forEach(g::addNode);
        return g;
    }

    static <KeyType, ValueType> MutableValueGraph<Transaction<KeyType, ValueType>, Collection<Lit>>
    mergeGraph(MutableValueGraph<Transaction<KeyType, ValueType>, Collection<Lit>> g1,
               MutableValueGraph<Transaction<KeyType, ValueType>, Collection<Lit>> g2) {
        MutableValueGraph<Transaction<KeyType, ValueType>, Collection<Lit>> g = ValueGraphBuilder.directed()
                .allowsSelfLoops(true).build();
        g1.nodes().forEach(g::addNode);
        g2.nodes().forEach(g::addNode);

        g1.edges().forEach(e -> {
            g1.edgeValue(e).get().forEach(lit -> {
                addEdge(g, e.source(), e.target(), lit);
            });
        });
        g2.edges().forEach(e -> {
            g2.edgeValue(e).get().forEach(lit -> {
                addEdge(g, e.source(), e.target(), lit);
            });
        });
        return g;
    }

    static <KeyType, ValueType> void addEdge(MutableValueGraph<Transaction<KeyType, ValueType>, Collection<Lit>> g,
            Transaction<KeyType, ValueType> src, Transaction<KeyType, ValueType> dst, Lit lit) {
        if (!g.hasEdgeConnecting(src, dst)) {
            g.putEdgeValue(src, dst, new ArrayList<>());
        }
        g.edgeValue(src, dst).get().add(lit);
    }

    /*
     * Delete edges in a way that preserves reachability
     */
    static <KeyType, ValueType> MatrixGraph<Transaction<KeyType, ValueType>> reduceEdges(
            MatrixGraph<Transaction<KeyType, ValueType>> graph,
            Map<Transaction<KeyType, ValueType>, Integer> orderInSession) {
        long beforeEdges = graph.nonZeroElements();
        var newGraph = MatrixGraph.ofNodes(graph);
        int n = graph.size();
        List<Transaction<KeyType, ValueType>> nodes = new ArrayList<>(n);
        List<Session<KeyType, ValueType>> sessions = new ArrayList<>(n);
        int[] ord = new int[n], sess = new int[n];
        Map<Session<KeyType, ValueType>, Integer> sessionIndex = new HashMap<>();
        for (int i = 0; i < n; i++) {
            var t = graph.node(i);
            var s = t.getSession();
            nodes.add(t);
            sessions.add(s);
            ord[i] = orderInSession.get(t);
            Integer si = sessionIndex.get(s);
            if (si == null) { si = sessionIndex.size(); sessionIndex.put(s, si); }
            sess[i] = si;
        }
        int[] bestTarget = new int[sessionIndex.size()], stamp = new int[sessionIndex.size()];
        for (int i = 0; i < n; i++) {
            BitSet row = graph.successorBits(i);
            int stampNow = i + 1, imm = -1, myOrd = ord[i];
            var mySession = sessions.get(i);
            var myNode = nodes.get(i);
            for (int j = row.nextSetBit(0); j >= 0; j = row.nextSetBit(j + 1)) {
                int s = sess[j];
                if (stamp[s] != stampNow || ord[j] < ord[bestTarget[s]]) { stamp[s] = stampNow; bestTarget[s] = j; }
                // Same-session immediate successor in program order (orderInSession is contiguous per session).
                if (sessions.get(j) == mySession && nodes.get(j) != myNode && ord[j] == myOrd + 1) imm = j;
            }
            for (int s = 0; s < stamp.length; s++) if (stamp[s] == stampNow) newGraph.putEdgeIds(i, bestTarget[s]);
            if (imm >= 0) newGraph.putEdgeIds(i, imm);
        }

        log.info("Reduced graph edges: {} -> {}", beforeEdges, newGraph.nonZeroElements());
        return newGraph;
    }
    public static <KeyType, ValueType> String intConflictToDot(Transaction<KeyType, ValueType> txn) {
        var builder = new StringBuilder();
        builder.append("digraph {\n");
        builder.append(String.format("\"%s\" [ops=\"%s\"];\n", txn, txn.getOps()));
        builder.append("}\n");
        return builder.toString();
    }

    public static <KeyType, ValueType> String conflictsToDot(String anomaly, Collection<Transaction<KeyType, ValueType>> transactions,
                                                      Map<EndpointPair<Transaction<KeyType, ValueType>>, Collection<Edge<KeyType>>> edges,
                                                      Map<Transaction<KeyType, ValueType>, Collection<EndpointPair<Transaction<KeyType, ValueType>>>> txnRelateToMap,
                                                      Map<EndpointPair<Transaction<KeyType, ValueType>>, Collection<EndpointPair<Transaction<KeyType, ValueType>>>> edgeRelateToMap,
                                                      HashMap<EndpointPair<Transaction<KeyType, ValueType>>, Collection<Edge<KeyType>>> oppositeEdges,
                                                      List<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Collection<Edge<KeyType>>>> mainCycle) {
        Function<Collection<EndpointPair<Transaction<KeyType, ValueType>>>, String> edgesToStr = (edgeList) -> {
            if (edgeList == null || edgeList.isEmpty()) {
                return "";
            }
            List<String> refs = new ArrayList<>();
            for (var edge : edgeList) {
                refs.add(String.format("%s -> %s", edge.source(), edge.target()));
            }
            Collections.sort(refs);
            return String.join(", ", refs);
        };

        Comparator<Transaction<KeyType, ValueType>> txnCmp = Comparator
                .comparingLong((Transaction<KeyType, ValueType> t) -> t.getId())
                .thenComparingLong(t -> t.getSession() == null ? -1L : t.getSession().getId());
        Comparator<EndpointPair<Transaction<KeyType, ValueType>>> pairCmp = (a, b) -> {
            int c = Long.compare(a.source().getId(), b.source().getId());
            if (c != 0) return c;
            c = Long.compare(a.target().getId(), b.target().getId());
            if (c != 0) return c;
            long sa = a.source().getSession() == null ? -1L : a.source().getSession().getId();
            long sb = b.source().getSession() == null ? -1L : b.source().getSession().getId();
            return Long.compare(sa, sb);
        };
        Comparator<Edge<KeyType>> edgeCmp = (a, b) -> {
            int c = a.getType().name().compareTo(b.getType().name());
            return c != 0 ? c : String.valueOf(a.getKey()).compareTo(String.valueOf(b.getKey()));
        };

        List<Transaction<KeyType, ValueType>> orderedTxns = new ArrayList<>(transactions);
        orderedTxns.sort(txnCmp);

        var builder = new StringBuilder();
        builder.append("digraph ").append(anomaly).append(" {\n");

        for (var txn : orderedTxns) {
            boolean inCycle = mainCycle.stream().anyMatch(p -> p.getKey().source().equals(txn) || p.getKey().target().equals(txn));
            builder.append(String.format("\"%s\" [id=\"%s\" ops=\"%s\" relate_to=\"%s\" in_cycle=%s];\n",
                    txn, txn, txn.getOps(), edgesToStr.apply(txnRelateToMap.get(txn)), inCycle));
        }

        List<Map.Entry<EndpointPair<Transaction<KeyType, ValueType>>, Collection<Edge<KeyType>>>> orderedEdges =
                new ArrayList<>(edges.entrySet());
        orderedEdges.sort(Map.Entry.comparingByKey(pairCmp));
        for (var e : orderedEdges) {
            var pair = e.getKey();
            List<Edge<KeyType>> sortedKeys = new ArrayList<>(e.getValue());
            sortedKeys.sort(edgeCmp);
            var label = new StringBuilder();
            boolean inCycle = mainCycle.stream().anyMatch(p -> p.getKey().equals(pair));

            for (var k : sortedKeys) {
                if (k.getType() != EdgeType.SO) {
                    label.append(String.format("%s %s\\n", k.getType(), k.getKey()));
                } else {
                    label.append(String.format("%s\\n", k.getType()));
                }
            }

            builder.append(String.format("\"%s\" -> \"%s\" [id=\"%s -> %s\" label=\"%s\" relate_to=\"%s\" in_cycle=%s];\n",
                    pair.source(), pair.target(), pair.source(), pair.target(), label, edgesToStr.apply(edgeRelateToMap.get(pair)), inCycle));
        }

        List<Map.Entry<EndpointPair<Transaction<KeyType, ValueType>>, Collection<Edge<KeyType>>>> orderedOpp =
                new ArrayList<>(oppositeEdges.entrySet());
        orderedOpp.sort(Map.Entry.comparingByKey(pairCmp));
        for (var e : orderedOpp) {
            var pair = e.getKey();
            List<Edge<KeyType>> sortedKeys = new ArrayList<>(e.getValue());
            sortedKeys.sort(edgeCmp);
            var label = new StringBuilder();

            for (var k : sortedKeys) {
                if (k.getType() != EdgeType.SO) {
                    label.append(String.format("%s %s\\n", k.getType(), k.getKey()));
                } else {
                    label.append(String.format("%s\\n", k.getType()));
                }
            }

            builder.append(String.format("\"%s\" -> \"%s\" [id=\"%s -> %s\" label=\"%s\" relate_to=\"%s\" style=dotted];\n",
                    pair.source(), pair.target(), pair.source(), pair.target(), label, edgesToStr.apply(edgeRelateToMap.get(pair))));
        }

        builder.append("}\n");
        return builder.toString();
    }

    static <KeyType, ValueType> String conflictsToLegacy(Collection<Transaction<KeyType, ValueType>> transactions,
                                                         Collection<Pair<EndpointPair<Transaction<KeyType, ValueType>>, Collection<Edge<KeyType>>>> edges,
                                                         Collection<SIConstraint<KeyType, ValueType>> constraints, KnownGraph <KeyType, ValueType> knownGraph) {
        var builder = new StringBuilder();

        edges.forEach(p -> builder.append(String.format("Edge: %s\n", p)));
        constraints.forEach(c -> builder.append(String.format("Constraint: %s\n", c)));
        builder.append("Known edges:\n");
        knownGraph.getKnownGraphA().edges().stream()
                .map(e -> Pair.of(e, knownGraph.getKnownGraphA().edgeValue(e).get()))
                .forEach(p -> builder.append(String.format("%s,\n", p)));


//        builder.append(String.format("Related transactions:\n"));
//        transactions.forEach(t -> {
//            builder.append(String.format("sessionid: %d, id: %d\nops:\n", t.getSession().getId(), t.getId()));
//            t.getOps().forEach(e -> builder.append(String.format("%s %s = %s\n", e.getType(), e.getKey(), e.getValue())));
//        });

        return builder.toString();
    }
}
