import glob
import json
import logging
import os
import queue
import re
import shutil
import signal
import subprocess
import tempfile
import platform
import sys
import threading
import time
import uuid
import zipfile
from dataclasses import dataclass, field
from itertools import count
from pathlib import Path
from typing import Any, Optional

from pandas.errors import EmptyDataError
import uvicorn
from fastapi import FastAPI, Request, Body, HTTPException
from fastapi import File, UploadFile
from starlette.background import BackgroundTask
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, JSONResponse
from starlette.exceptions import HTTPException as StarletteHTTPException
from starlette.concurrency import run_in_threadpool

if __package__:
    from .jdbc_cleanup import WARNING as CLEANUP_WARNING, pending_tables
    from .run_progress import LOG_READER, RunStatusResponse, read_progress_file
    from .metrics import build_profile_result, runtime_info, runtime_stages
    from .graph_view import graph_response, read_dot
    from .result_store import Bug, BugStore, Run, RunStore, load_bug_metadata, load_run_metadata, refresh_indexes, write_json
    from .run_inputs import (
        HISTORY_EXTENSIONS, file_sha256, find_upload, list_packaged_histories,
        load_checker_catalog, normalize_options, packaged_history, property_value, save_upload,
    )
else:
    from jdbc_cleanup import WARNING as CLEANUP_WARNING, pending_tables
    from run_progress import LOG_READER, RunStatusResponse, read_progress_file
    from metrics import build_profile_result, runtime_info, runtime_stages
    from graph_view import graph_response, read_dot
    from result_store import Bug, BugStore, Run, RunStore, load_bug_metadata, load_run_metadata, refresh_indexes, write_json
    from run_inputs import (
        HISTORY_EXTENSIONS, file_sha256, find_upload, list_packaged_histories,
        load_checker_catalog, normalize_options, packaged_history, property_value, save_upload,
    )


try:
    from backend.diagnostics import (
        error_code_for, redact_config_text, redact_json_text, redact_json_value, redact_log_text, tail_file,
        sanitize_database_url, without_database_password,
    )
except ImportError:
    from diagnostics import (
        error_code_for, redact_config_text, redact_json_text, redact_json_value, redact_log_text, tail_file,
        sanitize_database_url, without_database_password,
    )

app = FastAPI()
logger = logging.getLogger("isovista.backend")
logger.addHandler(logging.NullHandler())
LOG_TAIL_BYTES = 1024 * 1024
MAX_META_BYTES = 2 * 1024 * 1024
origins = [o.strip() for o in os.getenv("ISOVISTA_WEB_ORIGINS", "").split(",") if o.strip()]
MAX_UPLOAD_BYTES = int(os.getenv("ISOVISTA_MAX_UPLOAD_BYTES", 64 * 1024 * 1024))
if MAX_UPLOAD_BYTES <= 0:
    raise ValueError("ISOVISTA_MAX_UPLOAD_BYTES must be positive")

app.add_middleware(
    CORSMiddleware,
    allow_origins=origins,
    allow_origin_regex=r"https?://(127\.0\.0\.1|localhost|\[::1\])(:[0-9]+)?",
    allow_methods=["*"],
    allow_headers=["*"],
)

dbtest_path = os.environ.get("ISOVISTA_JAR") or "DBTest-1.0-SNAPSHOT-shaded.jar"
result_path = "result"
current_path = "current"
# Every run gets its own working directory, so parallel runs cannot overwrite each other's
# history snapshots, current/ log or result directory.
workspace_path = "workspaces"


bug_store = BugStore(result_path)
run_store = RunStore(result_path)
refresh_indexes(bug_store, run_store)


@app.get("/history_count")
async def get_history_count():
    return bug_store.hist_count


@app.get("/bug_count")
async def get_bug_count():
    return bug_store.bug_count


@app.get("/checkers")
async def get_checkers():
    return await run_in_threadpool(load_checker_catalog)


@app.get("/packaged_histories")
async def get_packaged_histories():
    return await run_in_threadpool(list_packaged_histories)


@dataclass
class ActiveRun:
    """A queued, running or just finished run with its own working directory."""
    run_uid: str
    config: str
    work_dir: str
    result_dir: str
    status: str = "Pending"
    percentage: float = 0
    error: str = ""
    submitted_at: float = field(default_factory=time.time)
    submitted_order: int = 0
    started_order: int = 0
    started_at: float = 0
    ended_at: float = 0
    worker_claimed: bool = False
    stop_requested: bool = False
    finalizing: bool = False
    process: Optional[subprocess.Popen] = None
    job: Any = None
    done_event: threading.Event = field(default_factory=threading.Event)
    archive_completed: bool = False
    history_input: Optional[Path] = None


run_lock = threading.RLock()
# Serialize index writers and tag edits. Never wait for this lock while holding run_lock.
archive_lock = threading.Lock()
active_runs = {}
run_queue = queue.Queue()
run_order = count(1)


def new_run(config):
    run_uid = f"run_{uuid.uuid4().hex}"
    return ActiveRun(
        run_uid=run_uid,
        config=config,
        work_dir=os.path.join(workspace_path, run_uid),
        result_dir=os.path.join(result_path, run_uid),
    )


def register_run(run):
    with run_lock:
        run.submitted_order = next(run_order)
        active_runs[run.run_uid] = run


def max_parallel_runs():
    try:
        return max(1, int(os.environ.get("ISOVISTA_MAX_PARALLEL_RUNS", "1")))
    except ValueError:
        return 1


def serialize_config(options):
    return "".join(f"{key}={property_value(value)}\n" for key, value in options.items())


