import unittest

from predicate import ROOT, read
from rubis_bid import PRELOAD, observations, summarize


class AuctionAuditTest(unittest.TestCase):
    def setUp(self):
        self.plan = read(ROOT / "benchmarks/rubis-bid/tie.json")
        self.events = read(ROOT / "benchmarks/regression/rubis-tie/history.json")["events"]
        rows = [self.plan["input"]["bid"], *PRELOAD]
        self.capture = dict(db_type="H2", final_bids=rows, final_items=[summarize(i, rows) for i in (1, 2, 3)])

    def test_tie_changes_only_the_count_in_the_summary(self):
        diff = observations(self.plan, self.events, self.capture, "tie", "rr")
        self.assertEqual(dict(item=1, count=3, maxCents=2000, leader=12), diff["first_item"])
        self.assertEqual(dict(item=1, count=4, maxCents=2000, leader=12), diff["from_second_bids"])
        self.assertFalse(diff["matches_snapshot"])
        self.capture["db_type"] = "POSTGRES-SAVE"
        with self.assertRaises(ValueError):
            observations(self.plan, self.events, self.capture, "tie", "rr")
        self.events[4]["bids"].pop(0)
        self.events[4]["bidCount"] = 3
        self.assertTrue(observations(self.plan, self.events, self.capture, "tie", "rr")["matches_snapshot"])

    def test_wrong_bidder_or_order_cannot_hide_behind_the_count(self):
        bids = self.events[4]["bids"]
        bids[0], bids[1] = bids[1], bids[0]
        with self.assertRaises(ValueError):
            observations(self.plan, self.events, self.capture, "tie", "rc")
        bids[0], bids[1] = bids[1], bids[0]
        bids[1]["bidder"] = 88
        with self.assertRaises(ValueError):
            observations(self.plan, self.events, self.capture, "tie", "rc")

    def test_writer_and_committed_summary_must_agree(self):
        self.events[2]["updated"] = 0
        with self.assertRaises(ValueError):
            observations(self.plan, self.events, self.capture, "tie", "rc")
        self.events[2]["updated"] = 1
        self.capture["final_items"][0]["leader"] = 14
        with self.assertRaises(ValueError):
            observations(self.plan, self.events, self.capture, "tie", "rc")
