import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

from unittest.mock import patch
from cockroach_duty import replay, verify_cleanup
from predicate import cleanup_check
from tidb_duty import validate_control
from yugabyte_duty import validate_ysql
from oceanbase_duty import validate_controls
from doctor_duty import validate_oceanbase
from doctor_duty import expected, serializable, validate_rows, validate_innodb
from doctor_duty_matrix import PRODUCTS, CASES, summarize
from predicate import read, write_json


class DutyTest(unittest.TestCase):
    def test_oceanbase_requires_user_tenant_and_both_session_levels(self):
        capture = dict(database_version="5.7.25-OceanBase_CE-v4.4.2.1", tenant_id=1002, compatibility_mode="MYSQL",
                       session_A_isolation="SERIALIZABLE", session_B_isolation="SERIALIZABLE")
        validate_oceanbase(capture, "ser")
        for changed in [dict(tenant_id=1), dict(compatibility_mode="ORACLE"), dict(database_version="5.7.25"),
                        dict(session_A_isolation="REPEATABLE-READ"), dict(session_B_isolation="READ-COMMITTED")]:
            with self.assertRaises(ValueError):
                validate_oceanbase(dict(capture, **changed), "ser")
        self.assertFalse(serializable(expected("skew", "ser", "OCEANBASE")))

    def test_oceanbase_requires_stale_update_and_recovery_at_both_levels(self):
        controls = [dict(level=level, code=6235, sql_state="25000", line=3, final=2, recovered=3)
                    for level in ("REPEATABLE-READ", "SERIALIZABLE")]
        controls.insert(0, dict(level="READ-COMMITTED", final=1, recovered=3))
        validate_controls(controls)
        with self.assertRaises(ValueError):
            validate_controls(controls[1:])
        for changed in [dict(line=4), dict(sql_state="40001"), dict(code=1205), dict(final=1), dict(recovered=2)]:
            with self.assertRaises(ValueError):
                validate_controls([*controls[:2], dict(controls[2], **changed)])

    def test_ysql_checks_both_effective_levels(self):
        capture = dict(database_version="PostgreSQL 15.12-YB-2025.1")
        for actor in "AB":
            capture[f"session_{actor}_isolation"] = "read committed"
            capture[f"session_{actor}_effective"] = "read committed"
        validate_ysql(capture, "rc")
        for actor in "AB":
            with self.assertRaises(ValueError):
                validate_ysql({**capture, f"session_{actor}_effective": "repeatable read"}, "rc")
        with self.assertRaises(ValueError):
            validate_ysql(dict(capture, database_version="PostgreSQL 15.12"), "rc")

    def test_ysql_read_restart_projects_only_the_final_attempt(self):
        events = read(Path("benchmarks/regression/duty-read-retry/history.json"))["events"]
        capture = dict(attempts={"A": 1, "B": 2}, max_attempts=3, final_on_duty=[2], final_reserve=[1])
        _, diff, failures = replay("staggered", events, capture)
        self.assertEqual(failures, [dict(step="b_count", attempt=1)])
        self.assertEqual(diff["seen_by_b"], [])
        events[5]["count"] = 0
        with self.assertRaises(ValueError):
            replay("staggered", events, capture)

    def test_tidb_conflict_requires_the_right_statement_and_winner(self):
        for mode, actor, line, code, value in [("optimistic", "A", 4, 9007, 2), ("pessimistic", "B", 2, 1205, 1)]:
            control = dict(mode=mode, failed=actor, line=line, code=code, sql_state="HY000", final=value, recovered=3)
            validate_control(mode, control)
            for changed in [dict(line=3), dict(code=1213), dict(final=0), dict(recovered=0), dict(sql_state="40001")]:
                with self.assertRaises(ValueError):
                    validate_control(mode, dict(control, **changed))

    def test_cleanup_preserves_first_failure(self):
        with patch("cockroach_duty.sql", return_value="1"):
            with self.assertRaisesRegex(RuntimeError, "original"):
                with cleanup_check(verify_cleanup, "node"):
                    raise RuntimeError("original")
            with self.assertRaisesRegex(ValueError, "not cleaned up"):
                with cleanup_check(verify_cleanup, "node"):
                    pass

    def test_retry_uses_only_the_new_count(self):
        events = read(Path("benchmarks/regression/duty-retry/history.json"))["events"]
        capture = dict(attempts={"A": 2, "B": 1}, max_attempts=3, final_on_duty=[3], final_reserve=[1, 2])
        steps, diff, failures = replay("spare", events, capture)
        self.assertEqual(steps.count("a_update"), 2)
        self.assertEqual(failures, [{"step": "a_end", "attempt": 1}])
        self.assertEqual(diff["seen_by_a"], [3])
        self.assertTrue(serializable(diff))
        for pos, field, invalid in [(5, "sqlState", "40003"), (8, "attempt", 1), (8, "onDuty", [2, 3])]:
            altered = [dict(event) for event in events]
            altered[pos][field] = invalid
            with self.assertRaises(ValueError):
                replay("spare", altered, capture)
        with self.assertRaises(ValueError):
            replay("spare", events, dict(capture, attempts={"A": 1, "B": 1}))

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