@app.post("/run")
def run_task(params: Any = Body(None)):
    try:
        options = normalize_options(params)
        upload = params.get("upload_id")
        if upload is not None or str(options.get("workload.skipgeneration", "")).lower() == "true":
            if str(options.get("workload.skipgeneration", "")).lower() != "true":
                raise ValueError("upload_id requires workload_skipgeneration=true")
            history_type = str(options.get("history.type", "text")).lower()
            extension = HISTORY_EXTENSIONS.get(history_type)
            if extension is None:
                raise ValueError("history_type must be text or elle")
            options["history.type"] = history_type
            path = options.pop("history.path", None)
            source = find_upload(workspace_path, upload) if upload is not None else packaged_history(path, extension)
        else:
            source = None
            options.pop("history.path", None)
        run = new_run(serialize_config(options))
        if source is not None:
            work_dir = Path(run.work_dir)
            work_dir.mkdir(parents=True)
            try:
                run.history_input = work_dir / f"history_input{extension}"
                shutil.copyfile(source, run.history_input)
            except OSError:
                shutil.rmtree(work_dir, ignore_errors=True)
                raise
    except FileNotFoundError as error:
        raise HTTPException(status_code=404, detail=str(error)) from error
    except (ValueError, OSError) as error:
        raise HTTPException(status_code=400, detail=str(error)) from error
    register_run(run)
    run_queue.put(run)
    return {"run_uid": run.run_uid}




def java_output_path(result_dir, work_dir):
    """The config handed to Java keeps a relative output path, so the archived artifact does
    not contain a machine specific absolute directory."""
    try:
        relative = os.path.relpath(result_dir, work_dir)
    except ValueError:
        return str(result_dir)
    return relative


def apply_run_paths(config, result_path_root, work_dir, run_uid, history_input=None):
    """Assign the output directory and the immutable upload snapshot."""
    managed_fields = ("output.path=", "output.run_id=")
    if history_input is not None:
        managed_fields += ("history.path=",)
    lines = [line for line in config.splitlines() if not line.startswith(managed_fields)]
    output_path = Path(java_output_path(result_path_root, work_dir)).as_posix()
    lines.append(f"output.path={property_value(output_path)}")
    lines.append(f"output.run_id={run_uid}")
    if history_input is not None:
        lines.append(f"history.path={property_value(history_input.resolve().as_posix())}")
    return "\n".join(lines) + "\n"


def _web_raw_json(path):
    try:
        if Path(path).is_file():
            loaded = json.loads(Path(path).read_text(encoding="utf-8"))
            if isinstance(loaded, dict):
                return loaded
    except (OSError, ValueError) as exc:
        logger.warning("Could not read JSON %s: %s", path, exc)
    return None


def web_checker_results(run):
    """Collect this run's checker_results from metadata.json or run.json without losing valid verdicts."""
    run_dir = Path(run.result_dir)
    for source in (_web_raw_json(run_dir / "metadata.json"), _web_raw_json(run_dir / "run.json")):
        if not source:
            continue
        declared_run_id = source.get("run_id")
        if declared_run_id is not None and declared_run_id != run.run_uid:
            # Never attribute another run's checker results to this failed run.
            continue
        checks = source.get("checker_results")
        if isinstance(checks, list) and checks and all(isinstance(c, dict) for c in checks):
            return checks
    return []


def _web_oom_evidence(run, checker_results):
    """Only run-attributable OOM evidence: checker OOM report, private workDir OOM hs_err, private output.log OOM.

    Never reads shared cgroup counters; never classifies bare exit 137 or SIGSEGV as OOM.
    """
    for check in checker_results:
        if check.get("status") == "oom":
            return "checker reported out of memory"
    work_dir = Path(run.work_dir)
    if work_dir.is_dir():
        try:
            for hs_err in sorted(work_dir.glob("hs_err_pid*.log")):
                if not hs_err.is_file():
                    continue
                with hs_err.open("rb") as stream:
                    head = stream.read(8192).decode("utf-8", errors="replace").lower()
                if "outofmemoryerror" in head or "insufficient memory" in head:
                    return "run workspace JVM fatal error log recorded OutOfMemoryError"
        except OSError as exc:
            logger.warning("Could not inspect private hs_err logs for %s: %s", run.run_uid, exc)
        log_file = work_dir / current_path / "output.log"
        if log_file.is_file():
            try:
                with log_file.open("rb") as stream:
                    stream.seek(0, 2)
                    size = stream.tell()
                    stream.seek(max(0, size - 65536))
                    tail = stream.read().decode("utf-8", errors="replace")
                if "java.lang.OutOfMemoryError" in tail:
                    return "Java process output.log recorded OutOfMemoryError"
            except OSError as exc:
                logger.warning("Could not inspect output.log tail for %s: %s", run.run_uid, exc)
    return None


def classify_web_failure(run, error, checker_results=None):
    """Unified Web failure_kind with priority oom > timeout > error.

    Returns (failure_kind, evidence_label); for user-requested Stopped runs returns (None, None).
    Bare exit 137 / -9 without OOM or timeout evidence maps to ('error', None).
    """
    if getattr(run, "stop_requested", False):
        return None, None
    if checker_results is None:
        checker_results = web_checker_results(run)
    oom_evidence = _web_oom_evidence(run, checker_results)
    if oom_evidence:
        return "oom", oom_evidence
    # Priority 2: explicit timeout evidence (checker-reported timeout or Web wall deadline flag).
    if getattr(run, "web_timed_out", False) or any(c.get("status") == "timeout" for c in checker_results):
        return "timeout", "verification deadline exceeded"
    # Priority 3: error (bare 137, exit 9, missing/invalid archive, launch/pipe errors).
    return "error", None


