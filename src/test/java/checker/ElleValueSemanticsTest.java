package checker;

import checker.C4.C4;
import checker.C4.taps.TAP;
import checker.PolySI.graph.Edge;
import checker.PolySI.graph.EdgeType;
import checker.PolySI.graph.KnownGraph;
import checker.PolySI.verifier.Utils;
import config.Config;
import history.History;
import history.Transaction;
import history.loader.ElleHistoryLoader;
import history.loader.ElleHistoryLoader.ElleValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;

class ElleValueSemanticsTest {
    @TempDir
    Path tempDir;

    private static History<Integer, ElleValue> load(String edn) throws Exception {
        Path p = Files.createTempFile("elle-sem", ".edn");
        Files.writeString(p, edn);
        try {
            return new ElleHistoryLoader().loadHistory(p.toString());
        } finally {
            Files.deleteIfExists(p);
        }
    }

    private static Properties c4Props(String isolation) {
        Properties p = new Properties();
        p.setProperty(Config.CHECKER_ISOLATION, isolation);
        p.setProperty(Config.HISTORY_TYPE, "elle");
        return p;
    }

    private static String runC4(String isolation, History<Integer, ElleValue> history) {
        C4<Integer, ElleValue> c4 = new C4<>(c4Props(isolation));
        boolean ok = c4.verify(history);
        return ok + "|" + new TreeMap<>(c4.getTapCount());
    }

    @Test
    void elleValueEqualsAndHashCodeCompareBothLastElementAndFullList() {
        var a1 = new ElleValue(2, List.of(1, 2));
        var a2 = new ElleValue(2, new ArrayList<>(List.of(1, 2)));
        assertEquals(a1, a2);
        assertEquals(a1.hashCode(), a2.hashCode());

        assertNotEquals(new ElleValue(2, List.of(1, 2)), new ElleValue(2, List.of(9, 2)),
                "same lastElement with different full list must not be equal");
        assertNotEquals(new ElleValue(2, List.of(1, 2)), new ElleValue(2, null));
        assertNotEquals(new ElleValue(null, List.of()), new ElleValue(null, null),
                "empty list [] must be distinguishable from null list");
        assertNotEquals(new ElleValue(5, List.of(5)), new ElleValue(5, null));

        assertEquals(new ElleValue(5, null), new ElleValue(5, null));
        assertEquals(new ElleValue(null, List.of()), new ElleValue(null, new ArrayList<>()));
        assertEquals(1, new HashSet<>(List.of(new ElleValue(2, List.of(1, 2)), a2)).size());
    }

    @Test
    void c4ListAndInternalConsistencyMatchPreChangeRecordedBaseline() throws Exception {
        Path repo = Path.of("benchmarks/regression");
        Path listAppend = repo.resolve("elle-list-append-accept/history.edn");
        Path internalRead = repo.resolve("elle-internal-read-reject/history.edn");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.exists(listAppend) && Files.exists(internalRead),
                "repository regression fixtures must be present");

        Map<String, String> edns = new TreeMap<>();
        Map<String, String[]> expected = new TreeMap<>();
        // Columns: ICfail, C4-RC, C4-RR, C4-Causal (recorded on pre-P0.3 commit 59fc4ac).
        edns.put("empty-list", "{:index 1, :type :ok, :process 0, :value [ [:append 1 10]]}\n"
                + "{:index 2, :type :ok, :process 1, :value [ [:r 1 []] ]}\n");
        expected.put("empty-list", new String[]{"false", "true|{}", "true|{}", "true|{}"});

        edns.put("nil-read", "{:index 1, :type :ok, :process 0, :value [ [:append 1 10]]}\n"
                + "{:index 2, :type :ok, :process 1, :value [ [:r 1 nil] ]}\n");
        expected.put("nil-read", new String[]{"false", "true|{}", "true|{}", "true|{}"});

        edns.put("same-last-diff-list", "{:index 1, :type :ok, :process 0, :value [ [:append 1 1] [:append 1 2]]}\n"
                + "{:index 2, :type :ok, :process 1, :value [ [:r 1 [2]] ]}\n");
        expected.put("same-last-diff-list", new String[]{"false", "true|{}", "true|{}", "true|{}"});

        edns.put("own-write", "{:index 1, :type :ok, :process 0, :value [ [:append 1 5] [:r 1 [5]] ]}\n");
        expected.put("own-write", new String[]{"false", "true|{}", "true|{}", "true|{}"});

        edns.put("own-write-2", "{:index 1, :type :ok, :process 0, :value [ [:append 1 5]]}\n"
                + "{:index 2, :type :ok, :process 0, :value [ [:append 1 6] [:r 1 [5 6]] ]}\n");
        expected.put("own-write-2", new String[]{"false", "true|{}", "true|{}", "true|{}"});

