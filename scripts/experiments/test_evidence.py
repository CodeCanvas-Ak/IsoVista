import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import analyze
import evidence
import run


ROOT = Path(__file__).resolve().parents[2]


def _make_legacy_archive(root):
    """Build an offline-analyzable archive with a pre-P4 manifest (legacy runner_sha256, no evidence_sha256)."""
    root.mkdir(parents=True, exist_ok=True)
    history = root / "history.txt"
    history.write_bytes(b"w(1,1,0,0)\n")
    digest = hashlib.sha256(history.read_bytes()).hexdigest()
    jobs = [{"id": f"test-{repeat}", "case": "test", "checker": "PolySI", "repeat": repeat}
            for repeat in range(1, 4)]
    run.write_json(root / "manifest.json", {
        "image_id": "sha256:example", "image_revision": "example", "jobs": jobs,
        "runner_sha256": "0" * 64,
        "cases": [{"id": "test", "history": history.name, "sha256": digest, "expected": "accept",
                   "transactions": 1}],
        "budget": {"timeout_ms": 100, "memory_mib": 128, "cpus": 1},
    })
    for job, status in zip(jobs, ("accept", "timeout", "missing")):
        if status == "missing":
            continue
        folder = root / "runs" / job["id"]
        folder.mkdir(parents=True)
        stages = {"Solving": 20}
        java_dir = folder / "run_check"
        java_dir.mkdir()
        (java_dir / "history_source.txt").write_bytes(history.read_bytes())
        run.write_json(java_dir / "run.json", {"history_source_sha256": digest, "checker_results": [
            {"checker": "PolySI", "status": status, "duration_ms": 30, "stages_ms": stages}]})
        run.write_json(folder / "measurement.json", {
            **job, "status": status, "history_sha256": digest, "limits_verified": True,
            "wall_ms": 90, "checker_ms": 30, "peak_cgroup_bytes": 32000, "stages_ms": stages,
            "result_path": "run_check/run.json", "limits": {
                "memory_bytes": 128 * 1024 ** 2, "swap_bytes": 0, "cpu_quota": 100000, "cpu_period": 100000},
        })
    return root


class EvidenceModuleTest(unittest.TestCase):
    def test_pure_symbols_are_shared_objects_between_evidence_and_analyze(self):
        for name in ("load", "sha256", "verify_limits", "validate_measurement", "save_csv", "verify_inputs",
                     "verify_evidence", "verify_experiment", "collect", "completed",
                     "VERDICTS", "METRICS", "STATUSES"):
            self.assertIs(getattr(evidence, name), getattr(analyze, name), name)
        self.assertIs(evidence.write_json, run.write_json)
        for name in ("classify", "attach_checker_result", "read_published_checker", "expand", "schedule"):
            self.assertTrue(hasattr(run, name), name)
        source = (Path(evidence.__file__)).read_text(encoding="utf-8")
        self.assertNotIn("matplotlib", source)

    def test_cli_flags_unchanged(self):
        for script, flags in (("run.py", ("--output", "--resume")), ("analyze.py", ("archive",))):
            done = subprocess.run([sys.executable, "-B", str(Path(run.__file__).with_name(script)), "--help"],
                                  capture_output=True, text=True, timeout=30)
            self.assertEqual(0, done.returncode, done.stderr)
            for flag in flags:
                self.assertIn(flag, done.stdout)

    def test_offline_archive_analysis_without_matplotlib_and_legacy_manifest(self):
        with tempfile.TemporaryDirectory() as tmp:
            archive = _make_legacy_archive(Path(tmp) / "archive")
            exp_dir = Path(run.__file__).resolve().parent
            code = f"""
import sys
class BlockMatplotlib:
    def find_spec(self, fullname, path=None, target=None):
        if fullname == "matplotlib" or fullname.startswith("matplotlib."):
            raise ImportError("matplotlib intentionally blocked in offline test")
        return None
sys.meta_path.insert(0, BlockMatplotlib())
sys.path.insert(0, {str(exp_dir)!r})
import run
assert "analyze" not in sys.modules, "run must not import analyze at module load time"
assert "matplotlib" not in sys.modules, "run must not import matplotlib at module load time"
import evidence, capture, verify_delivery
assert "matplotlib" not in sys.modules, "pure modules must not import matplotlib"
import analyze
assert "matplotlib" not in sys.modules, "analyze must degrade gracefully without matplotlib"
archive = {str(archive)!r}
from pathlib import Path
root = Path(archive)
rc = analyze.analyze(root)
assert rc == 1, rc
analysis_dir = root / "analysis"
assert (analysis_dir / "summary.csv").is_file()
assert (analysis_dir / "measurements.csv").is_file()
report = (analysis_dir / "report.md").read_text(encoding="utf-8")
assert "accept=1, missing=1, timeout=1" in report, report[:500]
assert ".svg)" not in report, "offline report must not reference SVGs that were not generated"
assert not list(analysis_dir.glob("*.svg")), "offline analysis must not write SVG files"
assert "matplotlib" not in sys.modules
print("OFFLINE_ANALYZE_OK")
"""
            done = subprocess.run([sys.executable, "-B", "-c", code], capture_output=True, text=True, timeout=120)
            self.assertEqual(0, done.returncode, done.stdout + "\n" + done.stderr)
            self.assertIn("OFFLINE_ANALYZE_OK", done.stdout)

    def test_resume_rejects_cross_runner_cross_evidence_and_legacy_manifest(self):
        config_path = (ROOT / "benchmarks/experiments/si-comparison.yaml").resolve()
        config = run.load_config(config_path)

        def fake_docker_json(*args):
            if args and args[0] == "image":
                return [{"Id": "sha256:fakeimage", "Config": {"Env": ["ISOVISTA_COMMIT=testsha"]}}]
            return {"ServerVersion": "27.0.0", "OperatingSystem": "Linux", "CgroupVersion": "2"}

        with tempfile.TemporaryDirectory() as tmp:
            archive = Path(tmp) / "archive"
            archive.mkdir()
            with mock.patch.object(run, "docker_json", side_effect=fake_docker_json), \
                    mock.patch("subprocess.check_output", return_value="model name: test-cpu\n"):
                plan = run.prepare(config_path, config, archive, resume=False)
                self.assertEqual(run.EVIDENCE_SHA256, plan["evidence_sha256"])
                self.assertEqual(run.RUNNER_SHA256, plan["runner_sha256"])
                self.assertRegex(plan["evidence_sha256"], r"^[0-9a-f]{64}$")
                # Identical execution version resumes cleanly.
                run.prepare(config_path, config, archive, resume=True)

                with mock.patch.object(run, "EVIDENCE_SHA256", "f" * 64):
                    with self.assertRaisesRegex(ValueError, "Resume requires the same runner"):
                        run.prepare(config_path, config, archive, resume=True)
                with mock.patch.object(run, "RUNNER_SHA256", "e" * 64):
                    with self.assertRaisesRegex(ValueError, "Resume requires the same runner"):
                        run.prepare(config_path, config, archive, resume=True)

                # Pre-P4 manifest lacks evidence_sha256: treated as a different execution version.
                manifest_path = archive / "manifest.json"
                legacy = json.loads(manifest_path.read_text(encoding="utf-8"))
                legacy.pop("evidence_sha256")
                legacy["runner_sha256"] = "0" * 64
                manifest_path.write_text(json.dumps(legacy, indent=2) + "\n", encoding="utf-8")
                with self.assertRaisesRegex(ValueError, "Resume requires the same runner"):
                    run.prepare(config_path, config, archive, resume=True)


if __name__ == "__main__":
    unittest.main()
