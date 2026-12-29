import unittest

from predicate import ROOT, read
from ycsb_scan import observations, rows
from ycsb_scan_dual import observations as dual_observations
from ycsb_scan_mutation import observations as mutation_observations
from ycsb_scan_retry import observations as retry_observations
from ycsb_scan_interleave import expected_run


class ScanAuditTest(unittest.TestCase):
    def setUp(self):
        self.plan = read(ROOT / "benchmarks/ycsb-scan/shift.json")
        self.events = read(ROOT / "benchmarks/regression/scan-shift/history.json")["events"]

    def test_interleaved_windows_and_attempt_numbers(self):
        for case, level in (("shift", "rc"), ("stable", "rr")):
            plan, events, diff = expected_run("interleave-late", level, "POSTGRES-SAVE")
            history = read(ROOT / f"benchmarks/regression/scan-interleave-{case}/history.json")
            self.assertEqual(plan, read(ROOT / "benchmarks/ycsb-scan/interleave-late.json"))
            self.assertEqual(history["events"], events)
            self.assertEqual(history["timing"], plan["timing"])
            self.assertEqual(diff["probes"][:2], [diff["first"]] * 2)
            self.assertEqual(level == "rr", diff["matches_snapshot"])
        _, events, early = expected_run("interleave-early", "rc", "H2")
        self.assertEqual([early["expected_after_insert"]] * 3, early["probes"])
        self.assertEqual([1, 2, 3], [e["attempt"] for e in events if e["event"] == "c_rollback"])
        self.assertEqual(4, events[-3]["attempt"])

    def test_same_key_retry_requires_the_recorded_failure_and_new_version(self):
        plan = read(ROOT / "benchmarks/ycsb-scan/retry-enter.json")
        for case, isolation in (("transient", "rc"), ("stable", "rr")):
            events = read(ROOT / f"benchmarks/regression/scan-retry-{case}/history.json")["events"]
            diff = retry_observations(plan, events, "retry-enter", isolation, "POSTGRES-SAVE")
            self.assertEqual(diff["first"], diff["third"])
            self.assertEqual(isolation == "rr", diff["matches_snapshot"])
            with self.assertRaises(ValueError):
                retry_observations(plan, events, "retry-enter", isolation, "H2")
            events[3].update(sql_state="HYT00", vendor_code=50200)
            retry_observations(plan, events, "retry-enter", isolation, "H2")
            events[7]["rows"] = [plan["delete"]]
            with self.assertRaises(ValueError):
                retry_observations(plan, events, "retry-enter", isolation, "H2")

    def test_mutation_audit_checks_middle_window_and_order(self):
        for order, isolation in (("bc", "rc"), ("cb", "rr")):
            case = "mutate-" + order
            plan = read(ROOT / f"benchmarks/ycsb-scan/{case}.json")
            events = read(ROOT / f"benchmarks/regression/scan-{case}/history.json")["events"]
            diff = mutation_observations(plan, events, case, isolation)
            self.assertEqual(isolation == "rr", diff["matches_snapshot"])
            events[4], events[6] = events[6], events[4]
            with self.assertRaises(ValueError):
                mutation_observations(plan, events, case, isolation)
            events[4], events[6] = events[6], events[4]
            events[5]["rows"][0]["field0"] = 99
            with self.assertRaises(ValueError):
                mutation_observations(plan, events, case, isolation)

    def test_dual_observations_require_ordered_commits_and_exact_rows(self):
        plan = read(ROOT / "benchmarks/ycsb-scan/dual.json")
        for name, level, displaced in (("scan-dual", "rc", [20, 30]), ("scan-dual-stable", "rr", [])):
            events = read(ROOT / "benchmarks/regression" / name / "history.json")["events"]
            diff = dual_observations(plan, events, "dual", level)
            self.assertEqual(rows(displaced), diff["displaced"])
            events[4], events[5] = events[5], events[4]
            with self.assertRaises(ValueError):
                dual_observations(plan, events, "dual", level)
            events[4], events[5] = events[5], events[4]
            events[6]["rows"] = rows([10, 15, 20])
            with self.assertRaises(ValueError):
                dual_observations(plan, events, "dual", level)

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
