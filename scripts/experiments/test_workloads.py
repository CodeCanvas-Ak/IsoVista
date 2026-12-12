import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from workloads import ROOT, WORKLOADS, check_bank_default, execute, select


class WorkloadTest(unittest.TestCase):
    def test_defaults_and_incompatible_selections(self):
        workloads = {p.parent.name for p in WORKLOADS.glob("*/benchmark.yaml")}
        self.assertTrue({"rw-register", "list-append", "blind-write", "ycsb", "smallbank"} <= workloads)
        for name in workloads:
            with self.subTest(name=name), tempfile.TemporaryDirectory() as directory:
                _, spec, checker, source = select(name)
                self.assertIn(spec["format"], checker["formats"])
                self.assertTrue((ROOT / spec["source"]).is_file())
                self.assertTrue(source.stat().st_size)
                target = Path(directory) / "output"
                with patch("workloads.docker_json") as inspect, self.assertRaisesRegex(ValueError, "Incompatible"):
                    execute(name, spec["incompatible"], "unused", target)
                inspect.assert_not_called()
                self.assertFalse(target.exists())

    def test_bank_default_requires_the_abort_and_correct_individual_balances(self):
        outcomes = {str(i): "committed" for i in range(1, 10)}
        outcomes["6"] = "aborted"
        committed = {key: {} for key in outcomes if key != "6"}
        committed["7"]["penalty_cents"] = 100
        committed["5"]["balance_cents"] = 0
        rows = {str(key): {"cents": value} for key, value in enumerate([0, 0, 1000, 2900, 1000, -1200], 1)}
        report = {"outcomes": outcomes, "committed": 8, "smallbank": {
            "committed": committed, "final_rows": rows, "actual_total_cents": 3700, "expected_total_cents": 3700}}
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "capture.json"
            trace = path.with_name("trace.jsonl")
            trace.write_text(json.dumps({"record_type": "transaction", "txn_id": 6, "status": "aborted",
                                         "error_type": "InsufficientSavings"}))
            path.write_text(json.dumps(report))
            check_bank_default(path.parent)
            trace.write_text("")
            with self.assertRaisesRegex(ValueError, "reconciliation"):
                check_bank_default(path.parent)
            trace.write_text(json.dumps({"record_type": "transaction", "txn_id": 6, "status": "aborted",
                                         "error_type": "InsufficientSavings"}))
            outcomes["6"] = "committed"
            path.write_text(json.dumps(report))
            with self.assertRaisesRegex(ValueError, "reconciliation"):
                check_bank_default(path.parent)
            outcomes["6"] = "aborted"
            rows["4"], rows["5"] = rows["5"], rows["4"]
            path.write_text(json.dumps(report))
            with self.assertRaisesRegex(ValueError, "reconciliation"):
                check_bank_default(path.parent)

    def test_blind_write_is_a_shared_key_without_reads(self):
        _, _, _, path = select("blind-write")
        plan = json.loads(path.read_bytes())
        self.assertEqual(2, len(plan["sessions"]))
        operations = [op for s in plan["sessions"] for t in s["transactions"] for op in t["operations"]]
        self.assertEqual([("WRITE", 1, value) for value in range(1, 5)],
                         [(op["type"], op["key"], op["value"]) for op in operations])
