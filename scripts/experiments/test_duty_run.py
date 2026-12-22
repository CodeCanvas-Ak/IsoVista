import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from duty_run import prepare
from predicate import read


def write_image_ids(folder, payload):
    folder.mkdir(parents=True, exist_ok=True)
    (folder / "images.json").write_text(json.dumps(payload), encoding="utf-8")


class DutyEnvironmentTest(unittest.TestCase):
    def test_drift_requires_an_explicit_comparison_and_offline_never_inspects_docker(self):
        with tempfile.TemporaryDirectory() as folder, patch("duty_run.docker_json") as inspect:
            base = Path(folder)

            def invoke(name, *args):
                with patch("sys.argv", ["duty", "--output", str(base / name), *args]):
                    prepare(__file__, "test", "local")

            inspect.return_value = [{"Id": "original"}]
            invoke("capture")
            source = str(base / "capture")
            inspect.return_value = [{"Id": "changed"}]
            with self.assertRaises(SystemExit):
                invoke("blocked", "--recheck", source)
            self.assertFalse((base / "blocked").exists())
            invoke("compare", "--recheck", source, "--allow-version-change")
            self.assertEqual(["image"], read(base / "compare/environment.json")["changes"])
            inspect.reset_mock()
            invoke("report", "--report-only", source)
            inspect.assert_not_called()

    def test_legacy_journal_recheck_reads_checker_cli_and_ignores_source_cli(self):
        script = Path(__file__).with_name("db9_duty.py")
        with tempfile.TemporaryDirectory() as folder, patch("duty_run.docker_json") as inspect:
            base = Path(folder)
            source = base / "legacy-journal"
            write_image_ids(source, {"source_cli": "sha256:capture-only", "checker_cli": "sha256:checker-a",
                                     "mode": "live"})

            def invoke(name, *args):
                with patch("sys.argv", ["db9", "--output", str(base / name), *args]):
                    prepare(str(script), "test", "local", journal=True)

            inspect.return_value = [{"Id": "sha256:checker-a"}]
            invoke("matching", "--recheck", str(source))
            env = read(base / "matching/environment.json")
            self.assertEqual("recheck", env["mode"])
            self.assertEqual(["scripts_unknown"], env["changes"])

            inspect.return_value = [{"Id": "sha256:checker-b"}]
            with self.assertRaises(SystemExit):
                invoke("blocked", "--recheck", str(source))
            self.assertFalse((base / "blocked").exists())
            invoke("override", "--recheck", str(source), "--allow-version-change")
            self.assertEqual(["scripts_unknown", "image"],
                             read(base / "override/environment.json")["changes"])

    def test_legacy_missing_image_metadata_is_not_reported_as_image_change(self):
        script = Path(__file__).with_name("oceanbase_duty.py")
        with tempfile.TemporaryDirectory() as folder, patch("duty_run.docker_json") as inspect:
            base = Path(folder)
            inspect.return_value = [{"Id": "sha256:checker-a"}]

            no_images = base / "legacy-no-images"
            no_images.mkdir()
            (no_images / "report.md").write_text("legacy", encoding="utf-8")
            partial = base / "legacy-server-only"
            write_image_ids(partial, {"oceanbase": "sha256:server-only"})

            for index, source in enumerate((no_images, partial)):
                out = base / f"recheck-{index}"
                with patch("sys.argv", ["ob", "--output", str(out), "--recheck", str(source)]):
                    prepare(str(script), "test", "local")
                self.assertEqual(["scripts_unknown"], read(out / "environment.json")["changes"])

    def test_legacy_tidb_recheck_reads_optimistic_and_pessimistic_images(self):
        script = Path(__file__).with_name("tidb_duty.py")
        with tempfile.TemporaryDirectory() as folder, patch("duty_run.docker_json") as inspect:
            base = Path(folder)
            source = base / "legacy-tidb"
            write_image_ids(source / "optimistic", {"cli": "sha256:img", "mode": "optimistic"})
            write_image_ids(source / "pessimistic", {"cli": "sha256:img", "mode": "pessimistic"})
            inspect.return_value = [{"Id": "sha256:img"}]

            out_ok = base / "ok"
            with patch("sys.argv", ["tidb", "--output", str(out_ok), "--recheck", str(source)]):
                prepare(str(script), "test", "local")
            self.assertEqual(["scripts_unknown"], read(out_ok / "environment.json")["changes"])

            write_image_ids(source / "pessimistic", {"cli": "sha256:other", "mode": "pessimistic"})
            with patch("sys.argv", ["tidb", "--output", str(base / "drift"), "--recheck", str(source)]):
                with self.assertRaises(SystemExit):
                    prepare(str(script), "test", "local")