def record_failed_run(run, error, status="Failed", failure_kind=None, failure_evidence=None):
    run_dir = Path(run.result_dir)
    run_dir.mkdir(parents=True, exist_ok=True)
    metadata_path = run_dir / "metadata.json"
    metadata = load_run_metadata(metadata_path)
    if metadata is None:
        failed_run = config_to_run(run.config)
        metadata = {
            "db_type": failed_run.db_type,
            "db_isolation": failed_run.db_isolation,
            "checker_isolation": failed_run.checker_isolation,
            "timestamp": failed_run.timestamp,
            "history_count": 0,
            "bug_count": 0,
        }
    checker_results = web_checker_results(run)
    if failure_kind is None and status == "Failed":
        failure_kind, failure_evidence = classify_web_failure(run, error, checker_results)
    if "checker_results" not in metadata or not metadata.get("checker_results"):
        if checker_results:
            metadata["checker_results"] = checker_results
    metadata.update(status=status, error=str(error), run_id=run.run_uid)
    if failure_kind in ("oom", "timeout", "error"):
        metadata["failure_kind"] = failure_kind
        if failure_evidence:
            metadata["failure_evidence"] = failure_evidence
    else:
        metadata.pop("failure_kind", None)
        metadata.pop("failure_evidence", None)
    if run.history_input is not None and run.history_input.is_file():
        source_hash = file_sha256(run.history_input)
        archived = run_dir / f"history_source{run.history_input.suffix}"
        if not archived.is_file():
            shutil.copyfile(run.history_input, archived)
        elif file_sha256(archived) != source_hash:
            archived = run_dir / run.history_input.name
            shutil.copyfile(run.history_input, archived)
        metadata.update(history_source_artifact=archived.name, history_source_sha256=source_hash)
    manifest_path = run_dir / "run.json"
    manifest = None
    if manifest_path.is_file():
        try:
            loaded = json.loads(manifest_path.read_text(encoding="utf-8"))
            if isinstance(loaded, dict):
                manifest = loaded
        except (ValueError, OSError) as manifest_error:
            logger.warning("Failed to read interrupted manifest: %s", manifest_error)
    if manifest is None:
        manifest = {"schema_version": 1, "run_id": run.run_uid}
    manifest.update(status=status.lower(), error=str(error))
    if isinstance(manifest.get("checker_results"), list) and manifest["checker_results"]:
        if "checker_results" not in metadata or not metadata["checker_results"]:
            metadata["checker_results"] = manifest["checker_results"]
    if failure_kind in ("oom", "timeout", "error"):
        manifest["failure_kind"] = failure_kind
    else:
        manifest.pop("failure_kind", None)
    try:
        write_json(manifest_path, manifest)
    except OSError as manifest_error:
        logger.warning("Failed to write interrupted manifest: %s", manifest_error)
    config_file = run_dir / "config.properties"
    if not config_file.exists():
        config_file.write_text(without_database_password(run.config), encoding="utf-8")
    log_path = run_dir / "output.log"
    source_log = Path(run.work_dir) / current_path / "output.log"
    if not log_path.is_file() and source_log.is_file():
        shutil.copyfile(source_log, log_path)
    with log_path.open("a", encoding="utf-8") as file:
        file.write(f"\n{status}: {error}\n")
    write_json(metadata_path, metadata)


def resolve_jar_path():
    if os.path.isabs(dbtest_path):
        return dbtest_path
    return os.path.abspath(dbtest_path)


def verify_archived_run(result_dir, source_input):
    metadata = load_run_metadata(result_dir / "metadata.json")
    if metadata is None or metadata.get("status") != "Finished" or metadata.get("run_id") != result_dir.name:
        raise RuntimeError("Java exited without valid finished run metadata")
    manifest = json.loads((result_dir / "run.json").read_text(encoding="utf-8"))
    if manifest.get("run_id") != result_dir.name or manifest.get("status") != "completed":
        raise RuntimeError("Java exited without a completed manifest for this run")
    if source_input is not None:
        archive = result_dir / f"history_source{source_input.suffix}"
        source_hash = file_sha256(source_input)
        if (manifest.get("history_path") != archive.name or manifest.get("history_source_sha256") != source_hash
                or file_sha256(archive) != source_hash):
            raise RuntimeError("Archived history does not match the pinned input")


def refresh_archives(run):
    with archive_lock:
        try:
            # Freeze candidates before checking active IDs. Later submissions create new directories.
            names = os.listdir(run_store.directory)
            with run_lock:
                excluded = set(active_runs) - {run.run_uid}
            bugs = BugStore(bug_store.directory)
            runs = RunStore(run_store.directory)
            refresh_indexes(bugs, runs, excluded, names=names)
        except Exception:
            with run_lock:
                active_runs.pop(run.run_uid, None)
            raise
        with run_lock:
            bug_store.publish(bugs)
            run_store.publish(runs)
            active_runs.pop(run.run_uid, None)


