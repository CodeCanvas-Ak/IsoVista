import contextlib
import io
import json
from pathlib import Path
import subprocess
import sys
from types import SimpleNamespace
import tempfile
import unittest

from backend import jdbc_cleanup


class CleanupInspectionTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.uid = "run_" + "1" * 32
        self.table = "dbtest.variables_" + "a" * 32
        self.workspace = self.root / "workspaces" / self.uid
        self.workspace.mkdir(parents=True)
        self.archive = self.root / "result" / self.uid
        self.archive.mkdir(parents=True)

    def cli(self, *args):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = jdbc_cleanup.main(["--root", str(self.root), *args])
        return SimpleNamespace(returncode=code, stdout=out.getvalue(), stderr=err.getvalue())

    def test_cli_subprocess_entry_point_once(self):
        result = subprocess.run([sys.executable, jdbc_cleanup.__file__, "--root", str(self.root)],
                                text=True, capture_output=True, timeout=10)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual({"candidates": [], "issues": []}, json.loads(result.stdout))

    def test_orphan_is_not_a_deletion_instruction_or_proof_of_presence(self):
        marker = self.workspace / (self.table + ".pending")
        marker.touch()
        (self.workspace / "dbtest.variables_other.pending").touch()
        (self.workspace / ("dbtest.variables_" + "b" * 32 + ".pending")).mkdir()
        (self.workspace / "config.properties").write_text("db.password=never-print")
        inventory = self.root / "names.txt"
        for names, expected in [(None, "unchecked"), ("keep_me", "not_visible"),
                                ("keep_me\n" + self.table.split(".")[1], "visible")]:
            args = []
            if names is not None:
                inventory.write_text(names, encoding="utf-8-sig")
                args = ["--inventory", str(inventory)]
            output = self.cli("--run", self.uid, *args)
            self.assertEqual(1, output.returncode, output.stderr)
            self.assertEqual({"issues": [], "candidates": [dict(run_uid=self.uid, table=self.table,
                             evidence=["workspace"], inventory=expected)]}, json.loads(output.stdout))
            self.assertTrue(marker.exists())

    def test_duplicate_evidence_is_merged_and_invalid_archives_are_reported(self):
        (self.workspace / (self.table + ".pending")).touch()
        entry = dict(run_id=self.uid, error=jdbc_cleanup.WARNING + self.table)
        for filename, status in (("metadata.json", "Stopped"), ("run.json", "stopped")):
            (self.archive / filename).write_text(json.dumps(dict(entry, status=status)))
        rows, issues = jdbc_cleanup.inspect_root(self.root)
        self.assertEqual([], issues)
        self.assertEqual({(self.uid, self.table): ["workspace", "metadata.json", "run.json"]}, rows)
        (self.archive / "metadata.json").write_text("{")
        (self.archive / "run.json").write_text(json.dumps(dict(entry, status="failed", run_id="wrong")))
        output = self.cli()
        self.assertEqual(2, output.returncode)
        self.assertEqual(2, len(json.loads(output.stdout)["issues"]))

    def test_missing_run_does_not_report_a_clean_scan(self):
        self.assertEqual(0, self.cli().returncode)
        self.assertEqual(2, self.cli("--run", "run_" + "2" * 32).returncode)
        self.assertEqual(2, self.cli("--run", "../workspaces").returncode)
