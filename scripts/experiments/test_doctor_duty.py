import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

from doctor_duty import expected, serializable, validate_rows, validate_innodb
from doctor_duty_matrix import PRODUCTS, CASES, summarize
from predicate import read, write_json


class DutyTest(unittest.TestCase):
    def test_coverage_does_not_imply_serializability(self):
        parallel = expected("spare", "rr", "H2")
        serial = expected("serial-spare", "rr", "H2")
        self.assertEqual(parallel["final_on_duty"], serial["final_on_duty"])
        self.assertTrue(parallel["covered"])
        self.assertFalse(serializable(parallel))
        self.assertTrue(serializable(serial))

    def test_staggered_visibility_changes_rollback(self):
        rc = expected("staggered", "rc", "H2")
        rr = expected("staggered", "rr", "H2")
        self.assertEqual(rc["outcomes"]["B"], "rolled_back")
        self.assertTrue(serializable(rc))
        self.assertFalse(serializable(rr))
        self.assertFalse(rr["covered"])

    def test_innodb_staggered_first_consistent_read(self):
        for db in ("MYSQL", "MARIA"):
            self.assertEqual(expected("staggered", "rr", db)["outcomes"]["B"], "rolled_back")
            self.assertEqual(expected("skew", "rr", db)["outcomes"]["B"], "committed")

    def test_locking_count_needs_overlap_and_confirmed_deadlock(self):
        events = read(Path("benchmarks/regression/duty-deadlock/history.json"))["events"]
        diff = expected("skew", "ser", "MYSQL", "B")
        self.assertTrue(serializable(diff))
        self.assertTrue(serializable(expected("skew", "ser", "MARIA", "A")))
        capture = dict(storage_engine="InnoDB", server_version="9.3.0", elapsed_ns=8,
                       count_intervals_ns={"A": [2, 5], "B": [1, 3]}, parallel_counts=True,
                       outcomes=diff["outcomes"], final_on_duty=[2], final_reserve=[1])
        for k in "AB":
            capture[f"session_{k}_isolation"] = "SERIALIZABLE"
            capture[f"session_{k}_deadlock_detect"] = True
            capture[f"session_{k}_lock_wait_seconds"] = 5
        self.assertEqual(validate_innodb(capture, "ser"), "B")
        validate_rows(diff, events, capture)
        events[4]["errorCode"] = 1205
        with self.assertRaises(ValueError):
            validate_rows(diff, events, capture)
        with self.assertRaises(ValueError):
            validate_innodb(dict(capture, session_A_isolation="REPEATABLE-READ"), "ser")
        capture["count_intervals_ns"]["B"] = [5, 6]
        with self.assertRaises(ValueError):
            validate_innodb(capture, "ser")

    def test_matrix_requires_same_plans_and_actual_isolation(self):
        with TemporaryDirectory() as temp:
            root = Path(temp)
            for key, product in PRODUCTS.items():
                rows = [dict(case=f"{case}-{level}", database=product, version="test", driver="test",
                             matched=True, plan_sha256=case, jdbc_isolation={"rc": 2, "rr": 4, "ser": 8}[level],
                             actual={"PolySI": "accept", "PolySER": "accept"}, **expected(
                                 case, level, product, "B" if level == "ser" else None)) for case, level in CASES]
                (root / key).mkdir()
                write_json(root / key / "results.json", rows)
            self.assertTrue(summarize(root))
            for field, value in (("plan_sha256", "different"), ("jdbc_isolation", 8)):
                saved = rows[0][field]
                rows[0][field] = value
                write_json(root / key / "results.json", rows)
                with self.assertRaisesRegex(ValueError, "Plan bytes or JDBC isolation"):
                    summarize(root)
                rows[0][field] = saved

    def test_capture_requires_confirmed_abort_and_roster(self):
        diff = expected("skew", "ser", "POSTGRES-SAVE")
        events = read(Path("benchmarks/regression/duty-abort/history.json"))["events"]
        final = {"final_on_duty": [2], "final_reserve": [1]}
        validate_rows(diff, events, final)
        self.assertTrue(serializable(diff))
        with self.assertRaises(ValueError):
            validate_rows(diff, events, dict(final, final_on_duty=[]))
        events[6]["sqlState"] = "08006"
        with self.assertRaises(ValueError):
            validate_rows(diff, events, final)