class _WindowsProcessJob:
    """Tracks a run in a Windows Job Object configured with KILL_ON_JOB_CLOSE.

    Unlike TerminateProcess on the root Popen handle, terminating or closing this job kills
    every descendant Java/cmd process in the run tree, even when taskkill fails or stalls.
    """

    JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x2000
    JOB_OBJECT_EXTENDED_LIMIT_INFORMATION = 9
    PROCESS_SET_QUOTA = 0x0100
    PROCESS_TERMINATE = 0x0001

    def __init__(self, pid):
        import ctypes
        from ctypes import wintypes

        class IoCounters(ctypes.Structure):
            _fields_ = [(name, ctypes.c_ulonglong) for name in (
                "ReadOperationCount", "WriteOperationCount", "OtherOperationCount",
                "ReadTransferCount", "WriteTransferCount", "OtherTransferCount",
            )]

        class BasicLimitInfo(ctypes.Structure):
            _fields_ = [
                ("PerProcessUserTimeLimit", ctypes.c_longlong),
                ("PerJobUserTimeLimit", ctypes.c_longlong),
                ("LimitFlags", wintypes.DWORD),
                ("MinimumWorkingSetSize", ctypes.c_size_t),
                ("MaximumWorkingSetSize", ctypes.c_size_t),
                ("ActiveProcessLimit", wintypes.DWORD),
                ("AffinityLimit", ctypes.c_size_t),
                ("PriorityClass", wintypes.DWORD),
                ("SchedulingClass", wintypes.DWORD),
            ]

        class ExtendedLimitInfo(ctypes.Structure):
            _fields_ = [
                ("BasicLimitInformation", BasicLimitInfo),
                ("IoInfo", IoCounters),
                ("ProcessMemoryLimit", ctypes.c_size_t),
                ("JobMemoryLimit", ctypes.c_size_t),
                ("PeakProcessMemoryUsed", ctypes.c_size_t),
                ("PeakJobMemoryUsed", ctypes.c_size_t),
            ]

        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel32.CreateJobObjectW.argtypes = [ctypes.c_void_p, wintypes.LPCWSTR]
        kernel32.CreateJobObjectW.restype = wintypes.HANDLE
        kernel32.SetInformationJobObject.argtypes = [wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD]
        kernel32.SetInformationJobObject.restype = wintypes.BOOL
        kernel32.AssignProcessToJobObject.argtypes = [wintypes.HANDLE, wintypes.HANDLE]
        kernel32.AssignProcessToJobObject.restype = wintypes.BOOL
        kernel32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
        kernel32.OpenProcess.restype = wintypes.HANDLE
        kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
        kernel32.CloseHandle.restype = wintypes.BOOL
        kernel32.TerminateJobObject.argtypes = [wintypes.HANDLE, wintypes.UINT]
        kernel32.TerminateJobObject.restype = wintypes.BOOL

        self._kernel32 = kernel32
        self._ctypes = ctypes
        self._lock = threading.Lock()
        self._handle = None
        handle = kernel32.CreateJobObjectW(None, None)
        if not handle:
            raise OSError(ctypes.get_last_error(), "CreateJobObjectW failed")
        try:
            info = ExtendedLimitInfo()
            info.BasicLimitInformation.LimitFlags = self.JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
            if not kernel32.SetInformationJobObject(
                    handle, self.JOB_OBJECT_EXTENDED_LIMIT_INFORMATION,
                    ctypes.byref(info), ctypes.sizeof(info)):
                raise OSError(ctypes.get_last_error(), "SetInformationJobObject failed")
            proc_handle = kernel32.OpenProcess(
                self.PROCESS_SET_QUOTA | self.PROCESS_TERMINATE, False, int(pid))
            if not proc_handle:
                raise OSError(ctypes.get_last_error(), "OpenProcess for job assignment failed")
            try:
                if not kernel32.AssignProcessToJobObject(handle, proc_handle):
                    raise OSError(ctypes.get_last_error(), "AssignProcessToJobObject failed")
            finally:
                kernel32.CloseHandle(proc_handle)
        except Exception:
            kernel32.CloseHandle(handle)
            raise
        self._handle = handle

    def terminate(self):
        with self._lock:
            handle = self._handle
            if handle:
                self._kernel32.TerminateJobObject(handle, 1)

    def close(self):
        with self._lock:
            handle = self._handle
            self._handle = None
        if handle:
            self._kernel32.CloseHandle(handle)


def _kill_descendants_fallback(root_pid):
    """Best-effort recursive kill used only when no Windows Job Object is attached."""
    creationflags = subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0
    rows = []
    try:
        out = subprocess.run(
            ["powershell", "-NoProfile", "-Command",
             "Get-CimInstance Win32_Process | Select-Object ProcessId,ParentProcessId | ConvertTo-Json -Compress"],
            capture_output=True, text=True, timeout=15, creationflags=creationflags)
        loaded = json.loads(out.stdout or "[]")
        rows = loaded if isinstance(loaded, list) else ([loaded] if isinstance(loaded, dict) else [])
    except Exception:
        rows = []
    children = {}
    for row in rows:
        children.setdefault(row.get("ParentProcessId"), []).append(row.get("ProcessId"))
    ordered = []
    stack = list(children.get(root_pid, []))
    while stack:
        current = stack.pop()
        ordered.append(current)
        stack.extend(children.get(current, []))
    for pid in reversed(ordered):
        try:
            subprocess.run(["taskkill", "/PID", str(pid), "/T", "/F"],
                           capture_output=True, timeout=10, creationflags=creationflags)
        except (OSError, subprocess.TimeoutExpired):
            pass


