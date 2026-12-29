package checker.PolySI.verifier;

import monosat.Graph;
import monosat.Lit;
import monosat.Solver;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CompositionTest {
    @Test
    void blocksCoverExactlyTheFilteredPairsIncludingSelfLoops() {
        var ids = IntStream.range(0, 67).boxed().collect(Collectors.toList());
        int[][] count = new int[ids.size()][ids.size()];
        Composition.blocks(ids, ids, (i, j) -> i.equals(j) || j % 5 == i % 3, (left, right) -> {
            for (int i : left) for (int j : right) count[i][j]++;
        });
        for (int i : ids) for (int j : ids) {
            assertEquals(i == j || j % 5 == i % 3 ? 1 : 0, count[i][j]);
        }
    }

    @Test
    @Tag("native")
    void compressedGraphMatchesExplicitCyclesForEveryAssignment() {
        try (var solver = new Solver()) {
            var graph = new Graph(solver);
            var nodes = Map.of(0, graph.addNode(), 1, graph.addNode(), 2, graph.addNode());
            var bits = new ArrayList<Lit>();
            for (int i = 0; i < 8; i++) bits.add(new Lit(solver));
            // 0,1 -> 1,2 (parallel predicates and a self-loop), plus 2 -> 0.
            Composition.addBlock(solver, graph, nodes, List.of(0, 1), List.of(1, 2),
                    p -> p == 0 ? bits.subList(0, 2) : List.of(bits.get(2)),
                    s -> s == 1 ? List.of(bits.get(3)) : bits.subList(4, 6));
            Composition.addBlock(solver, graph, nodes, List.of(2), List.of(0),
                    p -> List.of(bits.get(6)), s -> List.of(bits.get(7)));
            solver.assertTrue(graph.acyclic());
            for (int mask = 0; mask < 256; mask++) {
                var assumptions = new ArrayList<Lit>();
                for (int i = 0; i < bits.size(); i++) {
                    var lit = bits.get(i);
                    assumptions.add((mask & (1 << i)) == 0 ? lit.not() : lit);
                }
                boolean selfLoop = (mask & 12) == 12;
                boolean roundTrip = (mask & 3) != 0 && (mask & 48) != 0 && (mask & 192) == 192;
                assertEquals(!selfLoop && !roundTrip, solver.solve(assumptions), "mask=" + mask);
            }
        }
    }
}
