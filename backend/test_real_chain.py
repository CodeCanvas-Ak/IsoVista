"""Real-scale end-to-end backend chain test using a collected Dgraph SI counterexample.

Ordinary Python discovery skips this file unless ISOVISTA_REAL_CHAIN_IT=1. Docker Image CI
runs it once per merge inside the built native runtime image (MonoSAT JNI, shaded JAR, third_party).
"""

import asyncio
import hashlib
import importlib
import io
import json
import os
import queue
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

from fastapi import UploadFile


class RealChainBackendTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        original_cwd = os.getcwd()
        cls.import_tmp = tempfile.TemporaryDirectory()
        os.chdir(cls.import_tmp.name)
        try:
            with mock.patch("threading.Thread"):
                cls.main = importlib.import_module("backend.main")
        finally:
            os.chdir(original_cwd)

    @classmethod
    def tearDownClass(cls):
        cls.import_tmp.cleanup()

    @unittest.skipUnless(
        os.environ.get("ISOVISTA_REAL_CHAIN_IT") == "1",
        "requires the native runtime image and ISOVISTA_REAL_CHAIN_IT=1",
    )
    def test_real_dgraph_si_sample_runs_upload_to_graph_and_archive(self):
        m = self.main
        repo_root = Path(__file__).resolve().parents[1]
        fixture = repo_root / "benchmarks" / "regression" / "si-dgraph-reject" / "history.txt"
        jar = Path(os.environ.get("ISOVISTA_JAR") or (repo_root / "DBTest-1.0-SNAPSHOT-shaded.jar")).resolve()
        self.assertTrue(fixture.is_file(), f"missing real regression sample: {fixture}")
        self.assertTrue(jar.is_file(), f"missing built shaded JAR: {jar}")

        raw = fixture.read_bytes()
        self.assertGreater(len(raw), 100_000, "must exercise a real collected history, not a toy stub")
        expected_sha = hashlib.sha256(raw).hexdigest()

        with tempfile.TemporaryDirectory() as tmp, \
                mock.patch.object(m, "result_path", str(Path(tmp) / "result")), \
                mock.patch.object(m, "workspace_path", str(Path(tmp) / "workspaces")), \
                mock.patch.object(m, "dbtest_path", str(jar)), \
                mock.patch.object(m, "bug_store", m.BugStore(str(Path(tmp) / "result"))), \
                mock.patch.object(m, "run_store", m.RunStore(str(Path(tmp) / "result"))), \
                mock.patch.object(m, "active_runs", {}), \
                mock.patch.object(m, "run_queue", queue.Queue()), \
                mock.patch.dict(os.environ, {"ISOVISTA_ROOT": str(repo_root)}):
            # 1. Real upload endpoint stores the bytes in the isolated workspace.
            upload_resp = asyncio.run(m.upload_file(
                file=UploadFile(file=io.BytesIO(raw), filename="dgraph_si.txt", size=len(raw))
            ))
            self.assertEqual(200, upload_resp.status_code)
            upload_id = json.loads(upload_resp.body)["upload_id"]

            # 2. Real /run endpoint validates options, stages the pinned input and enqueues a run.
            submitted = m.run_task({
                "upload_id": upload_id,
                "workload_skipgeneration": "true",
                "checker_isolation": "SNAPSHOT_ISOLATION",
                "history_type": "text",
                "db_type": "NONE",
                "db_isolation": "NONE",
            })
            self.assertEqual(1, m.run_queue.qsize())
            run = m.run_queue.get_nowait()
            m.run_queue.task_done()
            self.assertEqual(submitted["run_uid"], run.run_uid)

            # 3. Real worker execution spawns `java -jar ... --web-config` and archives verified output.
            m.execute_run(run)
            self.assertEqual("", run.error, run.error)
            self.assertTrue(run.archive_completed)
            self.assertFalse(Path(run.work_dir).exists(), "per-run workspace must be cleaned after archiving")

            result_dir = Path(run.result_dir)
            metadata = json.loads((result_dir / "metadata.json").read_text(encoding="utf-8"))
            manifest = json.loads((result_dir / "run.json").read_text(encoding="utf-8"))
            self.assertEqual("Finished", metadata["status"])
            self.assertEqual("completed", manifest["status"])
            self.assertGreaterEqual(metadata["bug_count"], 1, "Dgraph SI counterexample must produce at least one bug")
            self.assertEqual(expected_sha, manifest["history_source_sha256"])
            self.assertEqual(expected_sha, hashlib.sha256((result_dir / "history_source.txt").read_bytes()).hexdigest())

            # 4. Indexes publish real bugs and the graph endpoint renders a non-empty conflict graph.
            bugs = asyncio.run(m.get_bug_list())
            self.assertGreaterEqual(len(bugs), 1)
            bug = bugs[0]
            view = asyncio.run(m.view_bug(bug.bug_uid))
            self.assertEqual(run.run_uid, view["context"]["run_uid"])
            self.assertEqual("PolySI", view["context"]["checker"])
            self.assertTrue(view["nodes"], f"expected conflict graph nodes, got view keys {sorted(view)}: {view.get('message')}")
            self.assertTrue(view["edges"], "expected conflict graph edges")

            # 5. Run download returns the verified archive (including byte-identical history) in a zip.
            archive = asyncio.run(m.download_run(run.run_uid))
            try:
                with zipfile.ZipFile(archive.path) as contents:
                    names = contents.namelist()
                    self.assertIn("metadata.json", names)
                    self.assertIn("history_source.txt", names)
                    self.assertEqual(raw, contents.read("history_source.txt"))
                    archived_meta = json.loads(contents.read("metadata.json"))
                    self.assertEqual("Finished", archived_meta["status"])
            finally:
                if archive.background is not None:
                    asyncio.run(archive.background())


if __name__ == "__main__":
    unittest.main()