def terminate_run(process, job=None):
    """Signal termination without requiring the caller to hold run_lock."""
    creationflags = subprocess.CREATE_NO_WINDOW if os.name == "nt" else 0
    try:
        if os.name == "posix" and isinstance(process.pid, int):
            try:
                os.killpg(process.pid, signal.SIGTERM)
            except ProcessLookupError:
                pass
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                try:
                    os.killpg(process.pid, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    pass
        elif os.name == "nt" and isinstance(process.pid, int):
            pid = int(process.pid)
            # Give Java's JDBC shutdown hook a chance to drop its private table.
            # Without a job, keep the root alive for taskkill to identify descendants.
            if process.stdin is not None and process.poll() is None:
                try:
                    process.stdin.write(b"X" if job is not None else b"T")
                    process.stdin.flush()
                    process.wait(timeout=3)
                except (OSError, ValueError, subprocess.TimeoutExpired):
                    pass  # old JAR, exited concurrently, or stalled cleanup
            taskkill_failed = False
            if process.poll() is None:
                try:
                    result = subprocess.run(["taskkill", "/PID", str(pid), "/T", "/F"],
                                            timeout=8, capture_output=True, creationflags=creationflags)
                    taskkill_failed = bool(result.returncode)
                except (OSError, subprocess.TimeoutExpired):
                    taskkill_failed = True
            if job is not None:
                job.terminate()
            elif taskkill_failed and process.poll() is None:
                _kill_descendants_fallback(pid)
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                if job is not None:
                    job.terminate()
                _kill_descendants_fallback(pid)
                try:
                    process.kill()
                except (OSError, ProcessLookupError):
                    pass
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    pass
        else:
            process.terminate()
    except ProcessLookupError:
        pass


def execute_run(run):
    work_dir = Path(run.work_dir)
    result_dir = Path(run.result_dir)
    source_input = run.history_input
    with run_lock:
        if run.archive_completed or run.finalizing or run.worker_claimed:
            return
        run.worker_claimed = True
    try:
        if run.stop_requested:
            raise RuntimeError("Run cancelled before launch")
        work_dir.mkdir(parents=True, exist_ok=True)
        result_dir.mkdir(parents=True, exist_ok=True)
        runtime_config = apply_run_paths(run.config, result_path, run.work_dir, run.run_uid, source_input)
        # Never stage JDBC credentials on disk, even if the worker itself is killed.
        payload = runtime_config.encode("ascii")
        frame = len(payload).to_bytes(4, "big", signed=True) + payload
        with run_lock:
            if run.stop_requested:
                raise RuntimeError("Run cancelled before launch")
            run.status = "Running"
            run.started_at = time.time()
            run.started_order = next(run_order)
        logger.info("start running %s", run.run_uid)
        environment = os.environ.copy()
        environment.setdefault("ISOVISTA_ROOT", str(Path.cwd()))
        environment["ISOVISTA_TRACK_REGISTER"] = "1"
        if os.name == "nt":
            environment["ISOVISTA_STOP_PIPE"] = "1"
        process = subprocess.Popen(["java", "-jar", resolve_jar_path(), "--web-config"],
                                   stdin=subprocess.PIPE,
                                   cwd=str(work_dir), env=environment, start_new_session=os.name == "posix")
        job = None
        if os.name == "nt" and isinstance(process.pid, int):
            try:
                job = _WindowsProcessJob(process.pid)
            except OSError as job_error:
                logger.warning("Could not attach %s to a Windows Job Object: %s", run.run_uid, job_error)
        # Publish the process only once the configuration frame is complete.
        # Otherwise a concurrent Windows stop byte could corrupt the payload.
        try:
            process.stdin.write(frame)
            process.stdin.flush()
        except (OSError, ValueError):
            try:
                process.stdin.close()
            except OSError:
                pass
            try:
                terminate_run(process, job)
            finally:
                if job is not None:
                    job.close()
            raise RuntimeError("Failed to deliver Web configuration. Check that the JAR matches the backend.") from None
        with run_lock:
            run.process = process
            run.job = job
            stop_requested_here = run.stop_requested
        if stop_requested_here:
            terminate_run(process, job)
        exit_code = process.wait()
        if getattr(process, "stdin", None) is not None:
            process.stdin.close()
        with run_lock:
            run.finalizing = True
        try:
            if exit_code != 0:
                raise RuntimeError(f"Java process exited with code {exit_code}")
            verify_archived_run(result_dir, source_input)
        except Exception as exit_error:
            if run.stop_requested:
                raise RuntimeError(f"Run stopped ({exit_error})")
            raise
    except Exception as error:
        with run_lock:
            run.finalizing = True
            status = "Stopped" if run.stop_requested else "Failed"
            run.error = str(error)
        # Pending DDL is evidence for manual inspection, never authorization to drop a table.
        try:
            pending = pending_tables(work_dir)
        except OSError:
            pending = []
        if pending:
            error = RuntimeError(f"{error}. {CLEANUP_WARNING}" + ", ".join(pending))
            with run_lock:
                run.error = str(error)
        logger.warning("Run %s: %s", status.lower(), error)
        for attempt in range(2):
            try:
                record_failed_run(run, error, status)
                break
            except Exception as record_error:
                logger.error("Failed to archive %s run: %s", status.lower(), record_error)
                if attempt == 0:
                    time.sleep(0.1)
    finally:
        with run_lock:
            job_to_close = run.job
            run.job = None
        if job_to_close is not None:
            try:
                job_to_close.close()
            except Exception as job_close_error:
                logger.warning("Failed to close run job object: %s", job_close_error)
        for attempt in range(2):
            shutil.rmtree(work_dir, ignore_errors=True)
            if not work_dir.exists():
                break
            time.sleep(0.2)
        if work_dir.exists():
            logger.warning("Could not remove run workspace %s", work_dir)
        with run_lock:
            run.process = None
            run.ended_at = time.time()
            run.archive_completed = True
        try:
            refresh_archives(run)
        except Exception as error:
            logger.warning("Failed to refresh run results: %s", error)
        finally:
            run.done_event.set()


def run_worker():
    while True:
        run = run_queue.get()
        try:
            execute_run(run)
        except Exception as error:
            logger.error("Unexpected worker error for %s: %s", run.run_uid, error)
        finally:
            run_queue.task_done()


# One worker by default: parallel runs are opt-in because they compete for the same CPU,
# memory and database. Set ISOVISTA_MAX_PARALLEL_RUNS to run isolated runs concurrently.
for _ in range(max_parallel_runs()):
    worker = threading.Thread(target=run_worker)
    worker.daemon = True
    worker.start()


@app.put("/stop")
async def stop_run(run: Optional[str] = None):
    with run_lock:
        target = active_run(run)
        if (target is None or active_runs.get(target.run_uid) is not target
                or target.finalizing
                or target.status not in ("Pending", "Running")
                or (target.process is not None and target.process.poll() is not None)):
            return JSONResponse(status_code=409, content={"message": "No active run", "code": error_code_for(409, "No active run")})
        if target.process is None and run is None:
            return JSONResponse(status_code=409, content={"message": "No active process", "code": error_code_for(409, "No active process")})
        target.stop_requested = True
        target.status = "Stopping"
        process = target.process
        job = target.job
        # A worker may already be preparing files or attaching a job before publishing its PID.
        if process is None and target.worker_claimed:
            return {"message": "Stop requested", "run_uid": target.run_uid}
        if process is None:
            target.finalizing = True

    if process is not None:
        await run_in_threadpool(terminate_run, process, job)
        if isinstance(getattr(process, "pid", None), int):
            await run_in_threadpool(target.done_event.wait, 30)
    else:
        error = "Run cancelled before launch"
        try:
            await run_in_threadpool(record_failed_run, target, error, "Stopped")
        except Exception as record_error:
            logger.error("Failed to archive stopped pending run: %s", record_error)
        shutil.rmtree(target.work_dir, ignore_errors=True)
        with run_lock:
            target.error = error
            target.ended_at = time.time()
            target.archive_completed = True
        try:
            await run_in_threadpool(refresh_archives, target)
        finally:
            target.done_event.set()
    return {"message": "Stop requested", "run_uid": target.run_uid}


def config_to_run(config):
    pattern = r'^(db\.type|db\.isolation|checker\.isolation|workload\.history)=(.+)$'
    matches = re.findall(pattern, config, re.MULTILINE)
    result = {}

    for match in matches:
        key = match[0]
        value = match[1]
        result[key] = value

    checker_isolation = result.get('checker.isolation', '[]')
    return Run(0, result.get('db.type', 'UNKNOWN'), result.get('db.isolation', 'UNKNOWN'), checker_isolation,
               int(time.time() * 1000), result.get('workload.history', '0'), 0, '', status='Pending', percentage=0)


def get_current_run_percentage(run):
    work_dir = run.get("work_dir") if isinstance(run, dict) else getattr(run, "work_dir", None)
    if work_dir:
        progress = read_progress_file(os.path.join(work_dir, current_path, "progress.json"))
        if progress is not None and progress.get("percentage") is not None:
            return progress["percentage"]
    log = current_log(run)
    if not log:
        return 0
    pattern = r"\d+\s+of\s+\d+"
    match = re.findall(pattern, log)
    if not match:
        return 0
    match = match[-1]
    cur = int(match.split(" ")[0])
    total = int(match.split(" ")[2])
    return (cur - 1) / total * 100 if total > 0 else 0


def to_run(record):
    run = config_to_run(record.config)
    run.status = record.status
    run.error = record.error
    run.dir_path = record.result_dir
    run.run_uid = record.run_uid
    run.timestamp = int(record.submitted_at * 1000)
    run.progress = read_progress_file(os.path.join(record.work_dir, current_path, "progress.json"))
    run.log_tail = LOG_READER.tail(os.path.join(record.work_dir, current_path, "output.log"))
    if record.status == "Running":
        run.percentage = get_current_run_percentage(record)
    return run


def active_run(run_uid=None):
    """The requested run, or the most recently started active run when none is given.

    Accepts a run uid or an already held run record: the live endpoints are also called
    internally with the record they just iterated over.
    """
    if isinstance(run_uid, ActiveRun):
        with run_lock:
            return run_uid if active_runs.get(run_uid.run_uid) is run_uid else None
    with run_lock:
        if run_uid:
            return active_runs.get(run_uid)
        candidates = [record for record in active_runs.values() if record.status in ("Running", "Pending")]
        if not candidates:
            return None
        return max(candidates, key=lambda record: (record.started_order, record.submitted_order))


def current_runs():
    result = []
    with run_lock:
        records = [record for record in active_runs.values() if record.status in ("Running", "Pending", "Stopping")]
        archived_ids = list(run_store.run_map)
    for record in records:
        result.append(to_run(record))
    max_run_id = max(archived_ids, default=0)
    for item in result:
        item.run_id = max_run_id + 1
        max_run_id += 1
    return result


@app.get("/bug_list")
async def get_bug_list():
    return list(bug_store.bug_map.values())


@app.get("/run_list")
async def get_run_list():
    with run_lock:
        running = current_runs()
        archived = list(run_store.run_map.values())
    active_uids = {run.run_uid for run in running}
    return [run for run in archived if run.run_uid not in active_uids] + running


@app.get("/run/{run_id}", response_model=Optional[RunStatusResponse])
async def get_run(run_id: str):
    with run_lock:
        record = active_runs.get(run_id)
        archived = None if record is not None else run_store.get(run_id)
    if record is not None:
        return to_run(record)
    if archived is not None:
        progress_path = os.path.join(archived.dir_path, "progress.json")
        if not os.path.isfile(progress_path):
            progress_path = os.path.join(archived.dir_path, current_path, "progress.json")
        archived.progress = read_progress_file(progress_path)
        log_path = os.path.join(archived.dir_path, "output.log")
        if not os.path.isfile(log_path):
            log_path = os.path.join(archived.dir_path, current_path, "output.log")
        archived.log_tail = LOG_READER.tail(log_path)
    return archived


def get_bug(bug_id):
    try:
        return bug_store.get(bug_id)
    except (KeyError, TypeError, ValueError) as error:
        raise HTTPException(status_code=404, detail="Bug not found") from error


@app.get("/view/{bug_id}")
async def view_bug(bug_id: str):
    bug = get_bug(bug_id)
    metadata = load_bug_metadata(bug.bug_dir)
    counterexample = bug.counterexample_path()
    note = metadata.get("counterexample_note")
    has_note = isinstance(note, str) and bool(note.strip())
    if counterexample == bug.dot_path:
        response = await run_in_threadpool(read_dot, counterexample)
        if not response.get("nodes") and has_note:
            response["message"] = (response.get("message") or "Conflict graph is not available.") + f" Reason: {note.strip()}."
    elif counterexample:
        response = graph_response(
            counterexample={"format": "svg", "ref": os.path.basename(counterexample)},
            message="This checker archives its counterexample as an SVG plot. Download the bug archive to open it.",
        )
    elif metadata.get("status") == "reject" or has_note:
        reason = f" Reason: {note.strip()}." if has_note else ""
        response = graph_response(
            message="Rejected, but counterexample graph is not available." + reason
                    + " Download the archived history from the bug archive.",
        )
    else:
        response = graph_response(
            message="Conflict graph is not available for this checker. Download the archived history from the bug archive.",
        )
    response["context"] = {
        "checker": metadata.get("checker"),
        "isolation": bug.checker_isolation,
        "run_uid": bug.bug_uid.split(":", 1)[0] if bug.bug_uid else None,
        "bug_uid": bug.bug_uid or str(bug_id),
    }
    return response


@app.exception_handler(StarletteHTTPException)
async def http_exception_handler(request: Request, exc: StarletteHTTPException):
    content = {"detail": exc.detail, "code": error_code_for(exc.status_code, exc.detail)}
    return JSONResponse(status_code=exc.status_code, content=content, headers=getattr(exc, "headers", None))


class DiagnosticBundle:
    """Self-contained troubleshooting zip without password material; scope is one run or environment."""

    def __init__(self, run_uid=None):
        self.requested_run = run_uid or None
        self.active = active_run(run_uid) if run_uid else None
        self.archived = None if self.active is not None else (run_store.get(run_uid) if run_uid else None)
        if run_uid and self.active is None and self.archived is None:
            raise HTTPException(status_code=404, detail="Run not found")
        self.run_uid = run_uid
        self.summary = self._summary()

    def _summary(self):
        with run_lock:
            live = [{"run_uid": item.run_uid, "status": item.status,
                     "percentage": item.percentage, "error": item.error}
                    for item in active_runs.values()]
        summary = {
            "schema_version": 1,
            "generated_at": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "platform": platform.platform(),
            "python": sys.version.split()[0],
            "git_commit": os.environ.get("ISOVISTA_COMMIT") or None,
            "scope_run": self.run_uid,
            "counts": {"runs": run_store.run_count, "bugs": bug_store.bug_count, "histories": bug_store.hist_count},
            "active_runs": live,
        }
        work_dir = None
        if self.active is not None:
            summary["run"] = {
                "run_uid": self.active.run_uid,
                "status": self.active.status,
                "error": self.active.error,
                "work_dir": os.path.basename(os.path.normpath(self.active.work_dir)),
            }
            if os.path.isdir(self.active.work_dir):
                work_dir = self.active.work_dir
        elif self.archived is not None:
            metadata = {}
            meta_path = Path(self.archived.dir_path) / "metadata.json"
            if meta_path.is_file() and meta_path.stat().st_size <= MAX_META_BYTES:
                try:
                    loaded = json.loads(meta_path.read_text(encoding="utf-8"))
                    if isinstance(loaded, dict):
                        metadata = {k: loaded[k] for k in ("status", "error", "db_type", "db_isolation",
                                                                       "checker_isolation", "checker_results") if k in loaded}
                except (OSError, ValueError):
                    pass
            summary["run"] = {"run_uid": self.archived.run_uid, "status": self.archived.status,
                              "error": self.archived.error, "metadata": metadata}
        if work_dir:
            try:
                summary["jdbc_cleanup_candidates"] = pending_tables(work_dir)
            except Exception as error:
                logger.debug("Diagnostics skipped JDBC inspection: %s", error)
                summary["jdbc_cleanup_candidates"] = []
        return summary

    def zip(self, zip_path):
        if self.active is not None:
            target_dir = Path(self.active.result_dir)
        elif self.archived is not None:
            target_dir = Path(self.archived.dir_path)
        else:
            target_dir = Path(run_store.directory)
        config_source = None
        if self.active is not None:
            config_source = self.active.config
        else:
            config_file = target_dir / "config.properties"
            if config_file.is_file():
                config_source = tail_file(config_file, MAX_META_BYTES)
            else:
                fallback_cfg = Path("config.properties")
                if fallback_cfg.is_file():
                    config_source = tail_file(fallback_cfg, MAX_META_BYTES)
        log_candidates = [target_dir / "output.log"]
        if self.active is not None:
            log_candidates.append(Path(self.active.work_dir) / current_path / "output.log")
        else:
            log_candidates.extend([target_dir / current_path / "output.log",
                                   Path("output.log"), Path("current") / "output.log"])
        log_text = None
        for candidate in log_candidates:
            log_text = tail_file(candidate)
            if log_text is not None:
                break
        with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_DEFLATED) as archive:
            archive.writestr("diagnostic.json", json.dumps(redact_json_value(self.summary), ensure_ascii=False, indent=2))
            if config_source is not None:
                archive.writestr("config.properties", redact_config_text(config_source))
            for name in ("metadata.json", "run.json"):
                path = target_dir / name
                if path.is_file():
                    text = tail_file(path, MAX_META_BYTES)
                    if text is not None:
                        archive.writestr(name, redact_json_text(text))
            if log_text is not None:
                archive.writestr("output.log", redact_log_text(log_text))


