import asyncio
import hashlib
import importlib
import io
import json
import os
import queue
import re
import shutil
import sys
import tempfile
import threading
import time
import unittest
import zipfile
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

from fastapi import HTTPException, UploadFile


class BackendMainTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.original_cwd = os.getcwd()
        cls.import_dir = tempfile.TemporaryDirectory()
        os.chdir(cls.import_dir.name)
        try:
            with mock.patch("threading.Thread") as thread:
                cls.main = importlib.import_module("backend.main")
                thread.return_value.start.assert_called_once_with()
        finally:
            os.chdir(cls.original_cwd)

    @classmethod
    def tearDownClass(cls):
        cls.import_dir.cleanup()

    @staticmethod
    def write_run(root, name="run_1", timestamp=1, bug_count=1, history_count=2):
        run_dir = root / name
        bug_dir = run_dir / "bug_0"
        bug_dir.mkdir(parents=True)
        metadata = {
            "bug_count": bug_count,
            "history_count": history_count,
            "db_type": "MYSQL",
            "db_isolation": "TRANSACTION_SERIALIZATION",
            "checker_isolation": "['SNAPSHOT_ISOLATION']",
            "timestamp": timestamp,
        }
        (run_dir / "metadata.json").write_text(json.dumps(metadata), encoding="utf-8")
        return run_dir

    def test_bug_store_rescan_replaces_counts_and_index(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            run_dir = self.write_run(root)
            store = self.main.BugStore(tmp)

            store.scan()
            store.scan()

            self.assertEqual(1, store.bug_count)
            self.assertEqual(2, store.hist_count)
            self.assertEqual(1, len(store.bug_map))

            shutil.rmtree(run_dir)
            store.scan()
            self.assertEqual(0, store.bug_count)
            self.assertEqual(0, store.hist_count)
            self.assertEqual({}, store.bug_map)

    def test_run_store_rescan_does_not_accumulate_runs(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            self.write_run(root)
            store = self.main.RunStore(tmp)

            store.scan()
            store.scan()
            self.assertEqual(1, store.run_count)
            self.assertEqual(1, len(store.run_map))

            self.write_run(root, name="run_2", timestamp=2, bug_count=0)
            store.scan()
            self.assertEqual(2, store.run_count)
            self.assertEqual(2, len(store.run_map))

    def test_archive_routes_keep_stable_identity_when_numeric_order_changes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            run_dir = self.write_run(root, name="run_original", timestamp=2)
            metadata_path = run_dir / "metadata.json"
            metadata = json.loads(metadata_path.read_text(encoding="utf-8"))
            metadata["checker_results"] = [{"checker": "PolySI", "status": "timeout"}]
            metadata_path.write_text(json.dumps(metadata), encoding="utf-8")
            run_store = self.main.RunStore(tmp)
            bug_store = self.main.BugStore(tmp)
            run_store.scan()
            bug_store.scan()
            bug_uid = bug_store.get(1).bug_uid
            self.write_run(root, name="run_earlier", timestamp=1)
            run_store.scan()
            bug_store.scan()
            self.assertEqual("run_earlier", run_store.get("1").run_uid)
            self.assertEqual(2, bug_store.get(bug_uid).bug_id)
            with mock.patch.object(self.main, "run_store", run_store):
                record = asyncio.run(self.main.get_run("run_original"))
                self.assertEqual(metadata["checker_results"], record.checker_results)
                archive = asyncio.run(self.main.download_run("run_original"))
                try:
                    with zipfile.ZipFile(archive.path) as contents:
                        self.assertEqual(metadata, json.loads(contents.read("metadata.json")))
                finally:
                    asyncio.run(archive.background())

    def test_run_without_profile_returns_none(self):
        with tempfile.TemporaryDirectory() as tmp:
            run = self.main.Run(1, "MYSQL", "SER", "SI", 1, 1, 0, tmp)
            self.assertEqual([], run.profile_path_list)
            store = SimpleNamespace(get=lambda run_id: run)
            with mock.patch.object(self.main, "run_store", store):
                self.assertIsNone(asyncio.run(self.main.get_profile(1)))

    def test_run_rejects_empty_body(self):
        for params in (None, {}, []):
            with self.subTest(params=params), self.assertRaises(HTTPException) as error:
                self.main.run_task(params)
            self.assertEqual(400, error.exception.status_code)

    def test_stop_without_active_process_returns_conflict(self):
        with mock.patch.object(self.main, "active_runs", {}):
            response = asyncio.run(self.main.stop_run())
        self.assertEqual(409, response.status_code)

    def test_worker_start_failure_records_failed_run_and_resets_state(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            result_path = root / "result"
            with mock.patch.object(self.main, "result_path", str(result_path)), \
                    mock.patch.object(self.main, "workspace_path", str(root / "workspaces")), \
                    mock.patch.object(self.main, "bug_store", self.main.BugStore(str(result_path))), \
                    mock.patch.object(self.main, "run_store", self.main.RunStore(str(result_path))), \
                    mock.patch.object(self.main.subprocess, "Popen", side_effect=FileNotFoundError("java")):
                run = self.main.new_run("db.type=MYSQL\ndb.isolation=SER\nchecker.isolation=[]\nworkload.history=1\n")
                self.main.execute_run(run)

            metadata_files = list(result_path.glob("run_*/metadata.json"))
            self.assertEqual(1, len(metadata_files))
            metadata = json.loads(metadata_files[0].read_text(encoding="utf-8"))
            self.assertEqual("Failed", metadata["status"])
            self.assertIn("java", metadata["error"])

        self.assertEqual({}, self.main.active_runs)

    def test_nonzero_java_exit_records_failed_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            result_path = root / "result"
            process = mock.Mock()
            process.wait.return_value = 7
            with mock.patch.object(self.main, "result_path", str(result_path)), \
                    mock.patch.object(self.main, "workspace_path", str(root / "workspaces")), \
                    mock.patch.object(self.main, "bug_store", self.main.BugStore(str(result_path))), \
                    mock.patch.object(self.main, "run_store", self.main.RunStore(str(result_path))), \
                    mock.patch.object(self.main.subprocess, "Popen", return_value=process):
                self.main.execute_run(self.main.new_run("db.type=MYSQL\ndb.password=secret\n"))

            metadata_path = next(result_path.glob("run_*/metadata.json"))
            metadata = json.loads(metadata_path.read_text(encoding="utf-8"))
            self.assertEqual("Failed", metadata["status"])
            self.assertIn("code 7", metadata["error"])
            archived_config = (metadata_path.parent / "config.properties").read_text(encoding="utf-8")
            self.assertNotIn("db.password", archived_config)
            self.assertNotIn("secret", archived_config)

    def test_broken_configuration_pipe_fails_without_staging_secrets(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            result = str(root / "result")
            process = mock.Mock()
            process.stdin.write.side_effect = BrokenPipeError("private-value")
            with mock.patch.multiple(self.main, result_path=result, workspace_path=str(root / "workspaces"),
                                     active_runs={}, run_store=self.main.RunStore(result),
                                     bug_store=self.main.BugStore(result)), \
                    mock.patch.object(self.main.subprocess, "Popen", return_value=process):
                run = self.main.new_run("db.type=MYSQL\ndb.password=private-value\n")
                self.main.register_run(run)
                self.main.execute_run(run)
                self.assertEqual({}, self.main.active_runs)
                self.assertTrue(run.done_event.is_set())
                process.terminate.assert_called_once_with()
                process.stdin.close.assert_called_once_with()
                self.assertFalse(Path(run.work_dir).exists())
                archive = Path(run.result_dir)
                metadata = json.loads((archive / "metadata.json").read_text(encoding="utf8"))
                self.assertEqual("Failed", metadata["status"])
                self.assertIn("JAR matches", metadata["error"])
                for item in archive.iterdir():
                    self.assertNotIn(b"private-value", item.read_bytes())

    def test_nonzero_java_exit_replaces_stale_finished_metadata(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            result_path = root / "result"
            with mock.patch.object(self.main, "result_path", str(result_path)), \
                    mock.patch.object(self.main, "workspace_path", str(root / "workspaces")), \
                    mock.patch.object(self.main, "bug_store", self.main.BugStore(str(result_path))), \
                    mock.patch.object(self.main, "run_store", self.main.RunStore(str(result_path))):
                run = self.main.new_run("db.type=MYSQL\n")
                run_dir = self.write_run(result_path, name=run.run_uid, bug_count=0)
                metadata_path = run_dir / "metadata.json"
                metadata = json.loads(metadata_path.read_text(encoding="utf-8"))
                metadata["status"] = "Finished"
                metadata_path.write_text(json.dumps(metadata), encoding="utf-8")
                manifest_path = run_dir / "run.json"
                manifest_path.write_text('{"status":"completed"}', encoding="utf-8")
                process = mock.Mock()
                process.wait.return_value = 7
                with mock.patch.object(self.main.subprocess, "Popen", return_value=process):
                    self.main.execute_run(run)
                self.assertEqual("Failed", self.main.run_store.get(run.run_uid).status)
                self.assertEqual("failed", json.loads(manifest_path.read_text())["status"])

    def test_worker_processes_next_job_after_workspace_failure(self):
        class EmptyTestQueue(Exception):
            pass

        class TestQueue(queue.Queue):
            def get(self):
                try:
                    return super().get(block=False)
                except queue.Empty:
                    raise EmptyTestQueue()

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            result_path = root / "result"
            run_store = self.main.RunStore(str(result_path))
            with mock.patch.object(self.main, "result_path", str(result_path)), \
                    mock.patch.object(self.main, "workspace_path", str(root / "workspaces")), \
                    mock.patch.object(self.main, "bug_store", self.main.BugStore(str(result_path))), \
                    mock.patch.object(self.main, "run_store", run_store), \
                    mock.patch.object(self.main, "active_runs", {}), \
                    mock.patch.object(self.main, "run_queue", TestQueue()):
                for _ in range(2):
                    self.main.run_task({"db_type": "MYSQL"})
                first, second = self.main.active_runs.values()
                blocked_path = Path(first.work_dir)
                blocked_path.parent.mkdir(parents=True)
                blocked_path.write_text("Cannot run in a file", encoding="ascii")
                process = mock.Mock()
                process.wait.return_value = 0

                def finish_second(*args, **kwargs):
                    self.assertEqual(second.work_dir, kwargs["cwd"])
                    run_path = Path(second.result_dir) / "metadata.json"
                    run_path.write_text(json.dumps({
                        "db_type": "MYSQL", "db_isolation": "SER", "checker_isolation": "SI",
                        "timestamp": 1, "history_count": 1, "bug_count": 0, "status": "Finished",
                        "run_id": second.run_uid,
                    }), encoding="utf-8")
                    (run_path.parent / "run.json").write_text(json.dumps({
                        "status": "completed", "run_id": second.run_uid,
                    }), encoding="utf-8")
                    # Terminal metadata may exist on disk while this run is still active.
                    self.assertEqual("Running", asyncio.run(self.main.get_run(second.run_uid)).status)
                    return process

                with mock.patch.object(self.main.subprocess, "Popen", side_effect=finish_second) as popen:
                    with self.assertRaises(EmptyTestQueue):
                        self.main.run_worker()
                    popen.assert_called_once()
                self.assertEqual({}, self.main.active_runs)
                self.assertEqual(0, self.main.run_queue.unfinished_tasks)
                self.assertEqual("Failed", run_store.get(first.run_uid).status)
                self.assertEqual("Finished", run_store.get(second.run_uid).status)

    def test_stop_request_records_stopped_run_and_resets_state(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            result_path = root / "result"
            process = mock.Mock()
            process.poll.return_value = None

            run_store = self.main.RunStore(str(result_path))

            table = "dbtest.variables_" + "a" * 32

            def wait_after_stop():
                (Path(run.work_dir) / (table + ".pending")).touch()
                (Path(run.work_dir) / "dbtest.variables_invalid.pending").touch()
                response = asyncio.run(self.main.stop_run())
                self.assertEqual({"message": "Stop requested", "run_uid": run.run_uid}, response)
                return -15

            process.wait.side_effect = wait_after_stop
            with mock.patch.object(self.main, "result_path", str(result_path)), \
                    mock.patch.object(self.main, "workspace_path", str(root / "workspaces")), \
                    mock.patch.object(self.main, "bug_store", self.main.BugStore(str(result_path))), \
                    mock.patch.object(self.main, "run_store", run_store), \
                    mock.patch.object(self.main.subprocess, "Popen", return_value=process):
                run = self.main.new_run("db.type=MYSQL\ndb.isolation=SER\nchecker.isolation=[]\nworkload.history=1\n")
                self.main.register_run(run)
                self.main.execute_run(run)

            metadata_path = next(result_path.glob("run_*/metadata.json"))
            metadata = json.loads(metadata_path.read_text(encoding="utf-8"))
            self.assertEqual("Stopped", metadata["status"])
            self.assertIn("code -15", metadata["error"])
            self.assertIn("JDBC cleanup unconfirmed. Check table(s) " + table, metadata["error"])
            self.assertNotIn("variables_invalid", metadata["error"])
            manifest = json.loads(metadata_path.with_name("run.json").read_text(encoding="utf-8"))
            self.assertEqual(metadata["error"], manifest["error"])
            self.assertEqual(metadata["error"], run_store.get(1).error)
            self.assertEqual("Stopped", run_store.get(1).status)
            process.terminate.assert_called_once_with()
            self.assertEqual({}, self.main.active_runs)

    @unittest.skipUnless(os.name == "nt", "Windows Job Object integration")
    def test_stop_route_kills_descendant_when_taskkill_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            result_path = root / "result"
            run_store = self.main.RunStore(str(result_path))
            with mock.patch.object(self.main, "result_path", str(result_path)), \
                    mock.patch.object(self.main, "workspace_path", str(root / "workspaces")), \
                    mock.patch.object(self.main, "bug_store", self.main.BugStore(str(result_path))), \
                    mock.patch.object(self.main, "run_store", run_store), \
                    mock.patch.object(self.main, "active_runs", {}):
                run = self.main.new_run("db.type=MYSQL\ndb.isolation=SER\nchecker.isolation=[]\nworkload.history=1\n")
                self.main.register_run(run)
                sp = self.main.subprocess
                popen = sp.Popen
                # Wait for job attachment before spawning the descendant. Both processes
                # also have finite lifetimes if setup fails.
                program = """
import pathlib, subprocess, sys, time
for _ in range(200):
    if pathlib.Path('go').exists():
        break
    time.sleep(.05)
else:
    sys.exit(2)
child = subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(20)'])
pathlib.Path('child').write_text(str(child.pid))
child.wait()
"""

                def launch(args, **kwargs):
                    return popen([sys.executable, "-c", program], creationflags=sp.CREATE_NO_WINDOW, **kwargs)

                async def request_stop():
                    messages = []

                    async def send(message):
                        messages.append(message)

                    async def receive():
                        return {"type": "http.request", "body": b""}

                    await self.main.app({"type": "http", "method": "PUT", "path": "/stop",
                                         "headers": [], "query_string": f"run={run.run_uid}".encode()},
                                        receive, send)
                    return messages[0]["status"]

                with mock.patch.object(sp, "Popen", side_effect=launch), \
                        mock.patch.object(sp, "run", side_effect=OSError("taskkill unavailable")) as kill, \
                        mock.patch.object(self.main, "resolve_jar_path", return_value="test.jar"):
                    worker = threading.Thread(target=self.main.execute_run, args=(run,))
                    worker.start()
                    work = Path(run.work_dir)
                    deadline = time.monotonic() + 8
                    while run.job is None and time.monotonic() < deadline:
                        time.sleep(.02)
                    self.assertIsNotNone(run.job)
                    (work / "go").touch()
                    child = work / "child"
                    while (not child.exists() or not child.stat().st_size) and time.monotonic() < deadline:
                        time.sleep(.02)
                    import _winapi
                    handle = _winapi.OpenProcess(0x00100000, False, int(child.read_text()))  # SYNCHRONIZE
                    try:
                        self.assertEqual(200, asyncio.run(request_stop()))
                        self.assertEqual(409, asyncio.run(request_stop()))
                        self.assertEqual(0, _winapi.WaitForSingleObject(handle, 3000))
                    finally:
                        _winapi.CloseHandle(handle)
                    worker.join(5)
                    self.assertFalse(worker.is_alive())
                    kill.assert_called_once()
                    self.assertEqual("Stopped", run_store.get(run.run_uid).status)
                    self.assertFalse(work.exists())

    def test_stop_during_worker_startup(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            result_path = root / "result"
            run_store = self.main.RunStore(str(result_path))
            with mock.patch.object(self.main, "result_path", str(result_path)), \
                    mock.patch.object(self.main, "workspace_path", str(root / "workspaces")), \
                    mock.patch.object(self.main, "bug_store", self.main.BugStore(str(result_path))), \
                    mock.patch.object(self.main, "run_store", run_store), \
                    mock.patch.object(self.main, "active_runs", {}):
                run = self.main.new_run("db.type=MYSQL\ndb.isolation=SER\nchecker.isolation=[]\nworkload.history=1\n")
                self.main.register_run(run)
                original = self.main.apply_run_paths
                responses = []

                def stop_while_preparing(*args):
                    responses.append(asyncio.run(self.main.stop_run(run.run_uid)))
                    responses.append(asyncio.run(self.main.stop_run(run.run_uid)))
                    return original(*args)

                with mock.patch.object(self.main, "apply_run_paths", side_effect=stop_while_preparing), \
                        mock.patch.object(self.main, "record_failed_run", wraps=self.main.record_failed_run) as archive, \
                        mock.patch.object(self.main.subprocess, "Popen") as launch:
                    self.main.execute_run(run)
                self.assertEqual("Stop requested", responses[0]["message"])
                self.assertEqual(409, responses[1].status_code)
                launch.assert_not_called()
                archive.assert_called_once()
                self.assertTrue(run.done_event.is_set())
                self.assertFalse(Path(run.work_dir).exists())
                self.assertEqual("Stopped", run_store.get(run.run_uid).status)
                self.assertEqual({}, self.main.active_runs)

    def test_pending_stop_writes_stopped_manifest_and_skips_worker_rerun(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            result_path = root / "result"
            run_store = self.main.RunStore(str(result_path))
            with mock.patch.object(self.main, "result_path", str(result_path)), \
                    mock.patch.object(self.main, "workspace_path", str(root / "workspaces")), \
                    mock.patch.object(self.main, "bug_store", self.main.BugStore(str(result_path))), \
                    mock.patch.object(self.main, "run_store", run_store), \
                    mock.patch.object(self.main, "active_runs", {}):
                run = self.main.new_run("db.type=MYSQL\ndb.isolation=SER\nchecker.isolation=[]\nworkload.history=1\n")
                self.main.register_run(run)
                response = asyncio.run(self.main.stop_run(run.run_uid))
                self.assertEqual({"message": "Stop requested", "run_uid": run.run_uid}, response)
                self.assertEqual({}, self.main.active_runs)

                metadata_path = Path(run.result_dir) / "metadata.json"
                manifest_path = Path(run.result_dir) / "run.json"
                metadata = json.loads(metadata_path.read_text(encoding="utf-8"))
                manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
                self.assertEqual("Stopped", metadata["status"])
                self.assertEqual("Run cancelled before launch", metadata["error"])
                self.assertEqual("stopped", manifest["status"])
                self.assertEqual(run.run_uid, manifest["run_id"])
                self.assertEqual("Stopped", run_store.get(run.run_uid).status)
                first_bytes = metadata_path.read_bytes()

                # Worker picking up the queued item later must be a no-op.
                self.main.execute_run(run)
                self.assertEqual(first_bytes, metadata_path.read_bytes())

    def test_windows_stop_pipe_and_process_tree_fallback(self):
        sp = self.main.subprocess
        for case in ("clean", "timeout", "broken", "no_job"):
            with self.subTest(case=case), \
                    mock.patch.object(self.main, "os", SimpleNamespace(name="nt")), \
                    mock.patch.object(sp, "CREATE_NO_WINDOW", 0, create=True), \
                    mock.patch.object(sp, "run") as taskkill:
                process = mock.Mock(pid=123)
                process.poll.return_value = None
                job = None if case == "no_job" else mock.Mock()
                taskkill.return_value.returncode = 0
                if case == "clean":
                    process.poll.side_effect = [None, 1]
                elif case == "timeout":
                    process.wait.side_effect = [sp.TimeoutExpired("java", 3), 1]
                elif case == "broken":
                    process.stdin.write.side_effect = BrokenPipeError()
                self.main.terminate_run(process, job)
                if job is None:
                    process.stdin.write.assert_called_once_with(b"T")
                    self.assertEqual(mock.call(timeout=3), process.wait.call_args_list[0])
                else:
                    process.stdin.write.assert_called_once_with(b"X")
                    job.terminate.assert_called_once_with()
                if case == "clean":
                    taskkill.assert_not_called()
                else:
                    self.assertEqual(["taskkill", "/PID", "123", "/T", "/F"], taskkill.call_args.args[0])

    def test_stop_does_not_hold_lock_while_terminating_and_writes_consistent_manifest(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            result_path = root / "result"
            run_store = self.main.RunStore(str(result_path))
            process = mock.Mock()
            process.pid = mock.Mock()  # non-int pid avoids real OS signal/taskkill calls in unit tests
            process.poll.return_value = None

            lock_free_during_terminate = []

            def slow_terminate(proc, job=None):
                acquired = []

                def try_lock():
                    if self.main.run_lock.acquire(timeout=0.5):
                        acquired.append(True)
                        self.main.run_lock.release()

                checker = threading.Thread(target=try_lock)
                checker.start()
                time.sleep(0.2)
                checker.join(timeout=1)
                lock_free_during_terminate.extend(acquired)
                proc.terminate()

            process.wait.side_effect = lambda *a, **kw: (time.sleep(0.35), -15)[1]
            with mock.patch.object(self.main, "result_path", str(result_path)), \
                    mock.patch.object(self.main, "workspace_path", str(root / "workspaces")), \
                    mock.patch.object(self.main, "bug_store", self.main.BugStore(str(result_path))), \
                    mock.patch.object(self.main, "run_store", run_store), \
                    mock.patch.object(self.main, "active_runs", {}), \
                    mock.patch.object(self.main, "terminate_run", side_effect=slow_terminate), \
                    mock.patch.object(self.main.subprocess, "Popen", return_value=process):
                run = self.main.new_run("db.type=MYSQL\ndb.isolation=SER\nchecker.isolation=[]\nworkload.history=1\n")
                self.main.register_run(run)
                worker = threading.Thread(target=self.main.execute_run, args=(run,))
                worker.start()
                deadline = time.time() + 5
                while time.time() < deadline and run.status != "Running":
                    time.sleep(0.01)
                response = asyncio.run(self.main.stop_run(run.run_uid))
                worker.join(timeout=5)
                self.assertFalse(worker.is_alive())
                self.assertEqual({"message": "Stop requested", "run_uid": run.run_uid}, response)

            self.assertEqual([True], lock_free_during_terminate)
            self.assertEqual({}, self.main.active_runs)
            metadata = json.loads((Path(run.result_dir) / "metadata.json").read_text(encoding="utf-8"))
            manifest = json.loads((Path(run.result_dir) / "run.json").read_text(encoding="utf-8"))
            self.assertEqual("Stopped", metadata["status"])
            self.assertIn("Run stopped", metadata["error"])
            self.assertIn("code -15", metadata["error"])
            self.assertEqual("stopped", manifest["status"])
            self.assertEqual(metadata["error"], manifest["error"])

    def test_completed_archive_is_not_overwritten_by_late_stop(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            result_path = root / "result"
            run_store = self.main.RunStore(str(result_path))
            process = mock.Mock()
            process.pid = mock.Mock()

            def complete_and_mark_stop(*args, **kwargs):
                run_dir = Path(run.result_dir)
                run_dir.mkdir(parents=True, exist_ok=True)
                (run_dir / "metadata.json").write_text(json.dumps({
                    "db_type": "MYSQL", "db_isolation": "SER", "checker_isolation": "[]",
                    "timestamp": 1, "history_count": 1, "bug_count": 0,
                    "status": "Finished", "run_id": run.run_uid,
                }), encoding="utf-8")
                (run_dir / "run.json").write_text(json.dumps({
                    "status": "completed", "run_id": run.run_uid,
                }), encoding="utf-8")
                run.stop_requested = True
                return 0

            process.wait.side_effect = complete_and_mark_stop
            with mock.patch.object(self.main, "result_path", str(result_path)), \
                    mock.patch.object(self.main, "workspace_path", str(root / "workspaces")), \
                    mock.patch.object(self.main, "bug_store", self.main.BugStore(str(result_path))), \
                    mock.patch.object(self.main, "run_store", run_store), \
                    mock.patch.object(self.main, "active_runs", {}), \
                    mock.patch.object(self.main.subprocess, "Popen", return_value=process):
                run = self.main.new_run("db.type=MYSQL\ndb.isolation=SER\nchecker.isolation=[]\nworkload.history=1\n")
                self.main.register_run(run)
                self.main.execute_run(run)

            self.assertEqual("Finished", run_store.get(run.run_uid).status)
            metadata = json.loads((Path(run.result_dir) / "metadata.json").read_text(encoding="utf-8"))
            manifest = json.loads((Path(run.result_dir) / "run.json").read_text(encoding="utf-8"))
            self.assertEqual("Finished", metadata["status"])
            self.assertEqual("completed", manifest["status"])

    def test_runs_get_isolated_working_and_result_directories(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            result_path = root / "result"
            working_directories = []
            configs = []

            def fake_popen(command, cwd=None, **kwargs):
                working_directories.append(cwd)
                self.assertEqual("--web-config", command[-1])
                self.assertFalse((Path(cwd) / "config.properties").exists())
                self.assertNotIn("pipe-test-secret", repr(command) + repr(kwargs["env"]))

                def receive(data):
                    self.assertEqual(len(data) - 4, int.from_bytes(data[:4], "big"))
                    configs.append(data[4:].decode("ascii"))

                process = mock.Mock()
                process.stdin.write.side_effect = receive
                process.wait.return_value = 0
                return process

            with mock.patch.object(self.main, "result_path", str(result_path)), \
                    mock.patch.object(self.main, "workspace_path", str(root / "workspaces")), \
                    mock.patch.object(self.main, "bug_store", self.main.BugStore(str(result_path))), \
                    mock.patch.object(self.main, "run_store", self.main.RunStore(str(result_path))), \
                    mock.patch.object(self.main.subprocess, "Popen", side_effect=fake_popen):
                first = self.main.new_run("db.type=MYSQL\nworkload.history=2\ndb.password=pipe-test-secret\n")
                second = self.main.new_run("db.type=MYSQL\nworkload.history=3\n")
                self.main.execute_run(first)
                self.main.execute_run(second)

            self.assertNotEqual(working_directories[0], working_directories[1])
            self.assertIn("db.password=pipe-test-secret", configs[0])
            self.assertNotIn("pipe-test-secret", configs[1])
            self.assertIn("output.run_id=" + first.run_uid, configs[0])
            self.assertIn("output.run_id=" + second.run_uid, configs[1])
            self.assertEqual(str(result_path / first.run_uid), first.result_dir)
            self.assertNotIn(str(root), configs[0].split("output.path=")[1].splitlines()[0])

    def test_run_list_reports_active_runs(self):
        with tempfile.TemporaryDirectory() as tmp:
            record = self.main.new_run("db.type=MYSQL\nworkload.history=1\n")
            record.work_dir = tmp
            record.status = "Running"
            (Path(tmp) / "current").mkdir()
            (Path(tmp) / "current" / "output.log").write_text("3 of 10", encoding="utf-8")
            self.main.register_run(record)
            try:
                listing = asyncio.run(self.main.get_run_list())
                self.assertEqual(1, len(listing))
                self.assertEqual(record.run_uid, listing[0].run_uid)
                self.assertEqual(20, listing[0].percentage)
            finally:
                self.main.active_runs.clear()

    def test_live_endpoints_follow_the_requested_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            first = self.main.new_run("db.type=MYSQL\nworkload.history=1\n")
            second = self.main.new_run("db.type=MYSQL\nworkload.history=2\n")
            first.submitted_at = second.submitted_at = 100
            first.started_at = second.started_at = 101
            for record, message in ((first, "first log"), (second, "second log")):
                record.work_dir = str(root / record.run_uid)
                record.status = "Running"
                (root / record.run_uid / "current").mkdir(parents=True)
                (root / record.run_uid / "current" / "output.log").write_text(message, encoding="utf-8")
                self.main.register_run(record)
            try:
                self.assertEqual("first log", self.main.current_log(first.run_uid))
                self.assertEqual("second log", self.main.current_log(second.run_uid))
                self.assertEqual("second log", self.main.current_log())
            finally:
                self.main.active_runs.clear()

    def test_upload_limit_removes_partial_file(self):
        with tempfile.TemporaryDirectory() as folder, mock.patch.object(self.main, "workspace_path", folder), \
                mock.patch.object(self.main, "MAX_UPLOAD_BYTES", 3):
            with self.assertRaises(HTTPException) as ctx:
                asyncio.run(self.main.upload_file(UploadFile(io.BytesIO(b"abcd"), filename="history.txt")))
            self.assertEqual(413, ctx.exception.status_code)
            self.assertEqual([], list((Path(folder) / "uploads").iterdir()))

    def test_upload_ids_pin_distinct_inputs_at_execution(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            with mock.patch.object(self.main, "workspace_path", str(root / "workspaces")), \
                    mock.patch.object(self.main, "result_path", str(root / "result")), \
                    mock.patch.object(self.main, "active_runs", {}), \
                    mock.patch.object(self.main, "run_queue", queue.Queue()):
                first = asyncio.run(self.main.upload_file(UploadFile(io.BytesIO(b"first"), filename="first.txt")))
                first_id = json.loads(first.body)["upload_id"]
                self.main.run_task({"workload_skipgeneration": True, "history_type": "text", "upload_id": first_id})
                second = asyncio.run(self.main.upload_file(UploadFile(io.BytesIO(b"second"), filename="second.edn")))
                second_id = json.loads(second.body)["upload_id"]
                self.main.run_task({"workload_skipgeneration": True, "history_type": "elle", "upload_id": second_id})
                self.assertNotEqual(first_id, second_id)
                for expected in (b"first", b"second"):
                    run = self.main.run_queue.get_nowait()
                    self.assertEqual(expected, run.history_input.read_bytes())
                    with mock.patch.object(self.main, "bug_store", self.main.BugStore(self.main.result_path)), \
                            mock.patch.object(self.main, "run_store", self.main.RunStore(self.main.result_path)), \
                            mock.patch.object(self.main.subprocess, "Popen", side_effect=FileNotFoundError("java")):
                        self.main.execute_run(run)
                    source = next(Path(run.result_dir).glob("history_source.*"))
                    self.assertEqual(expected, source.read_bytes())
                    metadata = json.loads((source.parent / "metadata.json").read_text())
                    self.assertEqual(hashlib.sha256(expected).hexdigest(), metadata["history_source_sha256"])

    def test_packaged_fixture_is_pinned_at_submission(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fixture = root / "case.txt"
            fixture.write_bytes(b"initial")
            with mock.patch.object(self.main, "workspace_path", str(root / "workspaces")), \
                    mock.patch.object(self.main, "active_runs", {}), \
                    mock.patch.object(self.main, "run_queue", queue.Queue()), \
                    mock.patch.object(self.main, "packaged_history", return_value=fixture):
                self.main.run_task({"workload_skipgeneration": True, "history_path": "examples/histories/case.txt"})
                fixture.write_bytes(b"later edit")
                run = self.main.run_queue.get_nowait()
                self.assertEqual(b"initial", run.history_input.read_bytes())

    def test_successful_uploaded_history_checks_archived_bytes_and_manifest(self):
        with tempfile.TemporaryDirectory() as tmp:
            result_dir = Path(tmp)
            source = result_dir / "history_input.txt"
            source.write_bytes(b"checked input")
            self.write_run(result_dir, name="run_verify")
            run_dir = result_dir / "run_verify"
            metadata_path = run_dir / "metadata.json"
            metadata = json.loads(metadata_path.read_text())
            metadata["status"] = "Finished"
            metadata["run_id"] = "run_verify"
            metadata_path.write_text(json.dumps(metadata))
            (run_dir / "run.json").write_text(json.dumps({
                "run_id": "run_verify", "status": "completed", "history_path": "history_source.txt",
                "history_source_sha256": hashlib.sha256(b"checked input").hexdigest(),
            }), encoding="utf-8")
            archive = run_dir / "history_source.txt"
            shutil.copyfile(source, archive)
            self.main.verify_archived_run(run_dir, source)
            archive.write_bytes(b"other input")
            with self.assertRaisesRegex(RuntimeError, "does not match"):
                self.main.verify_archived_run(run_dir, source)

    def test_java_properties_quotes_non_ascii_and_preserves_multiline_value(self):
        config = self.main.serialize_config({"db.username": " name",
                                            "db.password": "中\\p\ndb.type=H2",
                                            "workload.skipgeneration": True,
                                            "checker.isolation": ["SNAPSHOT_ISOLATION", "SERIALIZABLE"]})
        self.assertEqual(
            "db.username=\\ name\ndb.password=\\u4e2d\\\\p\\ndb.type=H2\n"
            "workload.skipgeneration=true\nchecker.isolation=[SNAPSHOT_ISOLATION,SERIALIZABLE]\n", config)
        self.assertNotIn("db.type", self.main.without_database_password(config))


    def test_config_archiving_sanitizes_embedded_url_credentials(self):
        config = ("db.type=MYSQL\n"
                  "db.url=jdbc:mysql://user:userinfo-secret@localhost:3306/db?user=user&password=query-secret&useSSL=false&pwd=pwd-secret&token=token-secret&passwordPolicy=keep\n"
                  "db.password=property-secret\n")

        archived = self.main.without_database_password(config)

        self.assertIn("db.url=jdbc:mysql://user:<redacted>@localhost:3306/db?user=user&password=<redacted>&useSSL=false&pwd=<redacted>&token=<redacted>&passwordPolicy=keep\n", archived)
        self.assertNotIn("db.password=", archived)
        for secret in ("userinfo-secret", "query-secret", "pwd-secret", "token-secret", "property-secret"):
            self.assertNotIn(secret, archived)

    def test_shared_run_artifacts_keep_independent_bug_tags(self):
        from backend import result_store
        with tempfile.TemporaryDirectory() as folder:
            root = self.write_run(Path(folder), bug_count=2)
            (root / "bug_1").mkdir()
            (root / "bug_0" / "tags.json").write_bytes(b"invalid")
            (root / "bug_1" / "tags.json").write_text('{"tag_name":"second"}', encoding="utf-8")
            (root / "bug_note").touch()
            bugs, runs = result_store.BugStore(folder), result_store.RunStore(folder)
            result_store.refresh_indexes(bugs, runs)
            self.assertEqual(["", "second"], [bug.tag_name for bug in bugs.bug_map.values()])
            for bug in bugs.bug_map.values():
                self.assertEqual(root / "config.properties", Path(bug.config_path))
                self.assertEqual(root / "metadata.json", Path(bug.metadata_path))
                self.assertEqual(root / "output.log", Path(bug.log_path))

    def test_shared_index_snapshot_is_fresh_and_excludes_active_runs(self):
        from backend import result_store
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            ready = self.write_run(root)
            self.write_run(root, "run_2")
            bugs, runs = result_store.BugStore(folder), result_store.RunStore(folder)
            with mock.patch.object(result_store, "load_run_metadata", wraps=result_store.load_run_metadata) as load:
                result_store.refresh_indexes(bugs, runs, {"run_2"})
                self.assertEqual(1, load.call_count)
            self.assertEqual(1, runs.run_count)
            self.assertEqual(1, bugs.bug_count)
            (ready / "metadata.json").unlink()
            result_store.refresh_indexes(bugs, runs, {"run_2"})
            self.assertEqual(0, runs.run_count)
            self.assertEqual(0, bugs.bug_count)

    def test_refresh_shares_directory_listing_and_observes_changes(self):
        from backend import result_store
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            first = self.write_run(root)
            other = self.write_run(root, "run_2")
            bugs, runs = result_store.BugStore(folder), result_store.RunStore(folder)
            for name in ("a-profile.csv", ".hidden-profile.csv", "runtime_info.csv", "runtime_stage.csv"):
                (first / name).touch()
            with mock.patch.object(os, "listdir", wraps=os.listdir) as listing:
                result_store.refresh_indexes(bugs, runs)
                self.assertEqual(3, listing.call_count)
            record = runs.get("run_1")
            self.assertEqual([str(first / "a-profile.csv")], record.profile_path_list)
            self.assertEqual(str(first / "runtime_info.csv"), record.runtime_info_path)
            self.assertEqual(str(first / "runtime_stage.csv"), record.runtime_stage_path)
            (first / "bug_0" / "tags.json").write_text('{"tag_name":"edited"}')
            (first / "runtime_stage.csv").unlink()
            shutil.rmtree(other)
            result_store.refresh_indexes(bugs, runs)
            self.assertEqual("edited", bugs.get(1).tag_name)
            self.assertIsNone(runs.get(1).runtime_stage_path)
            self.assertEqual((1, 1, 2), (runs.run_count, bugs.bug_count, bugs.hist_count))
            for invalid in (b'\xff', b'{broken'):
                (first / "metadata.json").write_bytes(invalid)
                result_store.refresh_indexes(bugs, runs)
                self.assertEqual((0, 0, 0), (runs.run_count, bugs.bug_count, bugs.hist_count))

    def test_refresh_keeps_queue_responsive_and_serializes_tag_edits(self):
        from concurrent.futures import ThreadPoolExecutor
        from backend import result_store
        main = self.main
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            self.write_run(root, timestamp=2)
            bugs, runs = result_store.BugStore(folder), result_store.RunStore(folder)
            result_store.refresh_indexes(bugs, runs)
            self.write_run(root, "run_2", timestamp=1)
            self.write_run(root, "run_3", timestamp=3)
            first, second = (main.ActiveRun(name, "", "", str(root / name)) for name in ("run_2", "run_3"))
            active = {r.run_uid: r for r in (first, second)}
            ready, release = threading.Event(), threading.Event()
            original = result_store.load_tags

            def pause_after_read(path):
                tags = original(path)
                if Path(path).parent.name == "run_1":
                    ready.set()
                    self.assertTrue(release.wait(5))
                return tags

            with mock.patch.multiple(main, active_runs=active, bug_store=bugs, run_store=runs), \
                    mock.patch.object(result_store, "load_tags", pause_after_read), ThreadPoolExecutor(3) as pool:
                refresh = pool.submit(main.refresh_archives, first)
                try:
                    self.assertTrue(ready.wait(5))
                    self.assertTrue(main.run_lock.acquire(timeout=1))
                    try:
                        self.assertEqual(["run_1"], list(runs.run_uid_map))
                        self.assertEqual(3, len(asyncio.run(main.get_run_list())))
                    finally:
                        main.run_lock.release()
                    tag = pool.submit(main.save_bug_tag, bugs.get(1).bug_uid, {"tag_name": "new", "tag_type": "x"})
                    later = pool.submit(main.refresh_archives, second)
                finally:
                    release.set()
                for task in (refresh, tag, later):
                    task.result(timeout=5)
            self.assertEqual({}, active)
            self.assertEqual(["run_2", "run_1", "run_3"], list(runs.run_uid_map))
            self.assertEqual("new", bugs.get("run_1:bug_0").tag_name)
            self.assertEqual("", bugs.get(1).tag_name)

    def test_invalid_metadata_is_skipped(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            run_dir = root / "run_bad"
            run_dir.mkdir()
            (run_dir / "metadata.json").write_text("{broken", encoding="utf-8")

            bug_store = self.main.BugStore(tmp)
            run_store = self.main.RunStore(tmp)
            bug_store.scan()
            run_store.scan()

            self.assertEqual(0, bug_store.hist_count)
            self.assertEqual(0, run_store.run_count)

    def test_view_accepts_dot_without_relate_to(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            bug_dir = root / "bug_0"
            bug_dir.mkdir()
            (bug_dir / "conflict.dot").write_text(
                'digraph { "Transaction(id=0)" [ops="[Operation(type=WRITE, key=x)]"]; }',
                encoding="utf-8",
            )
            bug = self.main.Bug(1, "MYSQL", "SER", "SI", 1, str(bug_dir),
                                "config", "metadata", "log", "", "")
            with mock.patch.object(self.main, "bug_store", SimpleNamespace(get=lambda bug_id: bug)):
                result = asyncio.run(self.main.view_bug(1))

            self.assertEqual(1, result["schema_version"])
            self.assertEqual({"format": "dot", "ref": "conflict.dot"}, result["counterexample"])
            self.assertEqual([], result["nodes"][0]["relate_to"])
            self.assertIn("Operation", result["nodes"][0]["ops"])
            self.assertIs(False, result["nodes"][0]["in_cycle"])
            self.assertTrue(any("no marked cycle" in warning for warning in result["warnings"]))

    def test_unparseable_graph_can_still_be_downloaded(self):
        with tempfile.TemporaryDirectory() as tmp:
            run_dir = self.write_run(Path(tmp))
            bug_dir = run_dir / "bug_0"
            (bug_dir / "bug.json").write_text('{"checker":"PolySI","isolation":"SNAPSHOT_ISOLATION"}',
                                               encoding="utf-8")
            source = b"digraph { a -> b } digraph {"
            (bug_dir / "conflict.dot").write_bytes(source)
            store = self.main.BugStore(tmp)
            store.scan()
            with mock.patch.object(self.main, "bug_store", store):
                result = asyncio.run(self.main.view_bug("run_1:bug_0"))
                download = asyncio.run(self.main.download_dot("run_1:bug_0"))
            self.assertIn("could not be parsed", result["message"])
            self.assertEqual(source, Path(download.path).read_bytes())
            self.assertEqual({"checker": "PolySI", "isolation": "SNAPSHOT_ISOLATION",
                              "run_uid": "run_1", "bug_uid": "run_1:bug_0"}, result["context"])

    def test_rejected_bug_without_dot_reports_unavailable_with_reason_and_run_details(self):
        from fastapi.encoders import jsonable_encoder

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            run_dir = self.write_run(root)
            metadata_path = run_dir / "metadata.json"
            run_meta = json.loads(metadata_path.read_text(encoding="utf-8"))
            note = "checker produced a non-empty DOT file with no graph statements"
            run_meta["checker_results"] = [{
                "checker": "PolySER", "isolation": "SERIALIZABLE", "status": "reject",
                "duration_ms": 12, "counterexample_ref": None,
                "counterexample_format": "dot", "counterexample_note": note,
            }]
            metadata_path.write_text(json.dumps(run_meta), encoding="utf-8")
            bug_dir = run_dir / "bug_0"
            (bug_dir / "bug.json").write_text(json.dumps({
                "checker": "PolySER", "isolation": "SERIALIZABLE", "status": "reject",
                "counterexample": None, "counterexample_format": "dot", "counterexample_note": note,
            }), encoding="utf-8")

            bug_store = self.main.BugStore(str(root))
            bug_store.scan()
            run_store = self.main.RunStore(str(root))
            run_store.scan()

            with mock.patch.object(self.main, "bug_store", bug_store), \
                 mock.patch.object(self.main, "run_store", run_store), \
                 mock.patch.dict(self.main.active_runs, {}, clear=True):
                view_json = jsonable_encoder(asyncio.run(self.main.view_bug("run_1:bug_0")))
                run_json = jsonable_encoder(asyncio.run(self.main.get_run("run_1")))

            self.assertEqual([], view_json["nodes"])
            self.assertEqual([], view_json["edges"])
            self.assertNotIn("counterexample", view_json)
            self.assertIn("not available", view_json["message"])
            self.assertIn(note, view_json["message"])
            self.assertEqual("reject", run_json["checker_results"][0]["status"])
            self.assertIn(note, run_json["checker_results"][0]["counterexample_note"])
            self.assertIsNone(run_json["checker_results"][0]["counterexample_ref"])

    def test_unparseable_dot_appends_reason_when_present_without_breaking_legacy_message(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            run_dir = self.write_run(root)
            bug_dir = run_dir / "bug_0"
            (bug_dir / "conflict.dot").write_text("digraph {", encoding="utf-8")
            (bug_dir / "bug.json").write_text(json.dumps({
                "checker": "PolySER", "isolation": "SERIALIZABLE", "status": "reject",
                "counterexample_note": "solver conflicts had no consistent cycle",
            }), encoding="utf-8")
            store = self.main.BugStore(str(root))
            store.scan()
            with mock.patch.object(self.main, "bug_store", store):
                result = asyncio.run(self.main.view_bug("run_1:bug_0"))
            self.assertIn("could not be parsed", result["message"])
            self.assertIn("solver conflicts had no consistent cycle", result["message"])

    def test_view_reports_svg_without_treating_it_as_dot(self):
        with tempfile.TemporaryDirectory() as tmp:
            plot = Path(tmp) / "conflict-1.svg"
            plot.write_text("<svg/>", encoding="utf-8")
            bug = self.main.Bug(1, "MYSQL", "SER", "TCC", 1, tmp,
                                "config", "metadata", "log", "", "")
            with mock.patch.object(self.main, "bug_store", SimpleNamespace(get=lambda bug_id: bug)):
                result = asyncio.run(self.main.view_bug(1))
            self.assertEqual(1, result["schema_version"])
            self.assertEqual({"format": "svg", "ref": plot.name}, result["counterexample"])
            self.assertEqual([], result["nodes"])
            self.assertIn("Download the bug archive", result["message"])

    def test_view_reports_missing_conflict_graph(self):
        with tempfile.TemporaryDirectory() as tmp:
            bug = self.main.Bug(1, "MYSQL", "SER", "SI", 1, tmp,
                                "config", "metadata", "log", "", "")
            with mock.patch.object(self.main, "bug_store", SimpleNamespace(get=lambda bug_id: bug)):
                result = asyncio.run(self.main.view_bug(1))
            self.assertEqual([], result["nodes"])
            self.assertIn("not available", result["message"])

    def test_zip_download_uses_unique_file_and_cleans_up(self):
        with tempfile.TemporaryDirectory() as tmp:
            run_dir = Path(tmp) / "run_1"
            run_dir.mkdir()
            (run_dir / "config.properties").write_text("db.type=MYSQL\n", encoding="utf-8")
            run = self.main.Run(1, "MYSQL", "SER", "SI", 1, 1, 0, str(run_dir))

            response = self.main.zip_download_response(run, "run-1.zip")
            zip_path = Path(response.path)
            self.assertTrue(zip_path.is_file())
            with zipfile.ZipFile(zip_path) as archive:
                self.assertIn("config.properties", archive.namelist())

            asyncio.run(response.background())
            self.assertFalse(zip_path.exists())

    def test_zip_download_removes_partial_file_when_packing_fails(self):
        item = mock.Mock()
        item.zip.side_effect = RuntimeError("pack failed")
        created_paths = []
        real_mkstemp = tempfile.mkstemp

        def tracked_mkstemp(*args, **kwargs):
            descriptor, path = real_mkstemp(*args, **kwargs)
            created_paths.append(path)
            return descriptor, path

        try:
            with mock.patch.object(self.main.tempfile, "mkstemp", side_effect=tracked_mkstemp):
                with self.assertRaisesRegex(RuntimeError, "pack failed"):
                    self.main.zip_download_response(item, "run-1.zip")

            self.assertEqual(1, len(created_paths))
            self.assertFalse(Path(created_paths[0]).exists())
        finally:
            for path in created_paths:
                Path(path).unlink(missing_ok=True)

    def test_profile_without_stages_and_missing_samples_is_json_safe(self):
        with tempfile.TemporaryDirectory() as tmp:
            legacy = Path(tmp) / "BalanceSI-profile.csv"
            legacy.write_text("null,time(ms),memory(KB),\n0,0.00,0.00,\n", encoding="utf-8")
            partial = Path(tmp) / "PolySI-profile.csv"
            partial.write_text("null,time(ms),memory(KB),Solve\n0,,inf,\n", encoding="utf-8")
            result = self.main.build_profile_result([str(legacy), str(partial)])
            json.dumps(result, allow_nan=False)
            first, second = result["series"]
            self.assertEqual({}, first["stage_times"])
            self.assertEqual([0.0], first["time"])
            self.assertEqual([None], second["time"])
            self.assertEqual([None], second["memory"])
            self.assertEqual({"Solve": [None]}, second["stage_times"])

    def test_profile_result_preserves_dto(self):
        with tempfile.TemporaryDirectory() as tmp:
            profile_path = Path(tmp) / "PolySI-profile.csv"
            profile_path.write_text("session,time(ms),memory(KB),Construction\n5,100,2048,10\n", encoding="utf-8")

            result = self.main.build_profile_result([str(profile_path)])

            self.assertEqual("session", result["name"])
            self.assertEqual([5], result["x_axis"])
            self.assertEqual("PolySI", result["series"][0]["checker"])
            self.assertEqual({"Construction": [10]}, result["series"][0]["stage_times"])

    def test_documented_web_routes_match_fastapi(self):
        paths = self.main.app.openapi()["paths"]
        guide = Path("ROADMAP.md").read_text(encoding="utf-8")
        endpoints = re.findall(r"`(GET|POST|PUT|PATCH|DELETE) (/[^?`]+)(?:\?[^`]*)?`", guide)
        self.assertTrue(endpoints)
        for method, path in endpoints:
            with self.subTest(method=method, path=path):
                self.assertIn(method.lower(), paths.get(path, {}))

    def test_checkers_endpoint_reads_shared_catalog_and_filters_to_web_formats(self):
        checkers = asyncio.run(self.main.get_checkers())
        configs = {item["config"]: item for item in checkers}
        catalog = json.loads(Path("src/main/resources/isovista-checkers.json").read_text(encoding="utf-8"))
        self.assertEqual(len(checkers), len(configs))
        self.assertTrue(all(entry["formats"] for entry in checkers))
        self.assertEqual(
            {(entry["config"], entry["checker"], entry["isolation"], fmt)
             for entry in catalog for fmt in entry["formats"] if fmt in ("text", "elle")},
            {(entry["config"], entry["checker"], entry["isolation"], fmt)
             for entry in checkers for fmt in entry["formats"]},
        )
        self.assertIn("SNAPSHOT_ISOLATION", configs)
        self.assertIn("POLYSI_SERIALIZABLE", configs)
        self.assertIn("ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY", configs)
        self.assertNotIn("RANGE_SNAPSHOT_ISOLATION", configs)
        self.assertNotIn("STOCK_SNAPSHOT_ISOLATION", configs)
        self.assertEqual("Snapshot Isolation(PolySI)", configs["SNAPSHOT_ISOLATION"]["label"])
        self.assertEqual("Serializable(PolySER)", configs["POLYSI_SERIALIZABLE"]["label"])
        self.assertEqual(["text"], configs["POLYSI_SERIALIZABLE"]["formats"])
        self.assertEqual(["elle"], configs["ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY"]["formats"])

    def test_packaged_histories_endpoint_lists_samples_and_regressions(self):
        histories = asyncio.run(self.main.get_packaged_histories())
        by_path = {item["path"]: item for item in histories}
        self.assertIn("examples/histories/dgraph_si.txt", by_path)
        self.assertEqual("text", by_path["examples/histories/dgraph_si.txt"]["history_type"])
        self.assertEqual("examples", by_path["examples/histories/dgraph_si.txt"]["group"])
        self.assertIn("benchmarks/regression/si-valid-accept/history.txt", by_path)
        self.assertEqual("regression", by_path["benchmarks/regression/si-valid-accept/history.txt"]["group"])
        self.assertIn("benchmarks/regression/elle-list-append-accept/history.edn", by_path)
        self.assertEqual("elle", by_path["benchmarks/regression/elle-list-append-accept/history.edn"]["history_type"])

    def test_run_exposes_archived_bugs_for_direct_counterexample_navigation(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            run_dir = self.write_run(root, name="run_nav", timestamp=5, bug_count=1)
            (run_dir / "bug_0" / "bug.json").write_text(json.dumps({
                "checker": "PolySI",
                "isolation": "SNAPSHOT_ISOLATION",
                "status": "reject",
            }), encoding="utf-8")
            bugs = self.main.BugStore(tmp)
            runs = self.main.RunStore(tmp)
            self.main.refresh_indexes(bugs, runs)
            record = runs.get("run_nav")
            self.assertEqual([{"bug_uid": "run_nav:bug_0", "checker": "PolySI", "isolation": "SNAPSHOT_ISOLATION"}],
                             record.bugs)


    def _run_with_fake_java(self, root, exit_code, side_effect=None, config="db.type=MYSQL\n"):
        result_path = root / "result"
        process = mock.Mock()
        def fake_wait(*args, **kwargs):
            if side_effect is not None:
                side_effect(Path(process._work_dir))
            return exit_code
        with mock.patch.object(self.main, "result_path", str(result_path)), \
                mock.patch.object(self.main, "workspace_path", str(root / "workspaces")), \
                mock.patch.object(self.main, "bug_store", self.main.BugStore(str(result_path))), \
                mock.patch.object(self.main, "run_store", self.main.RunStore(str(result_path))), \
                mock.patch.object(self.main.subprocess, "Popen", return_value=process):
            run = self.main.new_run(config)
            process._work_dir = run.work_dir
            process.wait.side_effect = fake_wait
            self.main.execute_run(run)
        metadata_path = Path(run.result_dir) / "metadata.json"
        metadata = json.loads(metadata_path.read_text(encoding="utf-8"))
        manifest = json.loads(Path(run.result_dir, "run.json").read_text(encoding="utf-8"))
        return run, metadata, manifest, result_path

    def test_web_bare_137_and_segv_137_are_error_not_oom(self):
        with tempfile.TemporaryDirectory() as tmp:
            run, metadata, manifest, _ = self._run_with_fake_java(Path(tmp), 137)
            self.assertEqual("Failed", metadata["status"])
            self.assertEqual("error", metadata["failure_kind"])
            self.assertEqual("error", manifest["failure_kind"])
            self.assertIn("code 137", metadata["error"])
            self.assertFalse(Path(run.work_dir).exists(), "private workspace cleaned after failure")

        with tempfile.TemporaryDirectory() as tmp:
            def segv(work_dir):
                (work_dir / "hs_err_pid1.log").write_text("# SIGSEGV (0xb) in native solver\n", encoding="utf-8")
            _, metadata, _, _ = self._run_with_fake_java(Path(tmp), 137, side_effect=segv)
            self.assertEqual("error", metadata["failure_kind"], "SIGSEGV hs_err must not be treated as OOM")

    def test_web_oom_evidence_overrides_exit_code_and_timeout(self):
        # Private workspace hs_err with OOM header + exit 137 -> oom.
        with tempfile.TemporaryDirectory() as tmp:
            def oom_hs(work_dir):
                (work_dir / "hs_err_pid9.log").write_text(
                    "# A fatal error has been detected\njava.lang.OutOfMemoryError: Java heap space\n",
                    encoding="utf-8")
            _, metadata, manifest, _ = self._run_with_fake_java(Path(tmp), 137, side_effect=oom_hs)
            self.assertEqual("oom", metadata["failure_kind"])
            self.assertEqual("oom", manifest["failure_kind"])
            self.assertIn("OutOfMemoryError", metadata["failure_evidence"])

        # Private output.log OOM stack trace + exit 1 -> oom.
        with tempfile.TemporaryDirectory() as tmp:
            def oom_log(work_dir):
                log_dir = work_dir / self.main.current_path
                log_dir.mkdir(parents=True, exist_ok=True)
                (log_dir / "output.log").write_text(
                    "INFO solver start\njava.lang.OutOfMemoryError: Java heap space\n", encoding="utf-8")
            _, metadata, _, _ = self._run_with_fake_java(Path(tmp), 1, side_effect=oom_log)
            self.assertEqual("oom", metadata["failure_kind"])

        # OOM and timeout checker results together -> priority oom, and checker_results preserved.
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            result_path = root / "result"
            result_path.mkdir(parents=True)
            holder = {}
            process = mock.Mock()
            def write_and_exit():
                run = holder["run"]
                run_dir = Path(run.result_dir)
                run_dir.mkdir(parents=True, exist_ok=True)
                checks = [{"checker": "PolySI", "status": "timeout", "duration_ms": 5000},
                          {"checker": "PolySER", "status": "oom", "duration_ms": 1200}]
                (run_dir / "run.json").write_text(json.dumps(
                    {"run_id": run.run_uid, "checker_results": checks}), encoding="utf-8")
                return 137
            process.wait.side_effect = write_and_exit
            with mock.patch.object(self.main, "result_path", str(result_path)), \
                    mock.patch.object(self.main, "workspace_path", str(root / "workspaces")), \
                    mock.patch.object(self.main, "bug_store", self.main.BugStore(str(result_path))), \
                    mock.patch.object(self.main, "run_store", self.main.RunStore(str(result_path))), \
                    mock.patch.object(self.main.subprocess, "Popen", return_value=process):
                run = self.main.new_run("db.type=MYSQL\n")
                holder["run"] = run
                self.main.execute_run(run)
            metadata = json.loads((Path(run.result_dir) / "metadata.json").read_text(encoding="utf-8"))
            self.assertEqual("oom", metadata["failure_kind"])
            self.assertEqual(2, len(metadata["checker_results"]))
            self.assertEqual("oom", metadata["checker_results"][1]["status"])

    def test_web_timeout_evidence_and_preserving_accept_when_run_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            holder = {}
            process = mock.Mock()
            def write_checks_and_exit():
                run = holder["run"]
                run_dir = Path(run.result_dir)
                run_dir.mkdir(parents=True, exist_ok=True)
                checks = [{"checker": "PolySI", "status": "accept", "duration_ms": 30},
                          {"checker": "PolySER", "status": "timeout", "duration_ms": 10000}]
                (run_dir / "run.json").write_text(json.dumps(
                    {"run_id": run.run_uid, "checker_results": checks}), encoding="utf-8")
                return 9
            process.wait.side_effect = write_checks_and_exit
            with mock.patch.object(self.main, "result_path", str(root / "result")), \
                    mock.patch.object(self.main, "workspace_path", str(root / "workspaces")), \
                    mock.patch.object(self.main, "bug_store", self.main.BugStore(str(root / "result"))), \
                    mock.patch.object(self.main, "run_store", self.main.RunStore(str(root / "result"))), \
                    mock.patch.object(self.main.subprocess, "Popen", return_value=process):
                run = self.main.new_run("db.type=MYSQL\n")
                holder["run"] = run
                self.main.execute_run(run)
            metadata = json.loads((Path(run.result_dir) / "metadata.json").read_text(encoding="utf-8"))
            self.assertEqual("Failed", metadata["status"])
            self.assertEqual("timeout", metadata["failure_kind"])
            self.assertIn("code 9", metadata["error"])
            self.assertEqual(2, len(metadata["checker_results"]), "completed accept must be preserved on failure")

        # Direct unit matrix: missing counters/shared cgroup never consulted; user stop is Stopped without failure_kind.
        with tempfile.TemporaryDirectory() as tmp:
            run = self.main.new_run("db.type=MYSQL\n")
            run.work_dir = str(Path(tmp) / "private-work")
            run.result_dir = str(Path(tmp) / "res")
            Path(run.work_dir).mkdir()
            run.stop_requested = True
            kind, _ = self.main.classify_web_failure(run, RuntimeError("Java process exited with code -15"))
            self.assertIsNone(kind)
            run.stop_requested = False
            kind, _ = self.main.classify_web_failure(run, RuntimeError("Java process exited with code 137"), [])
            self.assertEqual("error", kind)
            kind, _ = self.main.classify_web_failure(
                run, RuntimeError("exit"), [{"status": "timeout"}])
            self.assertEqual("timeout", kind)


class DiagnosticsAndErrorCodeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.main = importlib.import_module("backend.main")

    async def _request(self, method, path, query=""):
        messages = []

        async def receive():
            return {"type": "http.request", "body": b"", "more_body": False}

        async def send(message):
            messages.append(message)

        scope = {"type": "http", "asgi": {"version": "3.0"}, "http_version": "1.1",
                 "method": method, "scheme": "http", "path": path, "raw_path": path.encode(),
                 "query_string": query.encode(), "headers": [],
                 "client": ("127.0.0.1", 12345), "server": ("127.0.0.1", 8000)}
        await self.main.app(scope, receive, send)
        start = next(m for m in messages if m["type"] == "http.response.start")
        body = b"".join(m.get("body", b"") for m in messages if m["type"] == "http.response.body")
        return start["status"], dict(start.get("headers", [])), body

    def test_http_errors_keep_detail_and_add_code(self):
        status, _, body = asyncio.run(self._request("GET", "/download_run/definitely-missing"))
        payload = json.loads(body)
        self.assertEqual(404, status)
        self.assertEqual("Run not found", payload["detail"])
        self.assertEqual("RUN_NOT_FOUND", payload["code"])
        self.assertEqual("UPLOAD_TOO_LARGE", self.main.error_code_for(413, "Upload exceeds size limit"))
        self.assertEqual("BAD_REQUEST", self.main.error_code_for(400, "bad"))
        self.assertEqual("RUN_CONFLICT", self.main.error_code_for(409, "busy"))
        self.assertEqual("NO_ACTIVE_RUN", self.main.error_code_for(409, "No active run"))
        self.assertEqual("INTERNAL_ERROR", self.main.error_code_for(500, "boom"))

    def test_diagnostic_bundle_redacts_secrets_and_checks_scope(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            uid = "run_" + "a" * 32
            run_dir = root / uid
            run_dir.mkdir()
            (run_dir / "config.properties").write_text(
                "db.type=H2\ndb.password=never-print\ndb.url=jdbc:postgresql://localhost/db?password=also-secret\ntoken=topsecret\n",
                encoding="utf-8")
            (run_dir / "metadata.json").write_text(json.dumps({
                "run_id": uid, "status": "Failed", "timestamp": 1,
                "db_type": "H2", "db_isolation": "SNAPSHOT_ISOLATION", "checker_isolation": "['SNAPSHOT_ISOLATION']",
                "history_count": 1, "bug_count": 1, "password": "json-pw-secret",
                "passwordPolicy": "keep-me",
                "error": "connect jdbc:postgresql://u:urlpw@localhost/db?token=jwt-secret failed",
                "checker_results": [{"checker": "PolySI", "status": "timeout"}]}), encoding="utf-8")
            (run_dir / "output.log").write_text("noise line\n" + "x" * 50 + "\nfinal marker line\n", encoding="utf-8")
            store = self.main.RunStore(str(root))
            store.scan()
            with mock.patch.object(self.main, "run_store", store), \
                    mock.patch.object(self.main, "active_runs", {}), \
                    mock.patch.object(self.main, "bug_store", self.main.BugStore(str(root))):
                status, headers, body = asyncio.run(self._request("GET", "/diagnostics/bundle", f"run={uid}"))
                self.assertEqual(200, status)
                self.assertIn(b"zip", headers.get(b"content-type", b"").lower())
                self.assertNotIn(b"never-print", body)
                self.assertNotIn(b"also-secret", body)
                self.assertNotIn(b"topsecret", body)
                self.assertNotIn(b"json-pw-secret", body)
                self.assertNotIn(b"jwt-secret", body)
                self.assertNotIn(b"urlpw", body)
                with zipfile.ZipFile(io.BytesIO(body)) as contents:
                    names = set(contents.namelist())
                    self.assertTrue({"diagnostic.json", "config.properties", "metadata.json", "output.log"} <= names)
                    cfg = contents.read("config.properties").decode()
                    self.assertIn("db.type=H2", cfg)
                    self.assertNotIn("never-print", cfg)
                    self.assertNotIn("also-secret", cfg)
                    self.assertNotIn("topsecret", cfg)
                    self.assertIn("final marker line", contents.read("output.log").decode())
                    meta = json.loads(contents.read("metadata.json"))
                    self.assertEqual("<redacted>", meta["password"])
                    self.assertEqual("keep-me", meta["passwordPolicy"])
                    self.assertNotIn("urlpw", meta["error"])
                    summary = json.loads(contents.read("diagnostic.json"))
                    self.assertNotIn("urlpw", str(summary))
                    self.assertEqual(uid, summary["scope_run"])
                    self.assertEqual(uid, summary["run"]["run_uid"])

                missing_status, _, missing_body = asyncio.run(
                    self._request("GET", "/diagnostics/bundle", "run=run_" + "f" * 32))
                self.assertEqual(404, missing_status)
                missing_payload = json.loads(missing_body)
                self.assertEqual("RUN_NOT_FOUND", missing_payload["code"])
                self.assertEqual("Run not found", missing_payload["detail"])

                env_status, _, env_body = asyncio.run(self._request("GET", "/diagnostics/bundle"))
                self.assertEqual(200, env_status)
                with zipfile.ZipFile(io.BytesIO(env_body)) as contents:
                    self.assertIsNone(json.loads(contents.read("diagnostic.json"))["scope_run"])




if __name__ == "__main__":
    unittest.main()