        edns.put("with-abort", "{:index 1, :type :ok, :process 7, :value [ [:append 1 10] [:append 2 20]]}\n"
                + "{:index 2, :type :fail, :process 7, :value [ [:append 1 99]]}\n"
                + "{:index 3, :type :ok, :process 42, :value [ [:r 1 [10]] [:r 2 [20]] ]}\n");
        expected.put("with-abort", new String[]{"false", "true|{}", "true|{}", "true|{}"});

        edns.put("list-parity-repo", Files.readString(listAppend));
        expected.put("list-parity-repo", new String[]{"false", "true|{}", "true|{}", "true|{}"});

        edns.put("internal-read-repo", Files.readString(internalRead));
        expected.put("internal-read-repo", new String[]{"true", "false|{TAP-d=1}", "true|{}", "false|{TAP-d=1}"});

        for (Map.Entry<String, String[]> entry : expected.entrySet()) {
            String name = entry.getKey();
            History<Integer, ElleValue> h = load(edns.get(name));
            String icFail = String.valueOf(Utils.verifyInternalConsistency(h.withElleInitialization()) != null);
            assertEquals(entry.getValue()[0], icFail, name + " internal consistency");
            assertEquals(entry.getValue()[1], runC4("READ_COMMITTED", h), name + " C4-RC");
            assertEquals(entry.getValue()[2], runC4("REPEATABLE_READ", h), name + " C4-RR");
            assertEquals(entry.getValue()[3], runC4("CAUSAL_CONSISTENCY", h), name + " C4-Causal");
        }
    }

    @Test
    void c4ListAbortedReadAndKnownGraphUseScalarKeysWithListObservations() throws Exception {
        String edn = "{:index 1, :type :fail, :process 0, :value [ [:append 5 42]]}\n"
                + "{:index 2, :type :ok, :process 1, :value [ [:r 5 [42]] ]}\n";
        History<Integer, ElleValue> h = load(edn);
        C4<Integer, ElleValue> c4 = new C4<>(c4Props("READ_COMMITTED"));
        assertFalse(c4.verify(h), "reading an aborted write by its last element must trigger AbortedRead");
        assertTrue(c4.getTapCount().getOrDefault(TAP.AbortedRead.getCode(), 0) > 0,
                () -> "expected TAP-b (AbortedRead), got " + c4.getTapCount());
        assertEquals(0, c4.getTapCount().getOrDefault(TAP.ThinAirRead.getCode(), 0),
                "aborted write matched by scalar value must not be misclassified as ThinAirRead");

        History<Integer, ElleValue> h2 = load("{:index 1, :type :ok, :process 0, :value [ [:r 5 [99]] ]}\n");
        h2.addAbortedWrite(5, new ElleValue(42, null));
        C4<Integer, ElleValue> c4b = new C4<>(c4Props("READ_COMMITTED"));
        c4b.verify(h2);
        assertEquals(0, c4b.getTapCount().getOrDefault(TAP.AbortedRead.getCode(), 0),
                "must not match an aborted write whose value differs from read lastElement");

        History<Integer, ElleValue> g = load(String.join("\n",
                "{:index 1, :type :ok, :process 1, :value [ [:append 1 10]]}",
                "{:index 2, :type :ok, :process 2, :value [ [:append 1 20]]}",
                "{:index 3, :type :ok, :process 3, :value [ [:r 1 [10 20]] ]}"));
        var initHistory = g.withElleInitialization();
        KnownGraph<Integer, ElleValue> known = new KnownGraph<>(initHistory, true);
        var txnById = new java.util.HashMap<Long, Transaction<Integer, ElleValue>>();
        for (var t : initHistory.getTransactions().values()) {
            txnById.put(t.getId(), t);
        }
        Transaction<Integer, ElleValue> write10 = txnById.get(0L);
        Transaction<Integer, ElleValue> write20 = txnById.get(1L);
        Transaction<Integer, ElleValue> read = txnById.get(2L);
        assertNotNull(write10);
        assertNotNull(write20);
        assertNotNull(read);

        assertTrue(hasEdge(known.getKnownGraphA(), write20, read, EdgeType.WR),
                "KnownGraph must record WR edge from writer of lastElement 20 to reader");
        assertTrue(hasEdge(known.getKnownGraphA(), write10, write20, EdgeType.WW),
                "KnownGraph must preserve WW list-order edge write(10) -> write(20)");
    }

    private static boolean hasEdge(com.google.common.graph.MutableValueGraph<Transaction<Integer, ElleValue>,
            Collection<Edge<Integer>>> graph, Transaction<Integer, ElleValue> from,
            Transaction<Integer, ElleValue> to, EdgeType type) {
        Collection<Edge<Integer>> edges = graph.edgeValue(from, to).orElse(null);
        return edges != null && edges.stream().anyMatch(e -> e.getType() == type);
    }
}