@app.get("/diagnostics/bundle")
async def get_diagnostic_bundle(run: Optional[str] = None):
    bundle = await run_in_threadpool(DiagnosticBundle, run)
    label = re.sub(r"[^A-Za-z0-9_.-]", "_", bundle.run_uid or "environment")
    return zip_download_response(bundle, f"isovista-diagnostics-{label}.zip")


def zip_download_response(item, filename):
    descriptor, zip_path = tempfile.mkstemp(prefix="isovista-", suffix=".zip")
    os.close(descriptor)
    try:
        item.zip(zip_path)
    except Exception:
        os.remove(zip_path)
        raise
    return FileResponse(zip_path, filename=filename,
                        background=BackgroundTask(lambda: os.remove(zip_path)))


@app.get("/download/{bug_id}")
async def download_bug(bug_id: str):
    return zip_download_response(get_bug(bug_id), f"bug-{bug_id}.zip")


@app.get("/download_run/{run_id}")
async def download_run(run_id: str):
    run = run_store.get(run_id)
    if run is None:
        raise HTTPException(status_code=404, detail="Run not found")
    return zip_download_response(run, f"run-{run_id}.zip")


@app.get("/download_dot/{bug_id}")
async def download_dot(bug_id: str):
    bug = get_bug(bug_id)
    if not os.path.isfile(bug.dot_path):
        raise HTTPException(status_code=404, detail="DOT artifact not found")
    return FileResponse(bug.dot_path, filename="conflict.dot")


