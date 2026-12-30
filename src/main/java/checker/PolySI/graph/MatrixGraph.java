package checker.PolySI.graph;

import checker.PolySI.util.UnimplementedError;
import com.google.common.collect.ImmutableBiMap;
import com.google.common.graph.*;

import java.util.*;
import java.util.stream.Collectors;

/** Directed bit-matrix graph backed by JDK {@link BitSet} rows. */
public class MatrixGraph<T> implements MutableGraph<T> {
    private final ImmutableBiMap<T, Integer> nodeMap;
    private final List<T> byId;
    private final BitSet[] adj;

    public MatrixGraph(Graph<T> graph) { this(buildNodeMap(graph)); load(graph); }

    public MatrixGraph(Graph<T> graph, ImmutableBiMap<T, Integer> nodeMap) { this(nodeMap); load(graph); }

    private MatrixGraph(ImmutableBiMap<T, Integer> nodeMap) {
        this.nodeMap = nodeMap;
        this.byId = new ArrayList<>(nodeMap.keySet());
        this.adj = new BitSet[nodeMap.size()];
        for (int i = 0; i < adj.length; i++) adj[i] = new BitSet(adj.length);
    }

    private void load(Graph<T> graph) {
        for (T u : graph.nodes()) {
            int i = nodeMap.get(u);
            for (T v : graph.successors(u)) adj[i].set(nodeMap.get(v));
        }
    }

    private static <T> ImmutableBiMap<T, Integer> buildNodeMap(Graph<T> graph) {
        List<T> nodes = new ArrayList<>(graph.nodes());
        Map<T, Integer> id = new HashMap<>();
        int[] indeg = new int[nodes.size()], queue = new int[nodes.size()];
        for (int i = 0; i < nodes.size(); i++) id.put(nodes.get(i), i);
        for (T u : nodes) for (T v : graph.successors(u)) indeg[id.get(v)]++;
        int head = 0, tail = 0;
        for (int i = 0; i < indeg.length; i++) if (indeg[i] == 0) queue[tail++] = i;
        while (head < tail) for (T v : graph.successors(nodes.get(queue[head++]))) { int vi = id.get(v); if (--indeg[vi] == 0) queue[tail++] = vi; }
        ImmutableBiMap.Builder<T, Integer> builder = ImmutableBiMap.builder();
        for (int i = 0; i < nodes.size(); i++) builder.put(nodes.get(tail == nodes.size() ? queue[i] : i), i);
        return builder.build();
    }

    public static <T> MatrixGraph<T> ofNodes(MatrixGraph<T> graph) { return new MatrixGraph<>(graph.nodeMap); }

    /** Reflexive transitive closure via Kosaraju SCC condensation and DAG bitset DP. */
    public MatrixGraph<T> reachability() {
        int n = adj.length;
        BitSet[] rev = new BitSet[n];
        for (int i = 0; i < n; i++) rev[i] = new BitSet(n);
        for (int i = 0; i < n; i++) for (int j = adj[i].nextSetBit(0); j >= 0; j = adj[i].nextSetBit(j + 1)) rev[j].set(i);
        int[] next = new int[n], finish = new int[n], stack = new int[n], comp = new int[n];
        boolean[] seen = new boolean[n];
        int nf = 0;
        for (int s = 0; s < n; s++) {
            if (seen[s]) continue;
            seen[s] = true; next[s] = adj[s].nextSetBit(0); stack[0] = s;
            for (int sp = 1; sp > 0; ) {
                int u = stack[sp - 1], v = next[u];
                if (v < 0) { finish[nf++] = u; sp--; continue; }
                next[u] = adj[u].nextSetBit(v + 1);
                if (!seen[v]) { seen[v] = true; next[v] = adj[v].nextSetBit(0); stack[sp++] = v; }
            }
        }
        Arrays.fill(comp, -1);
        int nc = 0;
        for (int i = n - 1; i >= 0; i--) {
            int r = finish[i];
            if (comp[r] >= 0) continue;
            int top = 0; comp[r] = nc; stack[top++] = r;
            while (top > 0) {
                int u = stack[--top];
                for (int v = rev[u].nextSetBit(0); v >= 0; v = rev[u].nextSetBit(v + 1))
                    if (comp[v] < 0) { comp[v] = nc; stack[top++] = v; }
            }
            nc++;
        }
        BitSet[] compAdj = new BitSet[nc], compReach = new BitSet[nc];
        for (int c = 0; c < nc; c++) { compAdj[c] = new BitSet(nc); compReach[c] = new BitSet(n); }
        for (int u = 0; u < n; u++) {
            compReach[comp[u]].set(u);
            for (int v = adj[u].nextSetBit(0); v >= 0; v = adj[u].nextSetBit(v + 1))
                if (comp[v] != comp[u]) compAdj[comp[u]].set(comp[v]);
        }
        List<Integer> order = Objects.requireNonNull(topoIds(compAdj));
        for (int k = order.size() - 1; k >= 0; k--) { int c = order.get(k); for (int d = compAdj[c].nextSetBit(0); d >= 0; d = compAdj[c].nextSetBit(d + 1)) compReach[c].or(compReach[d]); }
        MatrixGraph<T> result = new MatrixGraph<>(nodeMap);
        for (int u = 0; u < n; u++) result.adj[u].or(compReach[comp[u]]);
        return result;
    }

