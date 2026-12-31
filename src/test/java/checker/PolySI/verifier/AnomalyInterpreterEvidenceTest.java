package checker.PolySI.verifier;

import checker.PolySI.graph.Edge;
import checker.PolySI.graph.EdgeType;
import checker.PolySI.verifier.SIConstraint;
import checker.PolySI.verifier.SIEdge;
import checker.Checker;
import checker.IsolationLevel;
import checker.result.CheckerResult;
import checker.result.CheckerRunner;
import checker.result.CheckerStatus;
import com.google.common.graph.EndpointPair;
import history.History;
import history.Operation;
import history.Session;
import history.Transaction;
import org.apache.commons.lang3.tuple.Pair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class AnomalyInterpreterEvidenceTest {
    @TempDir
    Path tempDir;

    private static Pair<Collection<Pair<EndpointPair<Transaction<Long, Long>>, Collection<Edge<Long>>>>, Collection<SIConstraint<Long, Long>>>
            sampleConflicts(List<Transaction<Long, Long>> txns) {
        Transaction<Long, Long> t1 = txns.get(0), t2 = txns.get(1), t3 = txns.get(2), t4 = txns.get(3), t5 = txns.get(4);
        List<Pair<EndpointPair<Transaction<Long, Long>>, Collection<Edge<Long>>>> left = new ArrayList<>();
        left.add(Pair.of(EndpointPair.ordered(t1, t2), List.of(new Edge<>(EdgeType.WR, 100L))));
        left.add(Pair.of(EndpointPair.ordered(t2, t3), List.of(new Edge<>(EdgeType.WR, 101L))));

        List<SIConstraint<Long, Long>> right = new ArrayList<>();
        right.add(new SIConstraint<>(
                List.of(new SIEdge<>(t3, t1, EdgeType.WW, 201L)),
                List.of(new SIEdge<>(t4, t5, EdgeType.WW, 202L), new SIEdge<>(t5, t4, EdgeType.WW, 202L)),
                t3, t1, 201));
        right.add(new SIConstraint<>(
                List.of(new SIEdge<>(t2, t4, EdgeType.WW, 203L)),
                List.of(new SIEdge<>(t4, t2, EdgeType.WW, 204L)),
                t2, t4, 202));
        right.add(new SIConstraint<>(
                List.of(new SIEdge<>(t3, t4, EdgeType.WW, 205L)),
                List.of(new SIEdge<>(t4, t3, EdgeType.WW, 206L)),
                t3, t4, 203));
        return Pair.of(left, right);
    }

    private static List<Transaction<Long, Long>> sampleTransactions() {
        History<Long, Long> history = new History<>();
        Session<Long, Long> s1 = history.addSession(11L);
        Session<Long, Long> s2 = history.addSession(12L);
        Transaction<Long, Long> t1 = history.addTransaction(s1, 1L);
        Transaction<Long, Long> t2 = history.addTransaction(s2, 2L);
        Transaction<Long, Long> t3 = history.addTransaction(s1, 3L);
        Transaction<Long, Long> t4 = history.addTransaction(s2, 4L);
        Transaction<Long, Long> t5 = history.addTransaction(s1, 5L);
        history.addOperation(t1, Operation.Type.WRITE, 100L, 1001L);
        history.addOperation(t1, Operation.Type.WRITE, 201L, 1L);
        history.addOperation(t2, Operation.Type.READ, 100L, 1001L);
        history.addOperation(t2, Operation.Type.WRITE, 101L, 1002L);
        history.addOperation(t2, Operation.Type.WRITE, 203L, 2L);
        history.addOperation(t3, Operation.Type.READ, 101L, 1002L);
        history.addOperation(t3, Operation.Type.WRITE, 201L, 10L);
        history.addOperation(t3, Operation.Type.WRITE, 205L, 3L);
        history.addOperation(t4, Operation.Type.WRITE, 203L, 30L);
        history.addOperation(t4, Operation.Type.WRITE, 202L, 4L);
        history.addOperation(t5, Operation.Type.WRITE, 202L, 40L);
        return List.of(t1, t2, t3, t4, t5);
    }

    private static Pair<Collection<Pair<EndpointPair<Transaction<Long, Long>>, Collection<Edge<Long>>>>, Collection<SIConstraint<Long, Long>>>
            shuffledCopy(
                    Pair<Collection<Pair<EndpointPair<Transaction<Long, Long>>, Collection<Edge<Long>>>>, Collection<SIConstraint<Long, Long>>> input,
                    long seed) {
        Random random = new Random(seed);
        List<Pair<EndpointPair<Transaction<Long, Long>>, Collection<Edge<Long>>>> left = new ArrayList<>();
        for (var entry : input.getLeft()) {
            List<Edge<Long>> edges = new ArrayList<>(entry.getRight());
            Collections.shuffle(edges, random);
            left.add(Pair.of(entry.getLeft(), edges));
        }
        Collections.shuffle(left, random);

        List<SIConstraint<Long, Long>> right = new ArrayList<>();
        for (var c : input.getRight()) {
            List<SIEdge<Long, Long>> e1 = new ArrayList<>(c.getEdges1());
            List<SIEdge<Long, Long>> e2 = new ArrayList<>(c.getEdges2());
            Collections.shuffle(e1, random);
            Collections.shuffle(e2, random);
            right.add(new SIConstraint<>(e1, e2, c.getWriteTransaction1(), c.getWriteTransaction2(), c.getId()));
        }
        Collections.shuffle(right, random);
        return Pair.of(left, right);
    }

    @Test
    void explanationIsByteForByteDeterministicAcrossShuffledInputOrders() {
        var txns = sampleTransactions();
        var baseline = AnomalyInterpreter.interpretConflictsEvidence(sampleConflicts(txns));
        assertFalse(baseline.isEmpty(), "expected a valid counterexample DOT from cyclic evidence");
        assertTrue(baseline.contains("digraph") && baseline.contains("in_cycle=true"), baseline);

        for (int trial = 0; trial < 60; trial++) {
            var shuffled = shuffledCopy(sampleConflicts(txns), 9000L + trial);
            String dot = AnomalyInterpreter.interpretConflictsEvidence(shuffled);
            assertEquals(baseline, dot, "explanation DOT must not depend on input collection iteration order");
        }
    }

    @Test
    void acyclicOrEmptyEvidenceNeverProducesMisleadingDot() {
        var txns = sampleTransactions();
        List<Pair<EndpointPair<Transaction<Long, Long>>, Collection<Edge<Long>>>> chain = new ArrayList<>();
        chain.add(Pair.of(EndpointPair.ordered(txns.get(0), txns.get(1)), List.of(new Edge<>(EdgeType.WR, 1L))));
        chain.add(Pair.of(EndpointPair.ordered(txns.get(1), txns.get(2)), List.of(new Edge<>(EdgeType.WR, 2L))));
        String acyclicDot = AnomalyInterpreter.interpretConflictsEvidence(Pair.of(chain, List.of()));
        assertEquals("", acyclicDot, "acyclic evidence must not yield a misleading non-empty DOT");
        assertEquals("", AnomalyInterpreter.interpretConflictsEvidence(Pair.of(List.of(), List.of())));
        assertEquals("", AnomalyInterpreter.interpretConflictsEvidence(null));
    }

    private Checker<Object, Object> dotWritingChecker(String payload) {
        return new Checker<Object, Object>() {
            @Override public boolean verify(History<Object, Object> history) { return false; }
            @Override public void outputDotFile(String path) {
                try {
                    Files.writeString(Path.of(path), payload);
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
            }
            @Override public Map<String, Long> getProfileInfo() { return Map.of(); }
        };
    }

    @Test
    void nonEmptyInvalidDotIsRemovedAndRejectKeepsReason() {
        for (String garbage : List.of("not dot at all", "digraph {\n}\n", "digraph {\n  // no statements\n  ;\n}")) {
            Path dir = tempDir.resolve("bad-" + Math.abs(garbage.hashCode()));
            assertDoesNotThrow(() -> Files.createDirectories(dir));
            var result = new CheckerResult();
            result.setStatus(CheckerStatus.REJECT);
            result.setCounterexampleFormat("dot");

            String ref = CheckerRunner.archiveCounterexample(result, dotWritingChecker(garbage), dir);
            assertNull(ref);
            assertNull(result.getCounterexampleRef());
            assertEquals(CheckerStatus.REJECT, result.getStatus(), "counterexample failure must never erase a reject verdict");
            assertNotNull(result.getCounterexampleNote());
            assertTrue(result.getCounterexampleNote().contains("DOT"), result.getCounterexampleNote());
            assertFalse(Files.exists(dir.resolve("conflict.dot")), "invalid DOT must be removed so it cannot be shown");
        }
    }

    @Test
    void validSingleNodeAndCycleDotsAreStillArchived() {
        for (String good : List.of("digraph {\n\"Transaction(id=0)\" [ops=\"write\"];\n}\n",
                "digraph Anomaly {\n\"Transaction(id=1)\" -> \"Transaction(id=2)\" [label=\"WW 1\", in_cycle=true];\n}\n")) {
            Path dir = tempDir.resolve("good-" + Math.abs(good.hashCode()));
            assertDoesNotThrow(() -> Files.createDirectories(dir));
            var result = new CheckerResult();
            result.setStatus(CheckerStatus.REJECT);
            result.setCounterexampleFormat("dot");
            assertEquals("conflict.dot", CheckerRunner.archiveCounterexample(result, dotWritingChecker(good), dir));
            assertEquals("conflict.dot", result.getCounterexampleRef());
        }
    }
}