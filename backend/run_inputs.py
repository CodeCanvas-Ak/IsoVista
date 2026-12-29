"""Validation and staging for the files passed to the Java runner."""

import hashlib
import json
import os
import re
import uuid
from pathlib import Path


OPTION_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]*")
UPLOAD_ID = re.compile(r"[0-9a-f]{32}")
HISTORY_EXTENSIONS = {"text": ".txt", "elle": ".edn"}
EXTENSION_TO_HISTORY_TYPE = {ext: kind for kind, ext in HISTORY_EXTENSIONS.items()}
PROPERTY_ALIASES = {
    "checker_timeout_ms": "checker.timeout_ms",
    "checker_elle_plot": "checker.elle_plot",
    "output_run_id": "output.run_id",
}
WEB_CHECKER_LABELS = {
    "READ_COMMITTED": "Read Committed",
    "REPEATABLE_READ": "Repeatable Read",
    "READ_ATOMICITY": "Read Atomicity",
    "TRANSACTIONAL_CAUSAL_CONSISTENCY": "Transactional Causal Consistency",
    "SNAPSHOT_ISOLATION": "Snapshot Isolation(PolySI)",
    "SERIALIZABLE": "Serializable(VeriStrong)",
    "POLYSI_SERIALIZABLE": "Serializable(PolySER)",
    "VIPER_SNAPSHOT_ISOLATION": "Snapshot Isolation(Viper)",
    "POLYSI+_SNAPSHOT_ISOLATION": "Snapshot Isolation(VeriStrong)",
    "ELLE_TRANSACTIONAL_CAUSAL_CONSISTENCY": "Transactional Causal Consistency(Elle)",
}


def _candidate_roots(root=None):
    roots = []
    if root is not None:
        roots.append(Path(root))
    env_root = os.environ.get("ISOVISTA_ROOT")
    if env_root:
        roots.append(Path(env_root))
    roots.append(Path.cwd())
    roots.append(Path(__file__).resolve().parents[1])
    unique = []
    seen = set()
    for item in roots:
        resolved = item.resolve()
        if resolved not in seen:
            seen.add(resolved)
            unique.append(resolved)
    return unique


def _display_label(entry):
    config = entry["config"]
    if config in WEB_CHECKER_LABELS:
        return WEB_CHECKER_LABELS[config]
    isolation = entry["isolation"].replace("_", " ").title()
    return f"{isolation}({entry['checker']})"


def load_checker_catalog(root=None):
    """Return Web-supported checkers from the shared Java/Python catalog."""
    for base in _candidate_roots(root):
        for rel in ("src/main/resources/isovista-checkers.json", "isovista-checkers.json"):
            candidate = base / rel
            if not candidate.is_file():
                continue
            entries = json.loads(candidate.read_text(encoding="utf-8"))
            result = []
            for entry in entries:
                formats = [fmt for fmt in entry.get("formats", []) if fmt in HISTORY_EXTENSIONS]
                if not formats:
                    continue
                result.append({
                    "config": entry["config"],
                    "checker": entry["checker"],
                    "isolation": entry["isolation"],
                    "label": _display_label(entry),
                    "short_label": entry.get("label") or entry["checker"],
                    "formats": formats,
                    "counterexamples": list(entry.get("counterexamples", [])),
                })
            return result
    raise FileNotFoundError("Shared checker catalog isovista-checkers.json not found")


def list_packaged_histories(root=None):
    """List server-side sample and regression histories accepted by packaged_history()."""
    base = Path(root).resolve() if root is not None else Path.cwd().resolve()
    items = []
    for group, rel_dir in (("examples", "examples/histories"), ("regression", "benchmarks/regression")):
        folder = base / rel_dir
        if not folder.is_dir():
            continue
        for file_path in sorted(folder.rglob("*")):
            if not file_path.is_file():
                continue
            history_type = EXTENSION_TO_HISTORY_TYPE.get(file_path.suffix.lower())
            if history_type is None:
                continue
            relative = file_path.relative_to(base).as_posix()
            display = file_path.relative_to(folder).as_posix()
            items.append({
                "path": relative,
                "name": display,
                "history_type": history_type,
                "group": group,
            })
    return items


def property_value(value):
    """Encode an option for java.util.Properties.load(InputStream)."""
    if isinstance(value, bool):
        value = str(value).lower()
    elif isinstance(value, (int, float)):
        value = str(value)
    elif isinstance(value, list) and all(isinstance(item, (str, int, float)) for item in value):
        value = "[" + ",".join(map(str, value)) + "]"
    if not isinstance(value, str):
        raise ValueError("Configuration values must be strings, numbers, booleans or lists of scalars")

    escaped = []
    for index, char in enumerate(value):
        if char in ("\\", "\n", "\r", "\t", "\f"):
            escaped.append({"\\": "\\\\", "\n": "\\n", "\r": "\\r", "\t": "\\t", "\f": "\\f"}[char])
        elif char == " " and index == 0:
            escaped.append("\\ ")
        elif not 32 <= ord(char) < 127:
            utf16 = char.encode("utf-16-be")
            escaped.extend("\\u" + utf16[offset:offset + 2].hex() for offset in range(0, len(utf16), 2))
        else:
            escaped.append(char)
    return "".join(escaped)


def normalize_options(params):
    if not isinstance(params, dict) or not params:
        raise ValueError("A non-empty configuration object is required")
    options = {}
    for key, value in params.items():
        if not isinstance(key, str) or not OPTION_NAME.fullmatch(key):
            raise ValueError("Invalid configuration option")
        if key != "upload_id":
            java_key = PROPERTY_ALIASES.get(key, key.replace("_", ".") if "." not in key else key)
            options[java_key] = value
    return options


def packaged_history(path, extension):
    """Allow server-side paths for project fixtures. Other histories enter through upload."""
    if not isinstance(path, str) or not path:
        raise ValueError("Provide upload_id or a packaged history path")
    candidate = Path(path).resolve()
    included_roots = [Path("examples/histories").resolve(), Path("benchmarks/regression").resolve()]
    if (candidate.suffix.lower() != extension or not candidate.is_file()
            or not any(candidate.is_relative_to(root) for root in included_roots)):
        raise ValueError("Provide upload_id or a packaged history path")
    return candidate


def save_upload(workspace, stream, limit):
    upload_dir = Path(workspace) / "uploads"
    upload_dir.mkdir(parents=True, exist_ok=True)
    upload_id = uuid.uuid4().hex
    destination = upload_dir / upload_id
    output = destination.open("xb")
    try:
        with output:
            total = 0
            while chunk := stream.read(1024 * 1024):
                total += len(chunk)
                if total > limit:
                    raise OverflowError("Upload exceeds size limit")
                output.write(chunk)
    except Exception:
        destination.unlink(missing_ok=True)
        raise
    return upload_id


def find_upload(workspace, upload_id):
    if not isinstance(upload_id, str) or not UPLOAD_ID.fullmatch(upload_id):
        raise ValueError("Invalid upload_id")
    source = Path(workspace) / "uploads" / upload_id
    if not source.is_file():
        raise FileNotFoundError("Upload does not exist")
    return source


def file_sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()