    public MatrixGraph<T> composition(MatrixGraph<T> other) {
        assert nodeMap.entrySet().equals(other.nodeMap.entrySet());
        MatrixGraph<T> result = new MatrixGraph<>(nodeMap);
        for (int i = 0; i < adj.length; i++) for (int j = adj[i].nextSetBit(0); j >= 0; j = adj[i].nextSetBit(j + 1)) result.adj[i].or(other.adj[j]);
        return result;
    }

    public MatrixGraph<T> union(MatrixGraph<T> other) {
        assert nodeMap.entrySet().equals(other.nodeMap.entrySet());
        MatrixGraph<T> result = new MatrixGraph<>(nodeMap);
        for (int i = 0; i < adj.length; i++) { result.adj[i].or(adj[i]); result.adj[i].or(other.adj[i]); }
        return result;
    }

    private static List<Integer> topoIds(BitSet[] graph) {
        int n = graph.length, head = 0, tail = 0;
        int[] indeg = new int[n], queue = new int[n];
        for (int i = 0; i < n; i++) for (int j = graph[i].nextSetBit(0); j >= 0; j = graph[i].nextSetBit(j + 1)) indeg[j]++;
        for (int i = 0; i < n; i++) if (indeg[i] == 0) queue[tail++] = i;
        List<Integer> order = new ArrayList<>(n);
        while (head < tail) {
            int u = queue[head++]; order.add(u);
            for (int v = graph[u].nextSetBit(0); v >= 0; v = graph[u].nextSetBit(v + 1)) if (--indeg[v] == 0) queue[tail++] = v;
        }
        return order.size() == n ? order : null;
    }

    public Optional<List<T>> topologicalSort() { List<Integer> ids = topoIds(adj); return ids == null ? Optional.empty() : Optional.of(ids.stream().map(byId::get).collect(Collectors.toList())); }

    public boolean hasLoops() { return topoIds(adj) == null; }

    @Override public Set<T> nodes() { return nodeMap.keySet(); }

    @Override public Set<EndpointPair<T>> edges() {
        Set<EndpointPair<T>> result = new HashSet<>();
        for (int i = 0; i < adj.length; i++) for (int j = adj[i].nextSetBit(0); j >= 0; j = adj[i].nextSetBit(j + 1)) result.add(EndpointPair.ordered(byId.get(i), byId.get(j)));
        return result;
    }

    @Override public Set<T> successors(T node) { Set<T> result = new HashSet<>(); BitSet row = adj[nodeMap.get(node)]; for (int j = row.nextSetBit(0); j >= 0; j = row.nextSetBit(j + 1)) result.add(byId.get(j)); return result; }
    @Override public boolean isDirected() { return true; }
    @Override public boolean allowsSelfLoops() { return true; }
    @Override public ElementOrder<T> nodeOrder() { return ElementOrder.unordered(); }
    @Override public ElementOrder<T> incidentEdgeOrder() { return ElementOrder.unordered(); }
    @Override public Set<T> adjacentNodes(T node) { throw new UnimplementedError(); }
    @Override public Set<T> predecessors(T node) { throw new UnimplementedError(); }
    @Override public Set<EndpointPair<T>> incidentEdges(T node) { throw new UnimplementedError(); }
    @Override public int degree(T node) { throw new UnimplementedError(); }
    @Override public int inDegree(T node) { int j = nodeMap.get(node), d = 0; for (BitSet row : adj) if (row.get(j)) d++; return d; }
    @Override public int outDegree(T node) { return adj[idOf(node)].cardinality(); }
    @Override public boolean hasEdgeConnecting(T u, T v) { return hasEdgeIds(idOf(u), idOf(v)); }
    @Override public boolean hasEdgeConnecting(EndpointPair<T> e) { return hasEdgeConnecting(e.source(), e.target()); }
    public long nonZeroElements() { long n = 0; for (BitSet row : adj) n += row.cardinality(); return n; }
    @Override public boolean addNode(T node) { throw new UnsupportedOperationException(); }
    @Override public boolean putEdge(T u, T v) { return putEdgeIds(idOf(u), idOf(v)); }
    @Override public boolean putEdge(EndpointPair<T> e) { return putEdge(e.source(), e.target()); }
    @Override public boolean removeNode(T node) { throw new UnsupportedOperationException(); }
    @Override public boolean removeEdge(T u, T v) { BitSet row = adj[idOf(u)]; int j = idOf(v); boolean had = row.get(j); row.clear(j); return had; }
    @Override public boolean removeEdge(EndpointPair<T> e) { return removeEdge(e.source(), e.target()); }

    public ImmutableBiMap<T, Integer> getNodeMap() { return nodeMap; }
    public int size() { return adj.length; }
    public T node(int id) { return byId.get(id); }
    public int idOf(T node) { return nodeMap.get(node); }
    public boolean hasEdgeIds(int u, int v) { return adj[u].get(v); }
    public boolean putEdgeIds(int u, int v) { BitSet row = adj[u]; boolean had = row.get(v); row.set(v); return !had; }
    public BitSet successorBits(int id) { return (BitSet) adj[id].clone(); }
    public boolean rowIntersects(int row, BitSet bits) { return adj[row].intersects(bits); }

    @Override
    public boolean equals(Object obj) { return obj instanceof MatrixGraph && nodeMap.equals(((MatrixGraph<?>) obj).nodeMap) && Arrays.equals(adj, ((MatrixGraph<?>) obj).adj); }

    @Override
    public String toString() { StringBuilder b = new StringBuilder("\n"); for (BitSet row : adj) { for (int j = 0; j < adj.length; j++) b.append(row.get(j) ? '1' : '0').append(' '); b.append('\n'); } return b.toString(); }
}
