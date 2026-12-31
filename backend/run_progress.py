"""Bounded, cursor-based log tail and structured progress.json reading for Web polling."""

import json
import math
import os
import threading
from collections import OrderedDict
from typing import Any, Dict, List, Optional

from pydantic import BaseModel, ConfigDict, Field

MAX_TAIL_CHARS = 32768
MAX_READ_BYTES = 65536
MAX_PROGRESS_BYTES = 65536
MAX_CACHED_FILES = 256
MAX_STAGE_ITEMS = 32


class LogTailReader:
    """Incrementally reads appended bytes with per-file cursors and handles rotation/truncation.

    Returns the cached bounded tail so callers see idempotent snapshots while unchanged bytes are
    never re-read. A file that rotated (inode change), shrank (truncation) or jumped past the read
    budget falls back to a single bounded tail read from the new end.
    """

    def __init__(self, *, max_tail_chars=MAX_TAIL_CHARS, max_read_bytes=MAX_READ_BYTES,
                 max_files=MAX_CACHED_FILES):
        self.max_tail_chars = max_tail_chars
        self.max_read_bytes = max_read_bytes
        self.max_files = max_files
        self._entries = OrderedDict()
        self._lock = threading.Lock()

    def clear(self):
        with self._lock:
            self._entries.clear()

    def tail(self, path, max_chars=None):
        if not path:
            return ""
        limit = max_chars or self.max_tail_chars
        try:
            st = os.stat(path)
        except OSError:
            return ""
        key = os.path.normcase(os.path.abspath(os.fspath(path)))
        inode = getattr(st, "st_ino", 0)
        dev = getattr(st, "st_dev", 0)

        with self._lock:
            entry = self._entries.get(key)
            rotated = (
                entry is None
                or (inode and entry["ino"] != inode)
                or (dev and entry["dev"] != dev)
                or st.st_size < entry["offset"]
            )
            prev_tail = "" if rotated else entry["tail"]
            start = max(0, st.st_size - self.max_read_bytes) if rotated else entry["offset"]
            if st.st_size - start > self.max_read_bytes:
                start = max(0, st.st_size - self.max_read_bytes)
                prev_tail = ""
            count = max(0, st.st_size - start)
            raw = b""
            if count > 0:
                try:
                    with open(path, "rb") as handle:
                        handle.seek(start)
                        raw = handle.read(self.max_read_bytes)
                except OSError:
                    raw = b""
            raw = _complete_utf8_prefix(raw)
            offset = start + len(raw)
            chunk = raw.decode("utf-8", errors="replace").replace("\r\n", "\n")
            combined = (prev_tail + chunk)[-limit:]
            self._entries[key] = {"ino": inode, "dev": dev, "offset": offset, "tail": combined}
            self._entries.move_to_end(key)
            while len(self._entries) > self.max_files:
                self._entries.popitem(last=False)
            return combined


def _complete_utf8_prefix(raw: bytes) -> bytes:
    """Keep only complete UTF-8 sequences at a byte cursor so partial chars are re-read next poll."""
    if not raw:
        return raw
    for i in range(len(raw) - 1, max(-1, len(raw) - 4), -1):
        byte = raw[i]
        if byte < 0x80:
            return raw
        if byte >= 0xC0:
            need = 2 if byte < 0xE0 else (3 if byte < 0xF0 else (4 if byte < 0xF8 else 1))
            return raw if len(raw) - i >= need else raw[:i]
    return raw


def read_progress_file(path, max_bytes=MAX_PROGRESS_BYTES) -> Optional[dict]:
    """Read progress.json only when small and structurally valid; malformed files yield None."""
    try:
        st = os.stat(path)
        if st.st_size <= 0 or st.st_size > max_bytes:
            return None
        with open(path, "rb") as handle:
            raw = handle.read(max_bytes + 1)
        if len(raw) > max_bytes:
            return None
        data = json.loads(raw.decode("utf-8"))
    except (OSError, ValueError, UnicodeDecodeError):
        return None
    if not isinstance(data, dict):
        return None
    stage = data.get("stage")
    if not isinstance(stage, str) or not stage:
        return None

    pct = data.get("percentage")
    percentage = None
    if isinstance(pct, (int, float)) and not isinstance(pct, bool) and math.isfinite(pct):
        percentage = min(100.0, max(0.0, float(pct)))

    def _non_negative_int(name):
        value = data.get(name, 0)
        return max(0, value) if isinstance(value, int) and not isinstance(value, bool) else 0

    stages = []
    raw_stages = data.get("stages")
    if isinstance(raw_stages, list):
        for item in raw_stages[-MAX_STAGE_ITEMS:]:
            if isinstance(item, dict) and isinstance(item.get("name"), str):
                ts = item.get("timestamp", 0)
                stages.append({
                    "name": item["name"][:200],
                    "timestamp": ts if isinstance(ts, int) and not isinstance(ts, bool) else 0,
                })

    finished = data.get("finished")
    version = data.get("version", 1)
    return {
        "version": version if isinstance(version, int) and not isinstance(version, bool) else 1,
        "stage": stage[:200],
        "percentage": percentage,
        "completed_units": _non_negative_int("completed_units"),
        "total_units": _non_negative_int("total_units"),
        "elapsed_ms": _non_negative_int("elapsed_ms"),
        "updated_at": _non_negative_int("updated_at"),
        "finished": finished if isinstance(finished, bool) else False,
        "stages": stages,
    }


class StageTransitionModel(BaseModel):
    name: str
    timestamp: int = 0


class RunProgressModel(BaseModel):
    version: int = 1
    stage: str
    percentage: Optional[float] = None
    completed_units: int = 0
    total_units: int = 0
    elapsed_ms: int = 0
    updated_at: int = 0
    finished: bool = False
    stages: List[StageTransitionModel] = Field(default_factory=list)


class RunStatusResponse(BaseModel):
    """OpenAPI-visible status contract for /run/{run_id}; declares every Run field so none is stripped."""

    model_config = ConfigDict(extra="allow", from_attributes=True)

    run_id: Optional[int] = None
    db_type: Optional[str] = None
    db_isolation: Optional[str] = None
    checker_isolation: Optional[str] = None
    timestamp: Optional[int] = None
    hist_count: Optional[int] = None
    bug_count: Optional[int] = None
    dir_path: Optional[str] = None
    status: Optional[str] = None
    percentage: Optional[float] = None
    error: Optional[str] = None
    run_uid: Optional[str] = None
    checker_results: Optional[List[Dict[str, Any]]] = None
    bugs: List[Dict[str, Any]] = Field(default_factory=list)
    profile_path_list: List[str] = Field(default_factory=list)
    runtime_info_path: Optional[str] = None
    runtime_stage_path: Optional[str] = None
    progress: Optional[RunProgressModel] = None
    log_tail: Optional[str] = None


LOG_READER = LogTailReader()
