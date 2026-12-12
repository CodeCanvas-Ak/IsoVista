import unittest

from predicate import ROOT, read
from stock_level import observations


class StockAuditTest(unittest.TestCase):
    def setUp(self):
        self.plan = read(ROOT / "benchmarks/stock-level/swap.json")
        self.events = read(ROOT / "benchmarks/regression/stock-swap/history.json")["events"]

    def test_equal_counts_do_not_validate_wrong_items_or_versions(self):
        self.assertEqual(([11, 21], [12, 21], "reject"), observations(self.plan, self.events, "swap", "rc"))
        with self.assertRaises(ValueError):
            observations(self.plan, self.events, "swap", "rr")
        self.events[4]["lowItems"] = [11, 21]
        with self.assertRaises(ValueError):
            observations(self.plan, self.events, "swap", "rc")
        self.events[4]["lowItems"] = [12, 21]
        self.events[4]["stocks"][0]["version"] = 0
        with self.assertRaises(ValueError):
            observations(self.plan, self.events, "swap", "rc")

    def test_requires_complete_window_and_confirmed_changes(self):
        self.events[2]["affected"] = 1
        with self.assertRaises(ValueError):
            observations(self.plan, self.events, "swap", "rc")
        self.events[2]["affected"] = 2
        self.events[1]["lines"].pop()
        self.events[1]["lineCount"] -= 1
        with self.assertRaises(ValueError):
            observations(self.plan, self.events, "swap", "rc")
