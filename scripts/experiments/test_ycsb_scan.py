import unittest

from predicate import ROOT, read
from ycsb_scan import observations, rows


class ScanAuditTest(unittest.TestCase):
    def setUp(self):
        self.plan = read(ROOT / "benchmarks/ycsb-scan/shift.json")
        self.events = read(ROOT / "benchmarks/regression/scan-shift/history.json")["events"]

    def test_equal_length_still_requires_the_correct_displaced_tail(self):
        diff = observations(self.plan, self.events, "shift", "rc")
        self.assertEqual(rows([30]), diff["displaced"])
        with self.assertRaises(ValueError):
            observations(self.plan, self.events, "shift", "rr")
        for wrong in ([10, 15, 30], [15, 10, 20], [10, 15, 20, 30]):
            self.events[4].update(rows=rows(wrong), row_count=len(wrong))
            with self.assertRaises(ValueError):
                observations(self.plan, self.events, "shift", "rc")

    def test_requires_both_predicates_and_complete_results(self):
        self.events[4]["query"]["recordCount"] = 4
        with self.assertRaises(ValueError):
            observations(self.plan, self.events, "shift", "rc")
        self.events[4]["query"]["recordCount"] = 3
        self.events[1]["complete"] = False
        with self.assertRaises(ValueError):
            observations(self.plan, self.events, "shift", "rc")
