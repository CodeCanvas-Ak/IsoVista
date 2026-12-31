import hashlib
import tempfile
import unittest
from pathlib import Path

from analyze import analyze, phase_table, summarize, table_stats
from run import classify, expand, load_config, verify_limits, write_json


class ExperimentTest(unittest.TestCase):
    def test_phase_percentiles_stay_separate_by_verdict_and_ignore_missing_phases(self):
        rows = [dict(id=str(i), status=status) for i, status in enumerate(["accept", "reject", "accept"])]
        stages = [dict(id=str(i), case="free", checker="Viper", stage="Solving", ms=ms)
                  for i, ms in enumerate([0, 100])]
        lines = phase_table(stages, rows)
        self.assertIn("| free | Viper | accept | Solving | 1 | 0 | 0 |", lines)
        self.assertIn("| free | Viper | reject | Solving | 1 | 100 | 100 |", lines)

    def test_mixed_expectations_keep_verified_observed_phases_separate(self):
        base = dict(checker="PolySI", transactions=2, expected="unknown", case="free",
                    limits_verified=True, status="reject", checker_ms=25, stages_ms={"Solve": 20})
        rows = [dict(base, id="known", case="control", expected="reject"),
                dict(base, id="wrong", case="control", expected="reject", status="accept"),
                dict(base, id="observed"), dict(base, id="other", status="accept"),
                dict(base, id="timeout", status="timeout"), dict(base, id="mismatch", input_mismatch=True),
                dict(base, id="unverified", limits_verified=False)]
        summary, phases = summarize(rows)
        self.assertEqual([1, 0], [group["eligible"] for group in summary])
        self.assertEqual({"known", "observed", "other"}, {phase["id"] for phase in phases})
        for verdict in ("accept", "reject"):
            self.assertIn(f"| free | PolySI | {verdict} | Solve | 1 | 20 | 20 |", phase_table(phases, rows))

    def test_nearest_rank_counts_only_measured_values(self):
        rows = [{"cpu_ms": n} for n in range(20, 0, -1)] + [{}, {"cpu_ms": None}]
        stats = table_stats(rows, "cpu_ms")
        self.assertEqual((20, 10.5, 19, 20), (stats["cpu_ms_count"], stats["cpu_ms_median"],
                                             stats["cpu_ms_p95"], stats["cpu_ms_max"]))
        self.assertEqual(20, table_stats(rows[:5], "cpu_ms")["cpu_ms_p95"])
        self.assertIsNone(table_stats(rows, "absent")["absent_p95"])

    def test_tail_excludes_timeouts_mismatches_and_unverified_limits(self):
        base = dict(case="fixture", checker="Viper", transactions=2, expected="reject",
                    status="reject", wall_ms=240000, limits_verified=True)
        rows = [dict(base, wall_ms=100, cpu_ms=90), dict(base, wall_ms=200),
                dict(base, status="timeout"), dict(base, status="accept"),
                dict(base, limits_verified=False), dict(base, input_mismatch=True)]
        summary, _ = summarize(rows)
        row = summary[0]
        self.assertEqual((6, 2, 1), (row["total"], row["eligible"], row["timeouts"]))
        self.assertEqual((150, 200, 1), (row["wall_ms_median"], row["wall_ms_p95"], row["cpu_ms_count"]))

    def test_matrix_rotates_checker_order_and_keeps_input_identity(self):
        config = load_config(Path("benchmarks/experiments/si-comparison.yaml"))
        cases, jobs = expand(config)
        self.assertEqual(18, len(jobs))
        self.assertEqual(18, len({job["id"] for job in jobs}))
        self.assertEqual(2, len({case["sha256"] for case in cases}))
        self.assertNotEqual(jobs[0]["checker"], jobs[6]["checker"])

    def test_deadline_and_oom_are_distinct_from_solver_verdicts(self):
        budget = {"memory_mib": 128, "cpus": 1}
        limits = {"memory_bytes": 128 * 1024 ** 2, "swap_bytes": 0, "cpu_quota": 100000, "cpu_period": 100000}
        self.assertTrue(verify_limits(limits, budget))
        self.assertFalse(verify_limits({**limits, "swap_bytes": 1}, budget))
        state = {"OOMKilled": False, "ExitCode": 137}
        self.assertEqual("timeout", classify({"limits_verified": True}, True, state, {})[0])
        self.assertEqual("oom", classify({"limits_verified": True}, False, state, {"oom_kill": 1})[0])
        self.assertEqual("timeout", classify({"limits_verified": False}, True, state, {})[0])

    def test_analysis_is_repeatable_and_reports_nonconclusive_rows(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            history = root / "history.txt"
            history.write_bytes(b"w(1,1,0,0)\n")
            digest = hashlib.sha256(history.read_bytes()).hexdigest()
            jobs = [{"id": f"test-{repeat}", "case": "test", "checker": "PolySI", "repeat": repeat}
                    for repeat in range(1, 4)]
            write_json(root / "manifest.json", {
                "image_id": "sha256:example", "image_revision": "example", "jobs": jobs,
                "cases": [{"id": "test", "history": history.name, "sha256": digest, "expected": "accept",
                           "transactions": 1}],
                "budget": {"timeout_ms": 100, "memory_mib": 128, "cpus": 1},
            })
            for job, status in zip(jobs, ("accept", "timeout")):
                folder = root / "runs" / job["id"]
                folder.mkdir(parents=True)
                stages = {"Solving": 20}
                java_dir = folder / "run_check"
                java_dir.mkdir()
                (java_dir / "history_source.txt").write_bytes(history.read_bytes())
                write_json(java_dir / "run.json", {"history_source_sha256": digest, "checker_results": [
                    {"checker": "PolySI", "status": status, "duration_ms": 30, "stages_ms": stages}]})
                write_json(folder / "measurement.json", {
                    **job, "status": status, "history_sha256": digest, "limits_verified": True,
                    "wall_ms": 90, "checker_ms": 30, "peak_cgroup_bytes": 32000, "stages_ms": stages,
                    "result_path": "run_check/run.json", "limits": {
                        "memory_bytes": 128 * 1024 ** 2, "swap_bytes": 0, "cpu_quota": 100000, "cpu_period": 100000},
                })
            self.assertEqual(1, analyze(root))
            first = {p.name: p.read_bytes() for p in (root / "analysis").iterdir()}
            self.assertIn(b"accept=1, missing=1, timeout=1", first["report.md"])
            self.assertIn(b"| test | PolySI | 1/3 | 1 | 90.0 / 90.0 | 30.0 / 30.0 |", first["report.md"])
            self.assertIn(b"Untracked,10", first["stages.csv"])
            self.assertEqual(1, analyze(root))
            self.assertEqual(first, {p.name: p.read_bytes() for p in (root / "analysis").iterdir()})
            history.write_bytes(b"altered")
            with self.assertRaisesRegex(ValueError, "History snapshot mismatch"):
                analyze(root)

    def test_classify_priority_shared_cgroup_missing_counters_and_concurrent_isolation(self):
        # OOM beats simultaneous timeout (host deadline + OOMKilled, or checker OOM + deadline).
        self.assertEqual("oom", classify({"limits_verified": True}, True,
                                         {"OOMKilled": True, "ExitCode": 137}, {})[0])
        self.assertEqual("oom", classify({"limits_verified": True, "checker_status": "oom"}, True,
                                         {"OOMKilled": False, "ExitCode": 137}, {})[0])
        # Bare 137 without OOM evidence and without deadline is error, never OOM.
        bare = classify({"limits_verified": True}, False, {"OOMKilled": False, "ExitCode": 137}, {})
        self.assertEqual("error", bare[0])
        self.assertIn("137", bare[1])
        # Shared cgroup oom_kill increment is a clue only and must not override to oom.
        shared = {"limits_verified": True, "cgroup_exclusive": 0}
        usage_shared = {"oom_kill": 7}
        self.assertEqual("error", classify(shared, False, {"OOMKilled": False, "ExitCode": 137}, usage_shared)[0])
        self.assertEqual(7, shared.get("shared_cgroup_oom_kill_clue"))
        self.assertEqual({"oom_kill": 7}, usage_shared, "classify must not mutate caller usage dict")
        self.assertEqual("completed", classify({"limits_verified": True, "cgroup_shared": True}, False,
                                               {"OOMKilled": False, "ExitCode": 0}, {"oom_kill": 3})[0])
        # Missing or None counters must be handled safely (no crash, no false OOM).
        for u in ({}, {"oom_kill": None}, {"oom_counter_available": 0}):
            self.assertEqual("completed", classify({"limits_verified": True}, False,
                                                   {"OOMKilled": False, "ExitCode": 0}, u)[0])
            self.assertEqual("error", classify({"limits_verified": True}, False,
                                               {"OOMKilled": False, "ExitCode": 137}, u)[0])
        # Checker timeout without OOM is timeout (also ahead of limits_verified).
        self.assertEqual("timeout", classify({"limits_verified": False, "checker_status": "timeout"}, False,
                                             {"OOMKilled": False, "ExitCode": 0}, {})[0])
        # Two independent concurrent job states do not cross-attribute OOM.
        job_a = {"limits_verified": True, "checker_status": "oom"}
        job_b = {"limits_verified": True}
        self.assertEqual("oom", classify(job_a, False, {"OOMKilled": False, "ExitCode": 1}, {})[0])
        self.assertEqual("error", classify(job_b, False, {"OOMKilled": False, "ExitCode": 137}, {})[0])

    def _published_fixture(self, root, checker_status="accept"):
        from protocol import CAPABILITIES
        budget = {"timeout_ms": 60000, "memory_mib": 256, "cpus": 1}
        limits = {"memory_bytes": 256 * 1024 ** 2, "swap_bytes": 0, "cpu_quota": 100000, "cpu_period": 100000}
        job = {"id": "case-PolySI-001", "case": "case", "checker": "PolySI", "repeat": 1}
        history = root / "input.txt"
        history.write_bytes(b"w(1,1,1,0)\nr(1,1,1,0)\n")
        digest = hashlib.sha256(history.read_bytes()).hexdigest()
        case = {"id": "case", "sha256": digest}
        folder = root / "runs" / job["id"]
        java_dir = folder / "run_check"
        java_dir.mkdir(parents=True)
        (java_dir / "history_source.txt").write_bytes(history.read_bytes())
        cap = CAPABILITIES[job["checker"]]
        check = {"checker": job["checker"], "isolation": cap["isolation"],
                 "resolved_isolation": cap["resolved_isolation"], "history_sha256": digest,
                 "status": checker_status, "duration_ms": 42, "stages_ms": {"Solve": 20},
                 "error": "oom detail" if checker_status == "oom" else None}
        write_json(java_dir / "run.json", {
            "status": "completed", "history_source_sha256": digest, "history_sha256": digest,
            "checker_results": [check],
        })
        write_json(java_dir / "metadata.json", {"status": "Finished"})
        row = {**job, "status": "timeout", "detail": "Container exceeded the wall-time limit",
               "limits": limits, "limits_verified": True, "history_sha256": digest,
               "wall_ms": 60010, "host_deadline_expired": True}
        return budget, case, job, folder, java_dir, row

    def test_deadline_race_preserves_only_fully_published_verified_verdicts(self):
        from analyze import validate_measurement
        from run import attach_checker_result

        # Case 1: complete published accept + metadata Finished -> preserve accept over outer timeout, passes validator.
        with tempfile.TemporaryDirectory() as temp:
            budget, case, job, folder, java_dir, row = self._published_fixture(Path(temp), "accept")
            attach_checker_result(folder, case, job, row)
            self.assertEqual("accept", row["status"])
            self.assertTrue(row["deadline_race_verdict_preserved"])
            validate_measurement(folder, case, job, budget, row)

        # Case 2: container OOM evidence (status oom) is NOT overwritten by checker accept.
        with tempfile.TemporaryDirectory() as temp:
            budget, case, job, folder, java_dir, row = self._published_fixture(Path(temp), "accept")
            row["status"] = "oom"
            attach_checker_result(folder, case, job, row)
            self.assertEqual("oom", row["status"])
            validate_measurement(folder, case, job, budget, row)

        # Case 3: metadata.json absent (unpublished/partial archive) -> keep timeout, do not guess verdict.
        with tempfile.TemporaryDirectory() as temp:
            budget, case, job, folder, java_dir, row = self._published_fixture(Path(temp), "accept")
            (java_dir / "metadata.json").unlink()
            attach_checker_result(folder, case, job, row)
            self.assertEqual("timeout", row["status"])
            validate_measurement(folder, case, job, budget, row)

        # Case 4: checker reported OOM in published run.json + outer timeout -> promote to oom.
        with tempfile.TemporaryDirectory() as temp:
            budget, case, job, folder, java_dir, row = self._published_fixture(Path(temp), "oom")
            attach_checker_result(folder, case, job, row)
            self.assertEqual("oom", row["status"])
            validate_measurement(folder, case, job, budget, row)

        # Case 5: malformed run.json / verify_checker ValueError is contained (never bubbles out of run_job).
        with tempfile.TemporaryDirectory() as temp:
            budget, case, job, folder, java_dir, row = self._published_fixture(Path(temp), "accept")
            (java_dir / "run.json").write_text("{broken json", encoding="utf-8")
            row["status"] = "completed"
            attach_checker_result(folder, case, job, row)
            self.assertEqual("error", row["status"])
            validate_measurement(folder, case, job, budget, row)

        # Case 6: attach_checker_result must survive verify_checker ValueError explicitly.
        with tempfile.TemporaryDirectory() as temp:
            budget, case, job, folder, java_dir, row = self._published_fixture(Path(temp), "accept")
            row["status"] = "completed"
            import run as run_module
            from unittest import mock
            with mock.patch.object(run_module, "verify_checker", side_effect=ValueError("mismatch")):
                attach_checker_result(folder, case, job, row)
            self.assertEqual("error", row["status"])
            validate_measurement(folder, case, job, budget, row)