@app.get("/current_log")
def current_log(run: Optional[str] = None):
    target = active_run(run)
    if target is None:
        return ""
    return LOG_READER.tail(os.path.join(target.work_dir, current_path, "output.log"))


@app.post("/bug/tag")
async def change_bug_tag(request: Request):
    data = await request.json()
    tags = {"tag_name": data["tag_name"], "tag_type": data["tag_type"]}
    with run_lock:
        uid = get_bug(data["bug_id"]).bug_uid
    await run_in_threadpool(save_bug_tag, uid, tags)


def save_bug_tag(uid, tags):
    with archive_lock:
        bug = get_bug(uid)
        write_json(Path(bug.bug_dir) / "tags.json", tags)
        bug.tag_name = tags["tag_name"]
        bug.tag_type = tags["tag_type"]


@app.get("/run_profile/{run_id}")
async def get_profile(run_id: str):
    run = run_store.get(run_id)
    if run is None or not run.profile_path_list:
        return None
    return await run_in_threadpool(build_profile_result, run.profile_path_list)


@app.get("/runtime_info/{run_id}")
async def get_runtime_info(run_id: str):
    run = run_store.get(run_id)
    if run is None or run.runtime_info_path is None:
        return None
    return await run_in_threadpool(runtime_info, run.runtime_info_path)


