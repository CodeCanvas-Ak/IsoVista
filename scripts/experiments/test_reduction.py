import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from reduce import SIGNATURE, TextHistory, reduce_history, shrink, signature


HISTORY = b"w(1,0,0,0)\nw(2,0,0,0)\nr(1,0,1,1)\nw(2,1,1,1)\nr(2,1,2,2)\nw(1,1,2,2)\nr(1,1,3,3)\n"
EDGE = '"Transaction(id={})" -> "Transaction(id={})" [label="RW 2" in_cycle=true];\n'


class ReductionTest(unittest.TestCase):
    def test_removing_a_writer_removes_dependent_transactions_transitively(self):
        history = TextHistory(HISTORY)
        kept = set(range(len(history.lines)))
        reduced = history.remove(kept, {2, 3}, True)
        self.assertEqual(b"w(1,0,0,0)\n", history.render(reduced))
        self.assertEqual(HISTORY, history.render(kept))

    def test_operation_removal_preserves_remaining_writer_and_initialization(self):
        history = TextHistory(HISTORY)
        kept = set(range(len(history.lines)))
        reduced = history.remove(kept, {3}, False)
        self.assertEqual(b"w(1,0,0,0)\nr(1,0,1,1)\nw(1,1,2,2)\nr(1,1,3,3)\n", history.render(reduced))
        self.assertEqual({0, 2, 5, 6}, reduced)

    def test_invalid_or_ambiguous_inputs_fail_before_search(self):
        for payload, message in (
            (b"r(1,0,0,0)\n", "initialization"),
            (b"w(1,0,0,0)\nw(1,0,1,1)\n", "duplicate write"),
            (b"w(1,0,0,0)\nr(1,1,1,1)\n", "no committed source"),
            (b"w(1,0,0,0)\nw(1,1,1,-1)\n", "committed text operation"),
            (b"w(1,0,0,0)\nr(1,0,1,1)\nw(1,1,2,1)\n", "multiple sessions"),
            (b"w(1,0,0,0)\nr(1,1,1,1)\nw(1,1,1,1)\n", "precedes its own transaction's source write"),
        ):
            with self.subTest(message=message), self.assertRaisesRegex(ValueError, message):
                TextHistory(payload)

    def test_only_a_closed_marked_cycle_counts_as_a_witness(self):
        with tempfile.TemporaryDirectory() as temp:
            dot = Path(temp) / "conflict.dot"
            self.assertIsNone(signature(dot))
            dot.write_text("digraph {\n" + EDGE.format(1, 2) + "}", encoding="utf-8")
            self.assertIsNone(signature(dot))
            dot.write_text("digraph {\n" + EDGE.format(1, 2) + EDGE.format(2, 1) + "}", encoding="utf-8")
            self.assertEqual(SIGNATURE, signature(dot))

    def test_search_stops_and_preserves_irreducible_history(self):
        path = Path("benchmarks/reduction/si-mutual-wr.txt")
        history = TextHistory(path.read_bytes())
        original = set(range(len(history.lines)))
        kept, attempts = shrink(history, original, True, 2, lambda candidate: False)
        self.assertEqual(original, kept)
        self.assertEqual(2, attempts)
        self.assertEqual(path.read_bytes(), history.render(kept))

    def test_preserved_cycle_excludes_other_rejections_and_rechecks_final(self):
        edge = '"Transaction(id={})" -> "Transaction(id={})" [id="edge" label="RW 2" relate_to="" in_cycle=true];\n'
        reference = "digraph Anomaly {\n" + edge.format(1, 2) + edge.format(2, 1) + "}\n"
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            source = root / "input.txt"
            source.write_bytes(HISTORY)
            dot = root / "reference.dot"
            dot.write_text(reference, encoding="utf-8")
            change_final = False

            def mock_run(_, case, job, archive, folder):
                candidate = (archive / case["history"]).read_bytes()
                run = folder / "run_check"
                (run / "bug_1").mkdir(parents=True)
                (run / "history_source.txt").write_bytes(candidate)
                different = candidate != HISTORY or (change_final and job["id"].endswith("final"))
                graph = reference.replace("RW 2", "RW 1") if different else reference
                (run / "bug_1/conflict.dot").write_text(graph, encoding="utf-8")
                return {"status": "reject"}

            with patch("reduce.docker_json", return_value=[{"Id": "image"}]), patch("reduce.run_job", mock_run):
                output = root / "archive"
                reduce_history(source, output, "image", 8, preserve_cycle=dot)
                self.assertEqual(HISTORY, (output / "reduced_history.txt").read_bytes())
                self.assertEqual(dot.read_bytes(), (output / "reference.dot").read_bytes())
                attempts = json.loads((output / "attempts.json").read_text(encoding="utf-8"))
                self.assertTrue(any(a["status"] == "reject" and not a["matched"] for a in attempts))
                change_final = True
                with self.assertRaisesRegex(ValueError, "final check"):
                    reduce_history(source, root / "failed", "image", 8, preserve_cycle=dot)
                self.assertFalse((root / "failed/reduction.json").exists())

    def test_no_smaller_cycle_publishes_original_after_fresh_final_check(self):
        self.run_mocked_reduction("accept")

    def test_successful_search_publishes_smaller_independently_checked_history(self):
        self.run_mocked_reduction("accept", add_removable_transaction=True)

    def test_nonconclusive_checks_stop_without_publishing_a_reduction(self):
        for status in ("timeout", "oom", "error"):
            with self.subTest(status=status):
                self.run_mocked_reduction(status)

    def run_mocked_reduction(self, candidate_status, add_removable_transaction=False):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            baseline = Path("benchmarks/reduction/si-mutual-wr.txt").read_bytes()
            source = root / "input.txt"
            source.write_bytes(baseline + b"w(1,2,3,3)\n" if add_removable_transaction else baseline)
            output = root / "archive"

            def mock_run(_, case, job, archive, folder):
                candidate = (archive / case["history"]).read_bytes()
                if candidate.startswith(baseline):
                    run = folder / "run_check"
                    (run / "bug_1").mkdir(parents=True)
                    (run / "history_source.txt").write_bytes(candidate)
                    (run / "bug_1/conflict.dot").write_text(
                        "digraph {\n" + EDGE.format(1, 2) + EDGE.format(2, 1) + "}", encoding="utf-8",
                    )
                    return {"status": "reject"}
                return {"status": candidate_status}

            with patch("reduce.docker_json", return_value=[{"Id": "sha256:image"}]), patch("reduce.run_job", mock_run):
                if candidate_status != "accept":
                    with self.assertRaisesRegex(ValueError, "inconclusive"):
                        reduce_history(source, output, "local", 8)
                else:
                    summary = reduce_history(source, output, "local", 8)
            attempts = json.loads((output / "attempts.json").read_text(encoding="utf-8"))
            self.assertEqual(["baseline", "baseline"], [row["phase"] for row in attempts[:2]])
            self.assertIn(candidate_status, [row["status"] for row in attempts])
            if candidate_status != "accept":
                self.assertFalse((output / "reduction.json").exists())
                self.assertFalse((output / "reduced_history.txt").exists())
                return
            self.assertEqual("final", attempts[-1]["phase"])
            self.assertEqual(add_removable_transaction, any(row["matched"] for row in attempts[2:-1]))
            self.assertEqual(add_removable_transaction, summary["source_sha256"] != summary["reduced_sha256"])
            self.assertEqual(baseline, (output / "reduced_history.txt").read_bytes())


if __name__ == "__main__":
    unittest.main()
