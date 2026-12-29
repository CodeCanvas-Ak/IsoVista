import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import capture
from analyze import analyze, collect, completed, load, observed_summary, sha256, summarize
from run import ROOT, load_config, schedule, write_json


class AttemptTest(unittest.TestCase):
    def test_interleaved_retries(self):
        step = dict(type="WRITE", key=1, value=2)
        sessions = [dict(id=i, transactions=[dict(id=i, operations=[step])]) for i in (1, 2)]
        summary = dict(capture_id="sample", max_attempts=3)

        def events(sid, attempt, kinds):
            for kind in kinds.split():
                row = dict(session_id=sid, capture_id="sample", record_type=kind)
                if kind != "session":
                    row.update(txn_id=sid, attempt=attempt)
                if kind in ("request", "operation"):
                    row.update(op_id=1, type="write", key=1, value=2)
                if kind == "transaction":
                    row.update(status="aborted" if "rollback" in kinds else "committed")
                yield row

        success = "begin request operation commit_request transaction"
        trace = [*events(1, 0, "session begin request"),
                 *events(2, 0, "session " + success),
                 *events(1, 0, "rollback transaction"),
                 *events(1, 1, "begin request operation commit_request rollback transaction"),
                 *events(1, 2, success)]
        capture.validate_attempts(sessions, trace, summary)
        capture.validate_attempts(sessions, trace[:-5], dict(summary, max_attempts=2))
        with self.assertRaisesRegex(ValueError, "Premature final abort"):
            capture.validate_attempts(sessions, trace[:-5], summary)
        for limit in (True, 0, -1, 2.5):
            with self.assertRaisesRegex(ValueError, "Invalid attempt limit"):
                capture.validate_attempts(sessions, trace, dict(summary, max_attempts=limit))
        for index in (0, 1, 8, 9, -2, -1):
            with self.subTest(index=index), self.assertRaises(ValueError):
                invalid = trace.copy()
                invalid.pop(index)
                capture.validate_attempts(sessions, invalid, summary)
        for extra in (trace[0], dict(trace[0], session_id=3), dict(trace[-1], txn_id=99999)):
            with self.subTest(extra=extra), self.assertRaises(ValueError):
                capture.validate_attempts(sessions, trace + [extra], summary)
        for field in ("key", "attempt", "capture_id", "op_id", "value"):
            with self.subTest(field=field), self.assertRaises(ValueError):
                invalid = trace.copy()
                invalid[2] = dict(trace[2], **{field: 42})
                capture.validate_attempts(sessions, invalid, summary)
        with self.assertRaises(ValueError):
            capture.validate_attempts(sessions, trace, dict(summary, max_attempts=2))


class CaptureExperimentTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.archive = Path(temporary.name)
        (self.archive / "inputs").mkdir()
        self.config = load_config(ROOT / "benchmarks/experiments/si-captured.yaml")

    def test_preconditions_and_matrix(self):
        cases = self.config["cases"]
        self.assertEqual(36, len(schedule(self.config, cases)))
        for case in cases:
            self.assertEqual("schedule" not in case, case["expected"] == "unknown")
        cases[-1]["expected"] = "accept"
        with self.assertRaisesRegex(ValueError, "unknown"):
            capture.validate(self.config, ROOT)
        cases[-1]["expected"] = "unknown"
        self.config["capture"]["password"] = "forbidden"
        with self.assertRaises(ValueError):
            capture.validate(self.config, ROOT)

    def test_failed_capture_produces_a_report_and_cannot_silently_recapture(self):
        with patch.object(capture, "connection", return_value=("bridge", "private")), \
                patch.object(capture, "execute", side_effect=ValueError("unconfirmed commit")) as execute:
            cases = capture.freeze(self.config, ROOT, self.archive, "image", "jar")
            self.assertEqual(4, execute.call_count)
            capture.verify_sources(self.config, self.archive, ROOT, cases)
            self.assertEqual(4, execute.call_count)
        jobs = schedule(self.config, cases)
        config = self.archive / "experiment.yaml"
        write_json(config, self.config)
        manifest = dict(schema_version=2, image_id="test", image_revision="test", cases=cases, jobs=jobs,
                        budget=self.config["budget"], config_sha256=sha256(config))
        write_json(self.archive / "manifest.json", manifest)
        self.assertEqual(1, analyze(self.archive))
        report = (self.archive / "analysis/report.md").read_text(encoding="utf-8")
        self.assertIn("unconfirmed commit", report)
        self.assertIn("not_scheduled=3", report)
        self.assertIn("0/36", report)
        with self.assertRaisesRegex(ValueError, "Scheduled measurements"):
            collect(self.archive, dict(manifest, jobs=jobs[:-1]))
        (self.archive / "plans/repeat-rr/plan.json").write_bytes(b"changed")
        with self.assertRaisesRegex(ValueError, "Changed capture evidence"):
            collect(self.archive, manifest)

    def test_shared_update_needs_actual_reads_and_commit_order(self):
        config = load_config(ROOT / "benchmarks/experiments/si-shared-update.yaml")
        history = self.archive / "history.txt"
        for second, case in enumerate(config["cases"]):
            sessions = load(ROOT / case["plan"])["sessions"]
            rules = load(ROOT / case["schedule"])
            isolation = case["db_isolation"]
            history.write_text(f"w(1,0,0,0)\nr(1,0,1,1)\nw(1,1,1,1)\nr(1,{second},2,2)\nw(1,2,2,2)\n")
            order = [(1, 1, 0), (1, 2, 1), (2, 1, second), (2, 2, 2)]
            if second == 0:
                order[1], order[2] = order[2], order[1]
            events = [dict(record_type="operation", txn_id=t, op_id=i, type="read" if i == 1 else "write",
                           key=1, value=v, start_ns=n * 10, end_ns=n * 10 + 2)
                      for n, (t, i, v) in enumerate(order)]
            events.extend([dict(record_type="transaction", txn_id=1, status="committed", end_ns=25 - second * 10),
                           dict(record_type="transaction", txn_id=2, status="committed", end_ns=40)])
            self.assertEqual([0, second], capture.controlled_reads(events, history, isolation, sessions, rules))
            with self.assertRaisesRegex(ValueError, "schedule"):
                capture.controlled_reads(events, history, isolation, sessions, [])
            # Rebuilding the report must include the second transaction's read.
            name = case["id"]
            plan = self.archive / "plans" / name
            observed = self.archive / "captures" / name
            plan.mkdir(parents=True)
            observed.mkdir(parents=True)
            write_json(plan / "plan.json", dict(sessions=sessions))
            write_json(plan / "schedule.json", rules)
            (observed / "history.txt").write_bytes(history.read_bytes())
            (observed / "trace.jsonl").write_text("\n".join(map(json.dumps, events)))
            digest = sha256(plan / "plan.json")
            write_json(observed / "capture.json", dict(status="complete", requested_isolation=isolation,
                       committed=2, plan_sha256=digest, history_sha256=sha256(history)))
            evidence = {f.relative_to(self.archive).as_posix(): sha256(f)
                        for directory in (plan, observed) for f in directory.iterdir()}
            recorded = dict(case, reads=[0, second], transactions=2, plan_sha256=digest,
                            sha256=sha256(history), evidence=evidence)
            capture.verify_evidence(self.archive, recorded)
            with self.assertRaisesRegex(ValueError, "Capture read mismatch"):
                capture.verify_evidence(self.archive, dict(recorded, reads=[0]))
            events[-2]["end_ns"] = 35
            with self.assertRaisesRegex(ValueError, "interleaving"):
                capture.controlled_reads(events, history, isolation, sessions, rules)
            events[-2]["end_ns"] = 25 - second * 10
            events[0]["value"] = 2
            with self.assertRaisesRegex(ValueError, "observed"):
                capture.controlled_reads(events, history, isolation, sessions, rules)
            case["db_isolation"] = "TRANSACTION_REPEATABLE_READ"
            with self.assertRaisesRegex(ValueError, "READ COMMITTED"):
                capture.validate(config, ROOT)
            case["db_isolation"] = isolation

    def test_controlled_expectation_requires_the_read_commit_read_order(self):
        history = self.archive / "history.txt"
        history.write_text("w(1,0,0,0)\nr(1,0,1,1)\nr(1,1,1,1)\nw(1,1,2,2)\nr(1,1,2,2)\n")
        source = self.config["cases"][1]
        sessions = load(ROOT / source["plan"])["sessions"]
        events = []
        for start, txn, op, value in [(1, 1, 1, 0), (3, 2, 1, 1), (5, 2, 2, 1), (8, 1, 2, 1)]:
            events.append(dict(record_type="operation", session_id=txn, txn_id=txn, op_id=op,
                               type="write" if start == 3 else "read", key=1, value=value, rows=1,
                               attempt=0, start_ns=start, end_ns=start+1))
        for txn, end in [(1, 10), (2, 7)]:
            events.append(dict(record_type="transaction", txn_id=txn, end_ns=end, status="committed", attempt=0))
        outcomes = {"1": "committed", "2": "committed"}
        capture.validate_projection(sessions, events, outcomes, history)
        self.assertEqual([0, 1], capture.controlled_reads(events, history, source["db_isolation"]))
        events[-1]["end_ns"] = 9
        with self.assertRaisesRegex(ValueError, "interleaving"):
            capture.controlled_reads(events, history, source["db_isolation"])
        events[0]["value"] = 9
        with self.assertRaisesRegex(ValueError, "trace"):
            capture.validate_projection(sessions, events, outcomes, history)

    def test_controlled_write_skew_witness_and_serializable_repeat_read(self):
        ser_config = load_config(ROOT / "benchmarks/experiments/ser-captured.yaml")
        self.assertEqual(30, len(schedule(ser_config, ser_config["cases"])))
        skew = ser_config["cases"][1]
        sessions = load(ROOT / skew["plan"])["sessions"]
        history = self.archive / "skew.txt"
        history.write_text(
            "w(1,0,0,0)\nw(2,0,0,0)\nr(1,0,1,1)\nr(2,0,1,1)\nw(1,1,1,1)\n"
            "r(1,0,2,2)\nr(2,0,2,2)\nw(2,1,2,2)\n", encoding="utf-8"
        )
        events = [
            dict(record_type="operation", session_id=1, txn_id=1, op_id=1, type="read", key=1, value=0, rows=1, attempt=0, start_ns=1, end_ns=2),
            dict(record_type="operation", session_id=1, txn_id=1, op_id=2, type="read", key=2, value=0, rows=1, attempt=0, start_ns=3, end_ns=4),
            dict(record_type="operation", session_id=2, txn_id=2, op_id=1, type="read", key=1, value=0, rows=1, attempt=0, start_ns=5, end_ns=6),
            dict(record_type="operation", session_id=2, txn_id=2, op_id=2, type="read", key=2, value=0, rows=1, attempt=0, start_ns=7, end_ns=8),
            dict(record_type="operation", session_id=1, txn_id=1, op_id=3, type="write", key=1, value=1, rows=1, attempt=0, start_ns=9, end_ns=10),
            dict(record_type="transaction", txn_id=1, end_ns=11, status="committed", attempt=0),
            dict(record_type="operation", session_id=2, txn_id=2, op_id=3, type="write", key=2, value=1, rows=1, attempt=0, start_ns=12, end_ns=13),
            dict(record_type="transaction", txn_id=2, end_ns=14, status="committed", attempt=0),
        ]
        outcomes = {"1": "committed", "2": "committed"}
        capture.validate_projection(sessions, events, outcomes, history)
        self.assertEqual([0, 0], capture.controlled_reads(events, history, skew["db_isolation"], sessions=sessions))
        # Out-of-order commit breaks the controlled write-skew interleaving.
        events[5]["end_ns"] = 13
        with self.assertRaisesRegex(ValueError, "Write-skew"):
            capture.controlled_reads(events, history, skew["db_isolation"], sessions=sessions)
        with self.assertRaisesRegex(ValueError, "Write-skew"):
            capture.controlled_reads(events, history, "TRANSACTION_SERIALIZATION", sessions=sessions)

    def test_unknown_verdicts_are_complete_but_do_not_contribute_to_known_timings(self):
        row = dict(expected="unknown", case="free", checker="PolySI", limits_verified=True,
                   checker_ms=20, wall_ms=30, transactions=2, peak_cgroup_bytes=1024)
        rows = [dict(row, status=status) for status in ("accept", "reject", "timeout")]
        self.assertEqual([True, True, False], list(map(completed, rows)))
        summary, _ = summarize(rows)
        self.assertEqual(0, summary[0]["eligible"])
        self.assertEqual(2, summary[0]["completed"])
        self.assertIsNone(summary[0]["wall_ms_median"])
        self.assertEqual({"accept", "reject"}, {r["verdict"] for r in observed_summary(rows)})

    def test_unknown_case_success_disagreement_and_parsed_fingerprint_drift(self):
        history = self.archive / "history.txt"
        history.write_bytes(b"w(1,1,0,0)\n")
        digest = sha256(history)
        case = dict(id="free", history=history.name, expected="unknown", transactions=1, sha256=digest)
        jobs = schedule(dict(repeats=1, checkers=["PolySI", "SMT_SI"]), [case])
        limits = dict(memory_bytes=2048*1024**2, cpu_quota=100000, cpu_period=100000, swap_bytes=0)
        manifest = dict(image_id="test", image_revision="test", cases=[case], jobs=jobs, budget=self.config["budget"])
        write_json(self.archive / "manifest.json", manifest)

        def save(job, verdict, fingerprint):
            folder = self.archive / "runs" / job["id"]
            java = folder / "run_check"
            java.mkdir(parents=True, exist_ok=True)
            (java / "history_source.txt").write_bytes(history.read_bytes())
            check = dict(checker=job["checker"], status=verdict, duration_ms=20, stages_ms={},
                         history_sha256=fingerprint, resolved_isolation="SNAPSHOT_ISOLATION",
                         isolation=("POLYSI+_" if job["checker"] == "SMT_SI" else "")+"SNAPSHOT_ISOLATION")
            write_json(java / "run.json", dict(status="completed", history_source_sha256=digest,
                                               history_sha256=fingerprint, checker_results=[check]))
            write_json(folder / "measurement.json", dict(**job, status=verdict, history_sha256=digest,
                       parsed_sha256=fingerprint, limits=limits, limits_verified=True, stages_ms={}, checker_ms=20,
                       wall_ms=30, peak_cgroup_bytes=1024, result_path="run_check/run.json"))

        self.assertEqual(1, analyze(self.archive))
        self.assertTrue((self.archive / "analysis/timeline.svg").exists())
        self.assertIn("0/2", (self.archive / "analysis/report.md").read_text(encoding="utf-8"))
        for job in jobs:
            save(job, "accept", digest)
        self.assertEqual(0, analyze(self.archive))
        save(jobs[1], "reject", digest)
        self.assertEqual(1, analyze(self.archive))
        report = (self.archive / "analysis/report.md").read_text(encoding="utf-8")
        self.assertIn("Conflicting verdicts on the same input — free", report)
        save(jobs[1], "accept", "b"*64)
        self.assertTrue(all(row["input_mismatch"] for row in collect(self.archive, manifest)))
