import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from reproduction import observation, summarize
from witnesses import canonical_cycle as parse_dot, group


def graph(edges):
    return "digraph Anomaly {\n" + edges + "}\n"


def canonical_cycle(edges):
    return parse_dot(graph(edges))


def edge(a, b, label):
    return (f'"Transaction(id={a})" -> "Transaction(id={b})" '
            f'[id="edge" label="{label}\\n" relate_to="" in_cycle=true];\n')


class WitnessTest(unittest.TestCase):
    def test_rotation_renaming_order_and_unmarked_context(self):
        first = edge(1, 2, r"WR 3\nSO") + edge(2, 3, "RW 3") + edge(3, 1, "WW 7")
        other = edge(8, 4, "RW 7") + edge(6, 8, r"SO\nWR 7") + edge(4, 6, "WW 2")
        context = edge(3, 2, "WW 1").replace("true", "false")
        self.assertEqual(canonical_cycle(first), canonical_cycle(context + other))

    def test_direction_key_equality_and_multiplicity(self):
        base = canonical_cycle(edge(1, 2, "WR 1") + edge(2, 3, "RW 1") + edge(3, 1, "SO"))
        for a, b in [("RW 1", "WR 1"), ("WR 1", "RW 2"), (r"WR 1\nWR 1", "RW 1")]:
            self.assertNotEqual(base, canonical_cycle(edge(1, 2, a) + edge(2, 3, b) + edge(3, 1, "SO")))

    def test_incomplete_or_ambiguous_graphs(self):
        cycle = edge(1, 2, "SO") + edge(2, 1, "WR 3")
        for dot in ["", edge(1, 2, "SO"), cycle + edge(1, 3, "SO"), cycle + edge(3, 3, "SO"),
                    cycle.replace("WR", "OTHER"), cycle.replace('label=', 'color=')]:
            with self.assertRaises(ValueError):
                canonical_cycle(dot)

    def test_group_preserves_paths_and_raw_hashes(self):
        with tempfile.TemporaryDirectory() as tmp:
            a, b, c = [Path(tmp) / name for name in "abc"]
            a.write_text(graph(edge(1, 1, "WR 1")))
            b.write_text(graph(edge(2, 2, "WR 2")))
            c.write_text(graph(edge(1, 1, "WR 1")).rstrip("}\n"))
            result = group([b, a, c, a])
            self.assertEqual(1, len(result["groups"]))
            sources = next(iter(result["groups"].values()))["sources"]
            self.assertEqual([str(a), str(b)], [s["path"] for s in sources])
            self.assertNotEqual(sources[0]["sha256"], sources[1]["sha256"])
            self.assertEqual(str(c), result["unsupported"][0]["path"])

    def test_capture_counts_not_checker_counts(self):
        base = dict(trace="a", candidate="x", history="h", verdict="reject")
        trials = [dict(base, trace="b"), dict(base, trace="c", candidate=None),
                  dict(base, trace="d", candidate=None, verdict="accept", history="j")]
        stats = summarize(base, trials)
        self.assertEqual((3, 2, 1, 1, 2), tuple(stats[k] for k in (
            "captures", "rejects", "same_candidate", "unresolved_rejects", "same_history")))
        with self.assertRaisesRegex(ValueError, "Repeated"):
            summarize(base, trials + [base])

    def test_contradictory_witnesses_do_not_count_as_match(self):
        jobs = [dict(id=str(i), checker="PolySI", case="rc", repeat=i) for i in (1, 2)]
        case = dict(sha256="h", evidence={"captures/rc/trace.jsonl": "t"})
        checks = {("rc", "PolySI", i): ("parsed", "reject") for i in (1, 2)}
        check = dict(counterexample_ref="conflict.dot", counterexample_format="dot")
        with patch("reproduction.load", return_value={"checker_results": [check]}), \
                patch("reproduction.witness_path"), \
                patch("reproduction.evidence", side_effect=[dict(candidate="x"), dict(candidate="y")]):
            sample = observation(Path("."), (dict(jobs=jobs), {}, dict(rc=case), checks), "rc")
        self.assertIsNone(sample["candidate"])
        self.assertEqual(2, len(sample["samples"]))
