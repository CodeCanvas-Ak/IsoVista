import itertools
import json
import tempfile
import unittest
from collections import Counter
from graphlib import TopologicalSorter
from pathlib import Path

import dependency_graph as graph
import directed
from graph_source import extract
from graph_report import reconstruct
from run import ROOT, load_config


def example(name):
    return json.loads((ROOT / "examples/plans" / f"graph-{name}.json").read_bytes())


def possible_snapshot(edges, sequence):
    # Independent oracle: choose a committed prefix before each transaction's
    # own commit. The prefix must include exactly its observed writers.
    for reader in sequence:
        reads = [e for e in edges if e.reader == reader]
        if not any(all((e.writer in sequence[:end]) == (e.kind == "WR") for e in reads)
                   for end in range(sequence.index(reader) + 1)):
            return False
    return True


def simulate(plan, gates, level):
    graph_order = TopologicalSorter()
    ops = {}
    for session in plan["sessions"]:
        i = session["id"]
        prev = None
        for pos, op in enumerate(session["transactions"][0]["operations"], 1):
            graph_order.add((i, pos), prev)
            ops[i, pos] = op
            prev = (i, pos)
        graph_order.add((i, 0), prev)
    waits = set()
    for gate in gates:
        source = gate["after_txn"], gate["after_op"]
        target = gate["before_txn"], gate["before_op"]
        if (source[0] == target[0] or target in waits or target not in ops
                or (source[1] and ops[source]["type"] != "READ")):
            raise AssertionError(gate)
        graph_order.add(target, source)
        waits.add(target)
    reads, snapshots, pending, committed = {}, {}, {}, Counter()
    for slot in graph_order.static_order():
        if not slot:
            continue
        i, pos = slot
        if not pos:
            committed.update(pending.pop(i, {}))
            continue
        if pos == 1:
            snapshots[i] = committed.copy() if level == directed.RR else committed
        op = ops[slot]
        if op["type"] == "READ":
            reads[slot] = snapshots[i][op["key"]]
        else:
            pending.setdefault(i, {})[op["key"]] = op["value"]
    return reads


class GraphTest(unittest.TestCase):
    def test_all_three_transaction_graphs_against_permutations(self):
        choices = [graph.Edge(kind, a, b) for kind in ("RW", "WR")
                   for a, b in itertools.permutations(range(1, 4), 2)]
        permutations = list(itertools.permutations(range(1, 4)))
        for mask in range(1, 1 << len(choices)):
            edges = tuple(e for i, e in enumerate(choices) if mask & (1 << i))
            proofs = graph.analyze(3, edges)
            costs = {seq: sum(seq.index(e.source) > seq.index(e.target) for e in edges) for seq in permutations}
            sequence, cost = graph.nearest_serial(3, edges)
            self.assertEqual((min(costs.values()), costs[sequence]), (cost, cost))
            self.assertEqual(bool(cost), bool(proofs[graph.SER]["cycle"]))
            feasible = any(possible_snapshot(edges, seq) for seq in permutations)
            self.assertEqual(feasible, proofs[graph.SI]["expected"] == "accept", edges)

    def test_schedule_matches_real_read_slots(self):
        for name, level in (("split", directed.RC), ("diamond", directed.RR), ("diamond", directed.RC)):
            n, edges = graph.parse(example(name))
            plan = graph.compile_plan(n, edges)
            self.assertEqual((n, edges), graph.recover(plan))
            for role, actual, gates in graph.variants(n, edges, level, True):
                self.assertIsNotNone(gates)
                proofs, reads = graph.identify(plan, gates, level, role)
                self.assertEqual(graph.analyze(n, actual), proofs)
                self.assertEqual(reads, simulate(plan, gates, level))
                with self.assertRaisesRegex(ValueError, "schedule"):
                    graph.identify(plan, gates[:-1], level, role)
            plan["instanceId"] = "changed"
            with self.assertRaisesRegex(ValueError, "operations"):
                graph.recover(plan)

    def test_impossible_targets_and_infeasible_flip(self):
        with self.assertRaisesRegex(ValueError, "Impossible"):
            graph.schedule(*graph.parse(example("split")), directed.RR)
        n, edges = graph.parse(dict(sessions=2, edges=[["WR", 1, 2], ["WR", 2, 1]]))
        with self.assertRaisesRegex(ValueError, "Impossible"):
            graph.schedule(n, edges, directed.RC)
        n, edges = graph.parse(dict(sessions=2, edges=[["RW", 1, 2], ["WR", 1, 2]]))
        matrix = list(graph.variants(n, edges, directed.RC, True))
        self.assertIsNone(matrix[-2][2])
        self.assertIsNotNone(matrix[-1][2])
        with self.assertRaisesRegex(ValueError, "RC or RR"):
            graph.schedule(n, edges, directed.SER)

    def test_generated_experiment_validates_pins_and_expectations(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "input"
            summary = graph.generate(example("split"), root, "image", directed.RC, ["PolySI"], True)
            self.assertEqual(2, summary["minimum_changed_reads"])
            path = root / "experiment.yaml"
            config = load_config(path)
            self.assertEqual(8, len(config["cases"]))
            path.write_text(path.read_text().replace("expected: reject", "expected: accept", 1))
            with self.assertRaisesRegex(ValueError, "Expected reject"):
                load_config(path)

    def test_history_extraction_and_rejection_boundaries(self):
        source = b"w(7,0,0,0)\nw(8,0,0,0)\nr(7,0,1,42)\nw(7,9,2,77)\nr(7,9,1,42)\n"
        result = extract(source)
        self.assertEqual([42, 77], result["transactions"])
        self.assertEqual([["RW", 1, 2], ["WR", 2, 1]], result["graph"]["edges"])
        self.assertEqual([1, 4], [row["source_line"] for row in result["evidence"]])
        for extra in (b"w(7,5,2,77)", b"r(7,9,1,42)", b"w(8,1,1,55)", b"r(7,8,1,42)"):
            with self.assertRaises(ValueError):
                extract(source + extra)
        with self.assertRaises(ValueError):
            reconstruct(({}, {}), 2)

    def test_invalid_edges(self):
        for row in (["WW", 1, 2], ["RW", True, 2], ["RW", 1, 1], ["RW", 1, 4], [], None):
            with self.assertRaises(ValueError):
                graph.parse(dict(sessions=3, edges=[row]))
        with self.assertRaisesRegex(ValueError, "Duplicate"):
            graph.parse(dict(sessions=2, edges=[["RW", 1, 2]] * 2))