@app.get("/runtime_stage/{run_id}")
async def get_runtime_stage(run_id: str):
    run = run_store.get(run_id)
    if run is None or run.runtime_stage_path is None:
        return None
    return await run_in_threadpool(runtime_stages, run.runtime_stage_path)


@app.get("/current_runtime_stage")
async def get_current_runtime_stage(run: Optional[str] = None):
    target = active_run(run)
    if target is None:
        return ""
    try:
        path = os.path.join(target.work_dir, current_path, "runtime_stage.csv")
        return await run_in_threadpool(runtime_stages, path)
    except (OSError, EmptyDataError):
        return ""


@app.get("/current_run_id")
async def get_current_run_id():
    target = active_run()
    if target is not None:
        return next((run.run_id for run in current_runs() if run.run_uid == target.run_uid), None)
    return None


@app.get("/current_runtime_info")
async def get_current_runtime_info(run: Optional[str] = None):
    target = active_run(run)
    if target is None:
        return ""
    try:
        path = os.path.join(target.work_dir, current_path, "runtime_info.csv")
        return await run_in_threadpool(runtime_info, path)
    except (OSError, EmptyDataError):
        return ""


@app.get("/current_profile")
async def get_current_profile(run: Optional[str] = None):
    target = active_run(run)
    if target is None:
        return ""
    try:
        paths = await run_in_threadpool(glob.glob, os.path.join(target.work_dir, current_path, "*-profile.csv"))
        return await run_in_threadpool(build_profile_result, paths)
    except FileNotFoundError:
        return ""


@app.post("/upload/")
async def upload_file(file: UploadFile = File(...)):
    try:
        if file.size is not None and file.size > MAX_UPLOAD_BYTES:
            raise HTTPException(status_code=413, detail="Upload exceeds size limit")
        upload_id = await run_in_threadpool(save_upload, workspace_path, file.file, MAX_UPLOAD_BYTES)
        return JSONResponse(status_code=200, content={"message": "Upload succeeded!", "upload_id": upload_id})
    except OverflowError as error:
        raise HTTPException(status_code=413, detail="Upload exceeds size limit") from error
    except OSError as error:
        raise HTTPException(status_code=500, detail="Could not store upload") from error


if __name__ == "__main__":
    uvicorn.run(app, host="0.0.0.0", port=8000)
