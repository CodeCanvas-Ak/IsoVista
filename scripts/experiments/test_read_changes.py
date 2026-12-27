import unittest
from unittest.mock import patch

from read_changes import compare_cases, differences, index_trace


def operation(txn, kind, value, start, attempt=0):
    return dict(record_type="operation", session_id=txn, txn_id=txn, attempt=attempt, type=kind,
                op_id=1, key=7, value=value, start_ns=start, end_ns=start + 1)


def finish(txn, time, attempt=0, status="committed"):
    return dict(record_type="transaction", txn_id=txn, status=status, attempt=attempt, end_ns=time)


def events(value, start):
    return [operation(1, "write", 3, 1), dict(record_type="commit_request", txn_id=1, attempt=0, start_ns=5),
            finish(1, 9), operation(2, "read", value, start), finish(2, 20)]


class ReadChangesTest(unittest.TestCase):
    def test_same_plan_is_separated_by_schedule_and_isolation(self):
        cases = {}
        for name in "dcba":
            evidence = {f"captures/{name}/trace.jsonl": name}
            if name == "c":
                evidence["plans/c/schedule.json"] = "controlled"
            cases[name] = dict(plan_sha256="plan", db_isolation="rr" if name == "d" else "rc",
                               driver_version="1", database_version="2", evidence=evidence, sha256=name)
        with patch("read_changes.load_trace", return_value=index_trace(events(0, 3))):
            pair, = compare_cases(None, cases)
        self.assertEqual(("a", "b"), (pair["baseline"], pair["trial"]))
        cases["d"]["evidence"]["captures/d/trace.jsonl"] = "a"
        with self.assertRaisesRegex(ValueError, "Repeated"):
            compare_cases(None, cases)

    def test_changed_read_points_to_both_traces(self):
        base = index_trace(events(0, 7))
        trial = index_trace(events(3, 10))
        change, = differences(base, trial)
        self.assertEqual((2, 2, 1, 7), tuple(change[k] for k in ("session", "txn", "op", "key")))
        self.assertTrue(change["baseline"]["initial"])
        old, = change["baseline"]["writers"]
        new, = change["trial"]["writers"]
        self.assertFalse(old["source"])
        self.assertTrue(new["source"])
        self.assertEqual([2, 3], new["commit_lines"])
        self.assertEqual("overlap_or_tie", old["relation"])
        self.assertEqual("ack_before_read", new["relation"])
        self.assertEqual([], differences(base, index_trace(events(0, 3))))

    def test_missing_request_and_boundary_ties(self):
        for start, expected in [(2, "request_after_read"), (4, "overlap_or_tie"),
                                (9, "overlap_or_tie"), (6, "unknown")]:
            data = events(0, start)
            if expected == "unknown":
                data.pop(1)
            diff, = differences(index_trace(data), index_trace(events(3, 10)))
            self.assertEqual(expected, diff["baseline"]["writers"][0]["relation"])

    def test_keep_only_final_committed_attempt(self):
        data = events(0, 7)
        data[3]["attempt"] = data[4]["attempt"] = 1
        data[:0] = [operation(2, "read", 3, 2), finish(2, 4, status="aborted")]
        change, = differences(index_trace(data), index_trace([]))
        self.assertIsNone(change["trial"])
        self.assertEqual(1, change["baseline"]["attempt"])
        self.assertEqual(6, change["baseline"]["line"])

    def test_ambiguous_version_missing_source_or_invalid_time(self):
        with self.assertRaisesRegex(ValueError, "Ambiguous"):
            index_trace(events(3, 10) + [operation(3, "write", 3, 4), finish(3, 7)])
        with self.assertRaisesRegex(ValueError, "source"):
            differences(index_trace(events(5, 10)), index_trace(events(0, 4)))
        with self.assertRaisesRegex(ValueError, "interval"):
            index_trace(events(3, 20))
