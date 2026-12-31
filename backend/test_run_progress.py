import asyncio
import importlib
import importlib.util
import json
import os
import sys
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock

from fastapi.encoders import jsonable_encoder


def _load_backend_main():
    if "backend.main" in sys.modules:
        return sys.modules["backend.main"]
    with mock.patch("threading.Thread") as thread:
        module = importlib.import_module("backend.main")
        thread.return_value.start.assert_called_once_with()
    return module


def _load_generator():
    spec = importlib.util.spec_from_file_location(
        "generate_openapi_types", Path("scripts/generate_openapi_types.py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class RunProgressBackendTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.original_cwd = os.getcwd()
        cls.import_dir = tempfile.TemporaryDirectory()
        os.chdir(cls.import_dir.name)
        try:
            cls.main = _load_backend_main()
        finally:
            os.chdir(cls.original_cwd)
        cls.gen = _load_generator()

    @classmethod
    def tearDownClass(cls):
        cls.import_dir.cleanup()

    def setUp(self):
        self.main.LOG_READER.clear()

    def test_log_tail_reader_cursor_rotation_and_truncation(self):
        from backend.run_progress import LogTailReader

        reader = LogTailReader(max_tail_chars=80, max_read_bytes=128)
        with tempfile.TemporaryDirectory() as tmp:
            log = Path(tmp) / "output.log"
            log.write_text("old-a\nold-b\n", encoding="utf-8")
            self.assertEqual("old-a\nold-b\n", reader.tail(log))
            self.assertEqual("old-a\nold-b\n", reader.tail(log), "repeat tail call is idempotent")

            with open(log, "a", encoding="utf-8") as fh:
                fh.write("appended\n")
            self.assertEqual("old-a\nold-b\nappended\n", reader.tail(log))

            rotated = Path(tmp) / "output.log.1"
            log.rename(rotated)
            log.write_text("new-after-rotation\n", encoding="utf-8")
            self.assertEqual("new-after-rotation\n", reader.tail(log))

            log.write_text("cut\n", encoding="utf-8")
            self.assertEqual("cut\n", reader.tail(log))

            log.write_text("x" * 400 + "\nEND", encoding="utf-8")
            bounded = reader.tail(log)
            self.assertLessEqual(len(bounded), 80)
            self.assertTrue(bounded.endswith("END"))
            self.assertEqual("", reader.tail(Path(tmp) / "missing.log"))

            log.write_bytes("".join(["a"]) .encode("utf-8"))
            reader.clear()
            payload = "日志字符".encode("utf-8")
            log.write_bytes(payload[:len(payload) - 2])
            partial = reader.tail(log)
            self.assertNotIn("\ufffd", partial)
            with open(log, "ab") as fh:
                fh.write(payload[-2:])
            self.assertTrue(reader.tail(log).endswith("字符"))

    def test_read_progress_file_rejects_malformed_or_oversized_payloads(self):
        from backend.run_progress import read_progress_file

        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "progress.json"
            path.write_text(json.dumps({
                "version": 1, "stage": "S1", "percentage": 140, "completed_units": 3,
                "total_units": 4, "finished": False, "stages": [{"name": "S1", "timestamp": 5}, {"bad": 1}],
            }), encoding="utf-8")
            parsed = read_progress_file(path)
            self.assertEqual("S1", parsed["stage"])
            self.assertEqual(100.0, parsed["percentage"])
            self.assertEqual([{"name": "S1", "timestamp": 5}], parsed["stages"])

            path.write_text('{"stage": "half"', encoding="utf-8")
            self.assertIsNone(read_progress_file(path))
            path.write_text('[1, 2, 3]', encoding="utf-8")
            self.assertIsNone(read_progress_file(path))
            path.write_text('{"percentage": 50}', encoding="utf-8")
            self.assertIsNone(read_progress_file(path))
            path.write_text("x" * 70000, encoding="utf-8")
            self.assertIsNone(read_progress_file(path))

    def test_active_run_prefers_progress_json_and_exposes_bounded_log_tail(self):
        main = self.main
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp) / "work"
            cur = work / main.current_path
            cur.mkdir(parents=True)
            result_dir = Path(tmp) / "result"
            result_dir.mkdir()
            metadata_marker = result_dir / "metadata.json"
            metadata_marker.write_text('{"status":"Running","sentinel":true}', encoding="utf-8")

            record = main.ActiveRun(
                run_uid="run_progress_active",
                config="db.type=MYSQL\ndb.isolation=SER\nchecker.isolation=[]\nworkload.history=1\n",
                work_dir=str(work), result_dir=str(result_dir), status="Running")
            log = cur / "output.log"
            log.write_text("old line\n3 of 10\n", encoding="utf-8")
            progress_payload = {
                "version": 1, "stage": "PolySI Verification", "percentage": 42.5,
                "completed_units": 17, "total_units": 40, "elapsed_ms": 1200,
                "updated_at": 1700000000000, "finished": False,
                "stages": [{"name": "PolySI Verification", "timestamp": 1}],
            }
            (cur / "progress.json").write_text(json.dumps(progress_payload), encoding="utf-8")

            with mock.patch.dict(main.active_runs, {record.run_uid: record}, clear=True):
                run = asyncio.run(main.get_run(record.run_uid))
                encoded = jsonable_encoder(run)
                validated = main.RunStatusResponse.model_validate(encoded)
                self.assertEqual("PolySI Verification", validated.progress.stage)
                self.assertEqual(42.5, validated.percentage)
                self.assertEqual(42.5, main.get_current_run_percentage(record))
                self.assertEqual("old line\n3 of 10\n", main.current_log(record.run_uid))
                self.assertEqual(main.current_log(record.run_uid), run.log_tail)

                with open(log, "a", encoding="utf-8") as fh:
                    fh.write("new line\n")
                self.assertEqual("old line\n3 of 10\nnew line\n", main.current_log(record.run_uid))
                self.assertEqual("old line\n3 of 10\nnew line\n", main.current_log(record.run_uid))

                # Malformed progress.json falls back to bounded log-tail compatibility without crashing.
                (cur / "progress.json").write_text("{broken", encoding="utf-8")
                fallback = asyncio.run(main.get_run(record.run_uid))
                self.assertIsNone(fallback.progress)
                self.assertEqual((3 - 1) / 10 * 100, fallback.percentage)

            self.assertEqual('{"status":"Running","sentinel":true}', metadata_marker.read_text(encoding="utf-8"))

    def test_archived_run_reads_archived_progress_and_log_and_null_run_validates(self):
        main = self.main
        with tempfile.TemporaryDirectory() as tmp:
            archive = Path(tmp) / "run_7"
            archive.mkdir()
            (archive / "progress.json").write_text(json.dumps({
                "version": 1, "stage": "Archive", "percentage": 100.0,
                "completed_units": 8, "total_units": 8, "finished": True,
            }), encoding="utf-8")
            (archive / "output.log").write_text("done\n", encoding="utf-8")
            archived = main.Run(7, "MYSQL", "SER", "[]", 1, 1, 0, str(archive),
                                status="Finished", percentage=100, run_uid="run_7")
            with mock.patch.object(main.run_store, "get", return_value=archived):
                with mock.patch.dict(main.active_runs, {}, clear=True):
                    run = asyncio.run(main.get_run("7"))
                    self.assertEqual("Archive", run.progress["stage"])
                    self.assertTrue(run.progress["finished"])
                    self.assertEqual("done\n", run.log_tail)
                    validated = main.RunStatusResponse.model_validate(jsonable_encoder(run))
                    self.assertTrue(validated.progress.finished)
            with mock.patch.object(main.run_store, "get", return_value=None):
                with mock.patch.dict(main.active_runs, {}, clear=True):
                    self.assertIsNone(asyncio.run(main.get_run("missing")))
            schema = main.app.openapi()
            self.assertIn("RunProgressModel", schema["components"]["schemas"])
            self.assertIn("RunStatusResponse", schema["components"]["schemas"])
            props = schema["components"]["schemas"]["RunStatusResponse"]["properties"]
            self.assertIn("progress", props)
            self.assertIn("log_tail", props)
            for legacy_field in ("checker_results", "bugs", "db_type", "hist_count", "profile_path_list"):
                self.assertIn(legacy_field, props)

    def test_fastapi_route_response_model_serializes_run_objects_and_none(self):
        """Regression: /run/{run_id} declares response_model, so FastAPI must serialize Run instances (not just dicts)."""
        from fastapi.routing import serialize_response

        main = self.main
        route = next(r for r in main.app.routes if getattr(r, "path", "") == "/run/{run_id}")
        field = getattr(route, "secure_cloned_response_field", None) or route.response_field
        self.assertIsNotNone(field)

        def serialize(content):
            return asyncio.run(serialize_response(
                field=field, response_content=content, include=None, exclude=None,
                by_alias=True, exclude_unset=False, exclude_defaults=False, exclude_none=False,
            ))

        with tempfile.TemporaryDirectory() as tmp:
            import types
            work = Path(tmp)
            cur = work / main.current_path
            cur.mkdir()
            (cur / "progress.json").write_text(json.dumps({
                "version": 1, "stage": "Verification", "percentage": 25.0, "finished": False,
            }), encoding="utf-8")
            (cur / "output.log").write_text("active log line\n", encoding="utf-8")
            record = types.SimpleNamespace(
                config="db.type=H2\ndb.isolation=SNAPSHOT_ISOLATION\nchecker.isolation=['SNAPSHOT_ISOLATION']\nworkload.history=1\n",
                status="Running", error=None, result_dir="", run_uid="run_active_rt",
                submitted_at=1700000000.0, work_dir=str(work),
            )
            with mock.patch.dict(main.active_runs, {record.run_uid: record}, clear=True):
                payload = serialize(asyncio.run(main.get_run(record.run_uid)))
            self.assertEqual(record.run_uid, payload["run_uid"])
            self.assertEqual(25.0, payload["progress"]["percentage"])
            self.assertEqual(25.0, payload["percentage"])
            self.assertIn("active log line", payload["log_tail"])

            (work / "archive").mkdir()
            arch = work / "archive"
            (arch / "progress.json").write_text(json.dumps({
                "version": 1, "stage": "Archive", "percentage": 100.0, "finished": True,
            }), encoding="utf-8")
            (arch / "output.log").write_text("archived log line\n", encoding="utf-8")
            checker_rows = [{"checker": "PolySI", "status": "accept", "isolation": "SNAPSHOT_ISOLATION"}]
            bug_rows = [{"bug_uid": "run_arch_rt:bug_1", "checker": "PolySI", "isolation": "SNAPSHOT_ISOLATION"}]
            archived = main.Run(12, "H2", "SI", "['SNAPSHOT_ISOLATION']", 1700000001, 3, 0, str(arch),
                                status="Finished", percentage=100, run_uid="run_arch_rt",
                                checker_results=checker_rows, bugs=bug_rows)
            with mock.patch.object(main.run_store, "get", return_value=archived):
                with mock.patch.dict(main.active_runs, {}, clear=True):
                    payload = serialize(asyncio.run(main.get_run(archived.run_uid)))
            self.assertTrue(payload["progress"]["finished"])
            self.assertEqual("archived log line\n", payload["log_tail"])
            expected_keys = set(vars(archived).keys())
            self.assertTrue(expected_keys.issubset(payload.keys()),
                            f"response_model stripped Run fields: {sorted(expected_keys - set(payload.keys()))}")
            self.assertEqual(checker_rows, payload["checker_results"])
            self.assertEqual(bug_rows, payload["bugs"])
            self.assertEqual("H2", payload["db_type"])
            self.assertEqual(3, payload["hist_count"])
        self.assertIsNone(serialize(None))

    def test_committed_openapi_types_match_fastapi_schemas(self):
        rendered = self.gen.render_openapi_types(self.main.app.openapi())
        target = Path("frontend/src/api/openapi-types.d.ts")
        self.assertTrue(target.is_file(), "frontend/src/api/openapi-types.d.ts must be committed")
        self.assertEqual(rendered, target.read_text(encoding="utf-8"),
                         "Run python scripts/generate_openapi_types.py after changing OpenAPI schemas")


if __name__ == "__main__":
    unittest.main()
