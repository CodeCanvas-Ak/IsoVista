"""Validation and staging for the files passed to the Java runner."""

import hashlib
import re
import uuid
from pathlib import Path


OPTION_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9_.-]*")
UPLOAD_ID = re.compile(r"[0-9a-f]{32}")
HISTORY_EXTENSIONS = {"text": ".txt", "elle": ".edn"}
PROPERTY_ALIASES = {
    "checker_timeout_ms": "checker.timeout_ms",
    "checker_elle_plot": "checker.elle_plot",
    "output_run_id": "output.run_id",
}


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
