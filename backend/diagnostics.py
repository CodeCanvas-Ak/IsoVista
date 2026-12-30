"""Shared error-code and secret-redaction helpers (stdlib only, used by web API and dev.py diag)."""

import json
import os
import re

URL_CREDENTIAL_PARAMETER_RE = re.compile(
    r"([?;&](?:password|pwd|pass|token|access_token|secret)=)([^&#;]*)",
    re.IGNORECASE,
)
URL_USER_INFO_PASSWORD_RE = re.compile(r"(//[^/\s:@]+:)[^@/\s]+@", re.IGNORECASE)
_SECRET_PROP_RE = re.compile(
    r"(?im)^([ \t]*[^#\s=!]*(?:password|passwd|pwd|secret|token)[^=:\n]*[=:]\s*).*$"
)
_JSON_SECRET_RE = re.compile(r'("(?:password|passwd|pwd|token|secret)"\s*:\s*")[^"]*(")', re.IGNORECASE)
JSON_SECRET_KEYS = frozenset({"password", "passwd", "pwd", "token", "secret", "access_token"})
_INLINE_SECRET_RE = re.compile(r"\b(password|passwd|pwd|secret|token|access_token)=([^&\s;\"']+)", re.IGNORECASE)


def sanitize_database_url(database_url):
    sanitized = URL_CREDENTIAL_PARAMETER_RE.sub(r"\1<redacted>", database_url)
    return URL_USER_INFO_PASSWORD_RE.sub(r"\1<redacted>@", sanitized)


def without_database_password(config):
    archived_lines = []
    for line in config.splitlines(keepends=True):
        content = line.rstrip("\r\n")
        line_ending = line[len(content):]
        if content.startswith("db.password="):
            continue
        if content.startswith("db.url="):
            content = "db.url=" + sanitize_database_url(content[len("db.url="):])
        archived_lines.append(content + line_ending)
    return "".join(archived_lines)


def error_code_for(status_code, detail):
    if status_code == 413:
        return "UPLOAD_TOO_LARGE"
    if status_code == 400:
        return "BAD_REQUEST"
    if status_code == 409:
        return "NO_ACTIVE_RUN" if str(detail) == "No active run" else "RUN_CONFLICT"
    if status_code == 404:
        text = str(detail)
        if text == "Run not found":
            return "RUN_NOT_FOUND"
        if text == "Bug not found":
            return "BUG_NOT_FOUND"
        if "DOT" in text or "artifact" in text:
            return "ARTIFACT_NOT_FOUND"
        return "NOT_FOUND"
    if status_code >= 500:
        return "INTERNAL_ERROR"
    return f"HTTP_{status_code}"


def redact_config_text(text):
    """Strip db.password, redact db.url credentials and other secret-bearing properties/URLs."""
    sanitized = without_database_password(text)
    sanitized = _SECRET_PROP_RE.sub(r"\1<redacted>", sanitized)
    return sanitize_database_url(sanitized)


def redact_secret_string(text):
    """Redact credentials inside a plain string value without touching surrounding quotes or JSON syntax."""
    sanitized = sanitize_database_url(str(text))
    return _INLINE_SECRET_RE.sub(r"\1=<redacted>", sanitized)


def redact_log_text(text):
    """Best-effort redaction for unstructured log text (never re-parsed as JSON)."""
    sanitized = _SECRET_PROP_RE.sub(r"\1<redacted>", text)
    return _JSON_SECRET_RE.sub(r"\1<redacted>\2", redact_secret_string(sanitized))


def redact_json_value(value):
    """Redact Python dict/list/string structures so serialization afterwards always yields valid JSON."""
    if isinstance(value, dict):
        out = {}
        for k, v in value.items():
            if isinstance(k, str) and k.lower() in JSON_SECRET_KEYS:
                out[k] = "<redacted>"
            else:
                out[k] = redact_json_value(v)
        return out
    if isinstance(value, list):
        return [redact_json_value(v) for v in value]
    if isinstance(value, str):
        return redact_secret_string(value)
    return value


def redact_json_text(text):
    """Redact a JSON document safely via parse->redact->serialize; fall back to text redaction if malformed."""
    try:
        parsed = json.loads(text)
    except ValueError:
        return redact_config_text(text)
    return json.dumps(redact_json_value(parsed), ensure_ascii=False, indent=2)


def tail_file(path, max_bytes=1024 * 1024):
    try:
        size = os.path.getsize(path)
        with open(path, "rb") as handle:
            if size > max_bytes:
                handle.seek(size - max_bytes)
            return handle.read().decode("utf-8", errors="replace")
    except OSError:
        return None
