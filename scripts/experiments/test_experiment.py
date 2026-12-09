import hashlib
import tempfile
import unittest
from pathlib import Path

from analyze import analyze
from run import classify, expand, load_config, verify_limits, write_json


class ExperimentTest(unittest.TestCase):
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
            self.assertIn(b"Untracked,10", first["stages.csv"])
            self.assertEqual(1, analyze(root))
            self.assertEqual(first, {p.name: p.read_bytes() for p in (root / "analysis").iterdir()})
            history.write_bytes(b"altered")
            with self.assertRaisesRegex(ValueError, "History snapshot mismatch"):
                analyze(root)
