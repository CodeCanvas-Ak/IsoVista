import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from workloads import ROOT, WORKLOADS, execute, select


class WorkloadTest(unittest.TestCase):
    def test_defaults_and_incompatible_selections(self):
        workloads = {p.parent.name for p in WORKLOADS.glob("*/benchmark.yaml")}
        self.assertTrue({"rw-register", "list-append", "blind-write", "ycsb"} <= workloads)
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

    def test_blind_write_is_a_shared_key_without_reads(self):
        _, _, _, path = select("blind-write")
        plan = json.loads(path.read_bytes())
        self.assertEqual(2, len(plan["sessions"]))
        operations = [op for s in plan["sessions"] for t in s["transactions"] for op in t["operations"]]
        self.assertEqual([("WRITE", 1, value) for value in range(1, 5)],
                         [(op["type"], op["key"], op["value"]) for op in operations])
