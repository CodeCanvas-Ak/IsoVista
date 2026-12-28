import json
import tempfile
import unittest
from pathlib import Path

import yaml

from si_cases import histories, prepare, schedules


class SyntheticHistoryTest(unittest.TestCase):
    def test_overlapping_writers_and_write_skew(self):
        shared = schedules((((1,), (1,)), ((1,), (1,))))
        self.assertEqual({((0,), (1,)), ((2,), (0,))}, set(shared))
        skew = schedules((((1,), (2,)), ((2,), (1,))))
        self.assertIn(((0,), (0,)), skew)
        self.assertNotIn(((2,), (1,)), skew)

    def test_three_writer_chain(self):
        plan = (((1,), (1,)), ((1,), (2,)), ((2,), (1, 2)))
        self.assertNotIn(((0,), (1,), (0,)), schedules(plan))
        self.assertIn(((0,), (1,), (2,)), schedules(plan))

    def test_all_two_writer_histories(self):
        cases = list(histories(2))
        self.assertEqual(441, len({c["history"] for c in cases}))
        self.assertEqual(271, sum(c["expected"] == "accept" for c in cases))
        for case in cases:
            self.assertEqual(case["expected"] == "accept", case["schedule"] is not None)

    def test_freeze_selected_inputs(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "frozen"
            prepare(3, [200, 5], path, "example")
            cases = json.loads((path / "oracle.json").read_text())
            spec = yaml.safe_load((path / "experiment.yaml").read_text())
            self.assertEqual(["si3-00005", "si3-00200"], [c["id"] for c in cases])
            self.assertEqual(["accept", "reject"], [c["expected"] for c in cases])
            for case, job in zip(cases, spec["cases"], strict=True):
                self.assertEqual(case["history"].encode(), Path(job["history"]).read_bytes())
            with self.assertRaises(FileExistsError):
                prepare(3, [5], path, "example")
            for numbers in ([441], [3, 3], [-1]):
                with self.assertRaises(ValueError):
                    prepare(2, numbers, path, "example")
