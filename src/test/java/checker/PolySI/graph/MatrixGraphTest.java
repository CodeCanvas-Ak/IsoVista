package checker.PolySI.graph;

import checker.PolySI.util.UnimplementedError;
import com.google.common.collect.ImmutableBiMap;
import com.google.common.graph.EndpointPair;
import com.google.common.graph.GraphBuilder;
import com.google.common.graph.MutableGraph;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class MatrixGraphTest {
    private static boolean[][] referenceClosure(boolean[][] adj) {
        int n = adj.length;
        boolean[][] r = new boolean[n][n];
        for (int i = 0; i < n; i++) {
            System.arraycopy(adj[i], 0, r[i], 0, n);
            r[i][i] = true;
        }
        for (int k = 0; k < n; k++) {
            for (int i = 0; i < n; i++) {
                if (!r[i][k]) continue;
                for (int j = 0; j < n; j++) r[i][j] |= r[k][j];
            }
        }
        return r;
    }

    private static boolean[][] toIndexMatrix(MatrixGraph<Integer> g) {
        int n = g.size();
        boolean[][] m = new boolean[n][n];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) m[i][j] = g.hasEdgeIds(i, j);
        }
        return m;
    }

    private static void assertClosureMatches(boolean[][] expected, boolean[][] actual) {
        assertEquals(expected.length, actual.length);
        long count = 0;
        for (int i = 0; i < expected.length; i++) {
            for (int j = 0; j < expected.length; j++) {
                assertEquals(expected[i][j], actual[i][j], "closure mismatch at (" + i + "," + j + ")");
                if (actual[i][j]) count++;
            }
        }
        long sum = 0;
        for (boolean[] row : actual) for (boolean v : row) if (v) sum++;
        assertEquals(count, sum);
    }

    @Test
    void reachabilityMatchesReferenceOnCyclicDagSelfLoopAndEmptyGraphs() {
        Random rnd = new Random(20261230L);
        for (int iter = 0; iter < 400; iter++) {
            int n = iter < 30 ? iter : rnd.nextInt(45);
            boolean dag = iter % 3 == 0;
            boolean loops = iter % 4 == 0;
            MutableGraph<Integer> g = GraphBuilder.directed().allowsSelfLoops(true).build();
            List<Integer> nodes = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                Integer v = 1000 + i * 7; // non-cached Integers exercise equals-based lookup
                nodes.add(v);
                g.addNode(v);
            }
            int[] perm = new int[n];
            for (int i = 0; i < n; i++) perm[i] = i;
            for (int i = n - 1; i > 0; i--) {
                int j = rnd.nextInt(i + 1);
                int t = perm[i]; perm[i] = perm[j]; perm[j] = t;
            }
            int[] pos = new int[n];
            for (int i = 0; i < n; i++) pos[perm[i]] = i;
            boolean[][] raw = new boolean[n][n];
            for (int u = 0; u < n; u++) {
                for (int v = 0; v < n; v++) {
                    if (!loops && u == v) continue;
                    if (dag && pos[u] >= pos[v]) continue;
                    if (rnd.nextDouble() < 0.18) {
                        // pass fresh equal-but-distinct Integer instances to putEdge
                        g.putEdge(Integer.valueOf(nodes.get(u)), Integer.valueOf(nodes.get(v)));
                        raw[u][v] = true;
                    }
                }
            }
            MatrixGraph<Integer> mat = new MatrixGraph<>(g);
            ImmutableBiMap<Integer, Integer> map = mat.getNodeMap();
            boolean[][] inputById = new boolean[n][n];
            for (int i = 0; i < n; i++) {
                Integer u = mat.node(i);
                for (int j = 0; j < n; j++) {
                    Integer v = mat.node(j);
                    inputById[i][j] = g.hasEdgeConnecting(u, v);
                    assertEquals(raw[nodes.indexOf(u)][nodes.indexOf(v)], g.hasEdgeConnecting(u, v));
                    assertTrue(mat.nodes().contains(u));
                    assertEquals(u, map.inverse().get(i));
                }
            }
            MatrixGraph<Integer> reach = mat.reachability();
            assertClosureMatches(referenceClosure(inputById), toIndexMatrix(reach));
            assertEquals(reach, new MatrixGraph<>(g, map).reachability());
            MatrixGraph<Integer> copy = MatrixGraph.ofNodes(mat);
            for (EndpointPair<Integer> e : mat.edges()) copy.putEdge(e.source(), e.target());
            assertEquals(mat.edges(), copy.edges());
            assertEquals(mat, copy);
            assertEquals(mat.toString(), copy.toString());
        }
    }

    @Test
    void cyclePresenceControlsTopologicalSortButNotReachability() {
        MutableGraph<Integer> ring = GraphBuilder.directed().allowsSelfLoops(true).build();
        ring.putEdge(1, 2);
        ring.putEdge(2, 3);
        ring.putEdge(3, 1);
        MatrixGraph<Integer> m = new MatrixGraph<>(ring);
        assertTrue(m.hasLoops());
        assertFalse(m.topologicalSort().isPresent());
        MatrixGraph<Integer> r = m.reachability();
        for (int u = 1; u <= 3; u++) for (int v = 1; v <= 3; v++) assertTrue(r.hasEdgeConnecting(u, v));

        MutableGraph<Integer> dag = GraphBuilder.directed().allowsSelfLoops(true).build();
        dag.putEdge(10, 20);
        dag.putEdge(10, 30);
        dag.putEdge(20, 40);
        dag.putEdge(30, 40);
        MatrixGraph<Integer> d = new MatrixGraph<>(dag);
        assertFalse(d.hasLoops());
        List<Integer> order = d.topologicalSort().orElseThrow();
        assertEquals(4, order.size());
        for (int i = 0; i < order.size(); i++) {
            for (int j = i + 1; j < order.size(); j++) {
                assertFalse(d.hasEdgeConnecting(order.get(j), order.get(i)));
            }
        }
        assertTrue(d.topologicalSort().isPresent());
        MatrixGraph<Integer> dagReach = d.reachability();
        assertTrue(dagReach.hasEdgeConnecting(10, 40));
        assertTrue(dagReach.hasEdgeConnecting(10, 10));
        assertFalse(dagReach.hasEdgeConnecting(40, 10));

        MatrixGraph<Integer> empty = new MatrixGraph<>(GraphBuilder.directed().<Integer>build());
        assertEquals(0, empty.size());
        assertEquals(0, empty.nonZeroElements());
        assertTrue(empty.topologicalSort().orElseThrow().isEmpty());
        assertFalse(empty.hasLoops());
        assertEquals(empty, empty.reachability());
    }

    @Test
    void compositionUnionMutationAndGraphContractArePreserved() {
        MutableGraph<String> ga = GraphBuilder.directed().allowsSelfLoops(true).build();
        MutableGraph<String> gb = GraphBuilder.directed().allowsSelfLoops(true).build();
        for (String s : List.of("a", "b", "c", "d")) { ga.addNode(s); gb.addNode(s); }
        ga.putEdge("a", "b");
        ga.putEdge("b", "c");
        ga.putEdge("c", "c"); // self-loop
        gb.putEdge("b", "d");
        gb.putEdge("c", "a");

        MatrixGraph<String> ma = new MatrixGraph<>(ga);
        MatrixGraph<String> mb = new MatrixGraph<>(gb, ma.getNodeMap());
        assertEquals(ma.getNodeMap(), mb.getNodeMap());

        MatrixGraph<String> comp = ma.composition(mb);
        assertEquals(ma.size(), comp.size());
        // Reachable via one edge in ma then one in mb: a->b->d, b->c->a, c->c->a, c->d? (c->c->a yes), b->c? b->c in ma but c->a in mb -> b->a
        assertTrue(comp.hasEdgeConnecting("a", "d"));
        assertTrue(comp.hasEdgeConnecting("b", "a"));
        assertTrue(comp.hasEdgeConnecting("c", "a"));
        assertFalse(comp.hasEdgeConnecting("d", "a"));
        assertEquals(comp.nonZeroElements(), comp.edges().size());

        MatrixGraph<String> uni = ma.union(mb);
        for (EndpointPair<String> e : ma.edges()) assertTrue(uni.hasEdgeConnecting(e));
        for (EndpointPair<String> e : mb.edges()) assertTrue(uni.hasEdgeConnecting(e));

        assertEquals(1, ma.outDegree("b")); // only b->c
        assertEquals(2, ma.inDegree("c"));  // b->c and c->c (self-loop counted once)
        assertEquals(1, ma.outDegree("c")); // c->c
        assertEquals(0, ma.outDegree("d"));

        assertTrue(ma.putEdge("d", "a"));
        assertFalse(ma.putEdge("d", "a"));
        assertEquals(Set.of("a"), ma.successors("d"));
        assertEquals(1, ma.outDegree("d"));
        assertEquals(0, ma.inDegree("d"));
        assertTrue(ma.removeEdge("d", "a"));
        assertFalse(ma.removeEdge("d", "a"));
        assertTrue(ma.hasEdgeConnecting(EndpointPair.ordered("a", "b")));
        assertTrue(ma.isDirected());
        assertTrue(ma.allowsSelfLoops());
        assertNotNull(ma.nodeOrder());
        assertNotNull(ma.incidentEdgeOrder());
        assertThrows(UnimplementedError.class, () -> ma.predecessors("a"));
        // Unimplemented Graph stubs must remain RuntimeExceptions (never fatal JVM Error types).
        assertTrue(RuntimeException.class.isAssignableFrom(UnimplementedError.class));
        assertThrows(UnsupportedOperationException.class, () -> ma.predecessors("a"));
        assertThrows(UnimplementedError.class, () -> ma.adjacentNodes("a"));
        assertThrows(UnimplementedError.class, () -> ma.incidentEdges("a"));
        assertThrows(UnimplementedError.class, () -> ma.degree("a"));
        assertThrows(UnsupportedOperationException.class, () -> ma.addNode("z"));
        assertThrows(UnsupportedOperationException.class, () -> ma.removeNode("a"));

        Set<String> mutableCheck = new HashSet<>(ma.nodes());
        assertEquals(4, mutableCheck.size());
        assertEquals(ma.nodes().size(), new ArrayList<>(ma.getNodeMap().keySet()).size());
        assertTrue(new MatrixGraph<>(ga).equals(ma));
    }
}
