import unittest

from predicate import ROOT, read
from smallbank_balance import ledger, observations


class BalanceAuditTest(unittest.TestCase):
    def setUp(self):
        self.plan = read(ROOT / "benchmarks/smallbank-balance/split.json")
        self.split = read(ROOT / "benchmarks/regression/balance-split/history.json")["events"]
        self.capture = dict(db_type="POSTGRES-SAVE", final_balances=ledger({1: 0, 2: 0, 4: 1600}), final_cents=12000)

    def test_split_result_and_database_specific_repeatable_read(self):
        diff = observations(self.plan, self.split, self.capture, "split", "rc")
        self.assertEqual((1200, 1000, 0), (diff["before_cents"], diff["balance_cents"], diff["after_cents"]))
        with self.assertRaises(ValueError):
            observations(self.plan, self.split, self.capture, "split", "rr")
        stable = read(ROOT / "benchmarks/regression/balance-stable/history.json")["events"]
        self.assertTrue(observations(self.plan, stable, self.capture, "split", "rr")["matches_snapshot"])
        self.capture["db_type"] = "H2"
        self.assertFalse(observations(self.plan, self.split, self.capture, "split", "rr")["matches_snapshot"])

    def test_equal_pair_total_does_not_hide_wrong_account_or_version(self):
        plan = read(ROOT / "benchmarks/smallbank-balance/pair.json")
        events = read(ROOT / "benchmarks/regression/balance-pair/history.json")["events"]
        diff = observations(plan, events, self.capture, "pair", "rc")
        self.assertEqual(diff["first_cents"], diff["second_cents"])
        self.assertFalse(diff["matches_snapshot"])
        events[4]["rows"][1]["version"] = 0
        with self.assertRaises(ValueError):
            observations(plan, events, self.capture, "pair", "rc")

    def test_requires_confirmed_transfer_and_final_positions(self):
        self.split[2]["affected"] = 2
        with self.assertRaises(ValueError):
            observations(self.plan, self.split, self.capture, "split", "rc")
        self.split[2]["affected"] = 3
        self.capture["final_balances"] = ledger({})
        with self.assertRaises(ValueError):
            observations(self.plan, self.split, self.capture, "split", "rc")
