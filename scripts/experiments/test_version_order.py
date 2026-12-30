import itertools
import json
import tempfile
import unittest
from dataclasses import replace
from pathlib import Path

import directed
import version_order as vo
from graph_source import extract_versions
from run import ROOT, load_config
from version_experiment import generate


def example(name):
    return json.loads((ROOT / "examples/plans" / f"version-{name}.json").read_bytes())


def oracle(p):
    """Independent exhaustive search over commit permutations and visible prefixes."""
    feasible = {m: set() for m in (vo.SI, vo.SER, directed.RC)}
    minima = {}
    for seq in itertools.permutations(p.ids):
        if any(seq.index(a) > seq.index(b) for a, b in p.so):
            continue
        chains = tuple(tuple(i for i in seq if i in row) for row in p.writers)
        states = [[0] * len(chains)]
        for i in seq:
            states.append([i if i in row else prev for prev, row in zip(states[-1], chains)])
        cost = sum(states[seq.index(i)][key - 1] != source for i, key, source in p.reads)
        minima[chains] = min(minima.get(chains, cost), cost)
        if not cost:
            feasible[vo.SER].add(chains)
        si = rc = True
        for end, i in enumerate(seq):
            start = max([seq.index(a)+1 for a, b in p.so if b == i] or [0])
            reads = [(k-1, src) for reader, k, src in p.reads if i == reader]
            # SI needs one prefix, including every preceding conflicting write.
            si_start = max([seq.index(t)+1 for row in chains if i in row
                            for t in row[:row.index(i)]] + [start])
            if not any(all(state[k] == src for k, src in reads) for state in states[si_start:end + 1]):
                si = False
            for k, src in reads:
                while start <= end and states[start][k] != src:
                    start += 1
                if start > end:
                    rc = False
                    break
        if si:
            feasible[vo.SI].add(chains)
        if rc:
            feasible[directed.RC].add(chains)
    return feasible, minima


class VersionTest(unittest.TestCase):
    def test_commit_prefix_oracle(self):
        for writers in ([[1, 3], [2, 4]], [[1, 2, 3], [3, 4]], [[1, 3], [1, 3]]):
            slots = [(1, 1), (2, 2), (3, 2), (3, 1), (4, 1)]
            choices = [[0] + [t for t in writers[k-1] if t != i] for i, k in slots]
            for sources in itertools.product(*choices):
                p = vo.parse(dict(sessions=[[1, 2], [3, 4]], writers=writers, ww=[],
                                  reads=[[i, k, src] for (i, k), src in zip(slots, sources)]))
                feasible, minima = oracle(p)
                for model, answers in feasible.items():
                    actual = {v for v in vo.orders(p, False) if not vo.solve(p, v, model)[1]}
                    self.assertEqual(answers, actual, (model, p))
                for v, expected in minima.items():
                    cost, seq, serial = vo.nearest(p, v)
                    self.assertEqual(expected, cost)
                    self.assertFalse(vo.solve(serial, v, vo.SER)[1])
                    self.assertTrue(all(seq.index(a) < seq.index(b) for a, b in p.so))

    def test_session_order_alone_changes_verdict(self):
        a, b = (vo.parse(example(name)) for name in ("session", "independent"))
        self.assertEqual(replace(a, sessions=b.sessions), b)
        for model in (vo.SI, vo.SER):
            self.assertEqual("reject", vo.predictions(a)[model]["expected"])
            self.assertEqual("accept", vo.predictions(b)[model]["expected"])
        with self.assertRaisesRegex(ValueError, "No feasible"):
            vo.feasible(a, directed.RR)
        self.assertEqual(vo.feasible(a, directed.RC), vo.feasible(b, directed.RC))

    def test_fixed_ww_not_assumed_in_history(self):
        p = vo.parse(example("alternate"))
        versions, = vo.feasible(p, directed.RC)
        self.assertEqual((3, 1), versions[0])
        for model in (vo.SER, vo.SI):
            self.assertTrue(vo.solve(p, versions, model)[1])
            self.assertEqual("accept", vo.predictions(p)[model]["expected"])
        self.assertEqual(1, vo.nearest(p, versions)[0])
        with self.assertRaisesRegex(ValueError, "No feasible"):
            vo.feasible(p, directed.RR)

    def test_capture_matrix_and_tampering(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "matrix"
            doc = example("skew")
            summary = generate(doc, root, "image", directed.RR, ["PolySER"], 4, 1)
            self.assertEqual(2, summary["selected"])
            config = load_config(root / "experiment.yaml")
            self.assertEqual(["reject", "accept", "reject"], [c["expected"] for c in config["cases"]])
            plan = json.loads((root / "plan.json").read_bytes())
            gates = json.loads((root / "directed.json").read_bytes())
            with self.assertRaisesRegex(ValueError, "schedule"):
                vo.identify(doc, plan, gates, config["cases"][-1])
            for case in config["cases"]:
                for gate in json.loads(Path(case["schedule"]).read_bytes()):
                    self.assertNotEqual((gate["after_txn"]-1)//2, (gate["before_txn"]-1)//2)
            (root / "constraints.json").write_text("{}")
            with self.assertRaisesRegex(ValueError, "Changed delivery input"):
                load_config(root / "experiment.yaml")

    def test_invalid_and_impossible(self):
        for bad in (dict(sessions=[[1], [2, 3]]), dict(writers=[[1, 1]]),
                    dict(reads=[[1, 1, 1]]), dict(ww=[[1, 3, 2]]), dict(reads=[[True, 1, 0]]),
                    dict(writers=[[1, 2, 3, 4]] * 4)):
            with self.assertRaises(ValueError):
                vo.parse(dict(example("lost"), **bad))
        p = vo.parse(dict(example("lost"), ww=[[1, 1, 3], [1, 3, 1]]))
        with self.assertRaisesRegex(ValueError, "contradictory"):
            vo.feasible(p, directed.RC)

    def test_per_key_orders_must_agree_on_commits(self):
        p = vo.parse(dict(sessions=[[1, 2], [3, 4]], writers=[[1, 3]] * 12,
                          reads=[[1, 1, 0], [3, 1, 0]], ww=[]))
        self.assertEqual(2, len(vo.feasible(p, directed.RC)))
        for proof in vo.predictions(p).values():
            self.assertEqual(("reject", 4096), (proof["expected"], proof["checked"]))

    def test_repeated_read_requires_a_new_statement_snapshot(self):
        p = vo.parse(dict(sessions=[[1, 2], [3, 4]], writers=[[2, 3]],
                          reads=[[1, 1, 0], [1, 1, 3]], ww=[]))
        self.assertEqual((((3, 2),),), vo.feasible(p, directed.RC))
        with self.assertRaisesRegex(ValueError, "No feasible"):
            vo.feasible(p, directed.RR)
        with self.assertRaisesRegex(ValueError, "No feasible"):
            vo.feasible(replace(p, reads=tuple(reversed(p.reads))), directed.RC)

    def test_text_preserves_session_order_not_version_order(self):
        data = b"w(7,0,0,0)\nw(7,99,3,70)\nr(7,99,3,15)\nw(7,7,9,82)\nr(7,7,9,55)\n"
        result = extract_versions(data)
        self.assertEqual([70, 15, 82, 55], result["transactions"])
        self.assertEqual([[2, 1, 1], [4, 1, 3]], result["graph"]["reads"])
        self.assertEqual([], result["graph"]["ww"])
        with self.assertRaisesRegex(ValueError, "Interleaved"):
            extract_versions(data + b"r(7,99,3,70)\n")
