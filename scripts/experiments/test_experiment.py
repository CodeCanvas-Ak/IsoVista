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
