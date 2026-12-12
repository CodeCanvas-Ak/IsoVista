import json
import tempfile
import unittest
from pathlib import Path

from range_insert import ROOT, sha256, validate, write_json


class RangeCaptureTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.folder = self.root / "captures/capture-1"
        self.folder.mkdir(parents=True)
        self.plan = ROOT / "benchmarks/range/inside.json"
        (self.root / "plans").mkdir()
        (self.root / "plans/point-1-history-1.json").write_bytes(self.plan.read_bytes())
        fixture = ROOT / "benchmarks/regression/range-phantom/history.json"
        self.history = self.folder / "history.json"
        self.history.write_bytes(fixture.read_bytes())
        events = json.loads(fixture.read_bytes())["events"]
        self.trace = self.folder / "trace.jsonl"
        self.trace.write_text("".join(json.dumps(dict(sequence=i, returned_ns=i, observation=e)) + "\n"
                                      for i, e in enumerate(events, 1)))
        ref = dict(history_sha256=sha256(self.history), plan_sha256=sha256(self.plan))
        self.capture = dict(**ref, status="complete", schedule_complete=True, db_type="POSTGRES-SAVE",
                            database_version="16", requested_isolation="TRANSACTION_READ_COMMITTED",
                            jdbc_isolation=2, trace_sha256=sha256(self.trace), committed=2,
                            planned=2, outcomes={"A": "committed", "B": "committed"})
        write_json(self.folder / "capture.json", self.capture)
        write_json(self.root / "run.json", dict(status="collected", captures=[ref], checker_results=[],
                                                history_sha256=sha256(self.history)))

    def test_offline_audit_requires_the_requested_isolation_and_commit_order(self):
        self.assertEqual((self.history, "16"), validate(self.root, self.plan, "rc"))
        with self.assertRaises(ValueError):
            validate(self.root, self.plan, "rr")
        lines = self.trace.read_text().splitlines()
        lines[3], lines[4] = lines[4], lines[3]
        self.trace.write_text("\n".join(lines))
        self.capture["trace_sha256"] = sha256(self.trace)
        write_json(self.folder / "capture.json", self.capture)
        with self.assertRaises(ValueError):
            validate(self.root, self.plan, "rc")

    def test_interrupted_or_modified_observations_cannot_be_rechecked(self):
        marker = self.folder / "incomplete"
        marker.touch()
        with self.assertRaises(ValueError):
            validate(self.root, self.plan, "rc")
        marker.unlink()
        self.history.write_bytes(self.history.read_bytes() + b" ")
        with self.assertRaises(ValueError):
            validate(self.root, self.plan, "rc")
