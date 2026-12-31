#!/usr/bin/env python3
"""Single developer entry point for layered checks (L0-L3), fast regression runs and diagnostics.

Layers:
  l0   (<5s)   static checks: docs/links/config examples, Java package==path, Python AST, git diff --check
  l1   (<1min) local tests mapped to changed files, streams parallel, Maven serialized on one worker
  l2           pre-merge full gate: non-native+package, CheckJdbcDrivers, native JUnit, Python suites, frontend build+browser
  l3           pre-release real-environment acceptance in runtime image: strict regression, real-chain IT, web smoke
  reg          run regression.RegressionSuite on test-compile + thin classpath (no shade packaging)
  build        quick production shaded jar without compiling tests
  diag         redacted diagnostic zip of environment, config, recent dev logs and last run summary
"""

import argparse
import ast
import concurrent.futures
import contextlib
import datetime
import functools
import io
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tarfile
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]
LOCAL_DIR = ROOT / ".local"
LOG_DIR = LOCAL_DIR / "dev-logs"
DIAG_DIR = LOCAL_DIR / "diagnostics"
SHADED_JAR = "target/DBTest-1.0-SNAPSHOT-shaded.jar"
SYNC_FILES = ("pom.xml", "config.properties")
SYNC_DIRS = ("src", "scripts", "benchmarks", "examples")
PACKAGE_RE = re.compile(r"^\s*package\s+([\w.]+)\s*;", re.MULTILINE)
TEST_METHOD_COUNT_RE = re.compile(r"Ran (\d+) tests?")
TEST_SKIPPED_RE = re.compile(r"\((?:.*?)?skipped=(\d+)\)")
JAVA_PATH_LOCK_NAME = "java-build.lock"
L3_WEB_PORT = 18081
L3_BACKEND_PORT = 18080
REQUIRED_JAVA_MAJOR = 25
ENABLE_NATIVE_ACCESS_ARG = "--enable-native-access=ALL-UNNAMED"
CONTAINER_TOOLCHAIN_PROBE = (
    "echo ===JAVA===; java -version 2>&1; echo rc=$?; "
    "echo ===JAVAC===; javac -version 2>&1; echo rc=$?; "
    "echo ===MVN===; mvn -version 2>&1; echo rc=$?; "
    "echo ===ENV===; printf 'JAVA_HOME=%s\\n' \"$JAVA_HOME\""
)

CONTAINER_SYNC_SCRIPT = r"""
import os, sys, tarfile
root = "/workspace"
seen_java = set()
tar = tarfile.open(fileobj=sys.stdin.buffer, mode="r|*")
written = skipped = 0
for m in tar:
    if not m.isfile():
        continue
    name = m.name.lstrip("./")
    data = tar.extractfile(m).read()
    dest = os.path.join(root, name)
    if name.startswith("src/") and name.endswith(".java"):
        seen_java.add(name)
    if os.path.isfile(dest):
        with open(dest, "rb") as fh:
            if fh.read() == data:
                skipped += 1
                continue
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    with open(dest, "wb") as fh:
        fh.write(data)
    written += 1
for base in ("src/main/java", "src/test/java"):
    base_dir = os.path.join(root, base)
    if not os.path.isdir(base_dir):
        continue
    for dirpath, _, filenames in os.walk(base_dir):
        for fn in filenames:
            if not fn.endswith(".java"):
                continue
            full = os.path.join(dirpath, fn)
            rel = os.path.relpath(full, root).replace(os.sep, "/")
            if rel not in seen_java:
                os.remove(full)
print(f"sync: written={written} unchanged={skipped}", file=sys.stderr)
"""

# ---------- Pure helpers (unit-tested in scripts/test_dev.py) ----------

def should_sync_file(rel_posix):
    """Decide whether a relative POSIX path belongs in the container sync archive."""
    rel = rel_posix.replace("\\", "/").lstrip("/")
    if rel.startswith("/") or ".." in rel.split("/"):
        return False
    if "__pycache__" in rel.split("/") or rel.endswith(".pyc") or "/target/" in rel or rel.startswith("target/"):
        return False
    if rel.startswith("result/") or rel.startswith(".local/") or rel.startswith("frontend/"):
        return False
    return rel in SYNC_FILES or rel.startswith(tuple(d + "/" for d in SYNC_DIRS))


def pack_sync_bytes(root):
    """Pack sync-eligible files from whitelisted source dirs only (never walks node_modules/.git/target)."""
    root = Path(root)
    buffer = io.BytesIO()
    candidates = []
    for rel in SYNC_FILES:
        f = root / rel
        if f.is_file():
            candidates.append(f)
    for d in SYNC_DIRS:
        base = root / d
        if base.is_dir():
            candidates.extend(p for p in base.rglob("*") if p.is_file())
    with tarfile.open(fileobj=buffer, mode="w") as tar:
        for p in sorted(set(candidates)):
            rel = p.relative_to(root).as_posix()
            if should_sync_file(rel):
                tar.add(p, arcname=rel)
    return buffer.getvalue()


def expected_java_package(repo_rel_path):
    """Expected Java package for a repo-root-relative path under src/main/java or src/test/java."""
    norm = str(repo_rel_path).replace("\\", "/")
    for prefix in ("src/main/java/", "src/test/java/"):
        if norm.startswith(prefix):
            rel = norm[len(prefix):]
            return ".".join(rel.split("/")[:-1])
    raise ValueError(f"not a Java source-set path: {repo_rel_path}")


def find_package_mismatches(root):
    """Return [(relative_path, declared_package, expected_package)] where package != directory."""
    root = Path(root)
    mismatches = []
    for source_root in ("src/main/java", "src/test/java"):
        base = root / source_root
        if not base.is_dir():
            continue
        for p in sorted(base.rglob("*.java")):
            text = p.read_text(encoding="utf-8")
            m = PACKAGE_RE.search(text)
            declared = m.group(1) if m else ""
            expected = expected_java_package(p.relative_to(root).as_posix())
            if declared != expected:
                mismatches.append((p.relative_to(root).as_posix(), declared, expected))
    return mismatches


def python_syntax_errors(root):
    root = Path(root)
    errors = []
    for sub in ("backend", "scripts"):
        for p in sorted((root / sub).glob("*.py")):
            try:
                ast.parse(p.read_text(encoding="utf-8"), filename=str(p))
            except (SyntaxError, UnicodeDecodeError) as exc:
                errors.append(f"{p.relative_to(root)}: {exc}")
    return errors


def parse_surefire_xml_text(xml_text):
    """Sum tests/failures/errors/skipped across testsuite(s) in one Surefire XML document."""
    root = ET.fromstring(xml_text)
    suites = [root] if root.tag == "testsuite" else root.findall(".//testsuite")
    totals = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0}
    for suite in suites:
        for key in totals:
            totals[key] += int(suite.attrib.get(key, 0))
    return totals


def surefire_classpath_from_xml_text(xml_text):
    """Extract java.class.path property value from a Surefire XML document, if present."""
    root = ET.fromstring(xml_text)
    for prop in root.iter("property"):
        if prop.attrib.get("name") == "java.class.path":
            return prop.attrib.get("value") or None
    return None


def build_thin_classpath(raw_cp, classes_dir, test_classes_dir, sep):
    """Prepend target classes directories to raw classpath and deduplicate entries preserving order."""
    entries = []
    seen = set()
    for item in [test_classes_dir, classes_dir] + [x for x in raw_cp.split(sep) if x]:
        norm = os.path.normcase(os.path.normpath(item))
        if norm not in seen:
            seen.add(norm)
            entries.append(item)
    return sep.join(entries)


def parse_unittest_summary(text):
    """Extract (tests_ran, skipped) from unittest stderr/stdout summary text."""
    ran = TEST_METHOD_COUNT_RE.findall(text)
    skipped = TEST_SKIPPED_RE.findall(text)
    return (int(ran[-1]) if ran else 0, int(skipped[-1]) if skipped else 0)


ARCHITECTURE_TEST_STEM = "LayeredDependencyArchitectureTest"


def plan_l1(changed_paths, java_tests_present=(), native_test_names=()):
    """Pure mapping from changed files to L1 checks.

    Never returns a silent no-op for main source changes: unmapped main changes or pom/resource changes
    fall back to default non-native `mvn test` (excludes native,slow tags, ~15-20s warm). The two standalone
    Java tools get dedicated source-mode checks, and any other own .java outside src/... (not excluded
    third-party/generated paths) is reported in java_unmapped so L1 fails explicitly instead of passing on L0.
    """
    java_tests = {Path(p).stem for p in java_tests_present}
    native_tests = set(native_test_names)
    java_classes = set()
    java_native = set()
    java_full_nonnative = False
    touches_java_contract = False
    java_jdbc_drivers = False
    java_scan_conflict_h2 = False
    java_unmapped = []
    py_backend = False
    py_docs_tests = False
    py_dev_tests = False
    py_experiments = False
    docs_check = False
    fe_unit = False
    fe_browser = False

    for raw in changed_paths:
        p = raw.replace("\\", "/").lstrip("./")
        if p.startswith(".local/") or not p:
            continue
        if p == "pom.xml" or p.startswith("src/main/resources/"):
            java_full_nonnative = True
            touches_java_contract = True
            continue
        if p.startswith("src/main/java/") and p.endswith(".java"):
            touches_java_contract = True
            stem = Path(p).stem
            matched = {t for t in java_tests if stem.lower() in t.lower()} if java_tests else set()
            nonnative_hits = {t for t in matched if t not in native_tests}
            native_hits = {t for t in matched if t in native_tests}
            java_classes.update(nonnative_hits)
            java_native.update(native_hits)
            if not nonnative_hits or stem in ("Main", "Config"):
                java_full_nonnative = True
            continue
        if p.startswith("src/test/java/") and p.endswith(".java"):
            touches_java_contract = True
            stem = Path(p).stem
            if stem in native_tests:
                java_native.add(stem)
            else:
                java_classes.add(stem)
            continue
        if p == "scripts/standalone/CheckJdbcDrivers.java":
            java_jdbc_drivers = True
            continue
        if p == "scripts/experiments/ScanConflict.java":
            java_scan_conflict_h2 = True
            continue
        if p.endswith(".java"):
            if not is_excluded_java_l1_path(p):
                java_unmapped.append(p)
            continue
        if p.startswith("backend/"):
            py_backend = True
            continue
        if p in ("scripts/check_docs.py", "scripts/test_check_docs.py"):
            py_docs_tests = True
            docs_check = True
            continue
        if p in ("scripts/dev.py", "scripts/test_dev.py"):
            py_dev_tests = True
            continue
        if p.startswith("scripts/experiments/"):
            py_experiments = True
            continue
        if p.endswith(".md"):
            docs_check = True
            continue
        if p.startswith("frontend/") and p != "frontend/README.md":
            fe_unit = True
            if (p.startswith("frontend/src/") or p in (
                    "frontend/vite.config.js", "frontend/playwright.dev.config.js", "frontend/playwright.config.js")):
                fe_browser = True
            continue

    # Directed architecture contract (non-slow, non-native) explicitly joins targeted Java L1 runs.
    # Full non-native L1 runs already execute it via default `mvn test` (excludedGroups=native,slow).
    if (ARCHITECTURE_TEST_STEM in java_tests and touches_java_contract
            and not java_full_nonnative and java_classes):
        java_classes.add(ARCHITECTURE_TEST_STEM)

    return {
        "java_classes": sorted(java_classes),
        "java_native_classes": sorted(java_native),
        "java_full_nonnative": java_full_nonnative,
        "java_jdbc_drivers": java_jdbc_drivers,
        "java_scan_conflict_h2": java_scan_conflict_h2,
        "java_unmapped": sorted(set(java_unmapped)),
        "python_backend": py_backend,
        "python_docs_tests": py_docs_tests,
        "python_dev_tests": py_dev_tests,
        "python_experiments": py_experiments,
        "docs_check": docs_check,
        "frontend_unit": fe_unit,
        "frontend_browser_dev": fe_browser,
    }


JAVA_L1_EXCLUDED_PREFIXES = (
    "third_party/", "target/", "workspaces/", "current/", "result/", "elle_tmp/", "viper_tmp/",
)


def is_excluded_java_l1_path(path):
    """Exclude third-party and generated build/output Java files outside src/main|test/java."""
    if path.startswith(JAVA_L1_EXCLUDED_PREFIXES):
        return True
    parts = path.split("/")
    return "node_modules" in parts or "target" in parts[:-1]


# ---------- Runtime helpers ----------

def run_capture(cmd, cwd=None, env=None, timeout=30):
    return subprocess.run(cmd, cwd=str(cwd) if cwd else None, env=env, capture_output=True,
                          text=True, encoding="utf-8", errors="replace", timeout=timeout)


def git_changed_files(root=ROOT):
    changed = set()
    for args in (("diff", "--name-only", "--no-renames", "HEAD"),
                 ("ls-files", "--others", "--exclude-standard")):
        r = run_capture(["git", *args], cwd=root)
        if r.returncode == 0:
            changed.update(line.strip() for line in r.stdout.splitlines() if line.strip())
    return sorted(p for p in changed if not p.startswith(".local/"))


def discover_java_test_names(root=ROOT):
    tests, native = [], set()
    base = Path(root) / "src/test/java"
    if not base.is_dir():
        return tests, native
    for p in sorted(base.rglob("*.java")):
        stem = p.stem
        tests.append(p.relative_to(base).as_posix())
        text = p.read_text(encoding="utf-8")
        if '@Tag("native")' in re.sub(r"\s+", "", text):
            native.add(stem)
    return tests, native


@contextlib.contextmanager
def exclusive_java_lock(root=ROOT):
    lock_dir = Path(root) / ".local" / "locks"
    lock_dir.mkdir(parents=True, exist_ok=True)
    lock_path = lock_dir / JAVA_PATH_LOCK_NAME
    handle = open(lock_path, "a+b")
    try:
        if os.name == "nt":
            import msvcrt
            handle.seek(0)
            msvcrt.locking(handle.fileno(), msvcrt.LK_LOCK, 1)
        else:
            import fcntl
            fcntl.flock(handle.fileno(), fcntl.LOCK_EX)
        yield
    finally:
        try:
            if os.name == "nt":
                import msvcrt
                handle.seek(0)
                msvcrt.locking(handle.fileno(), msvcrt.LK_UNLCK, 1)
            else:
                import fcntl
                fcntl.flock(handle.fileno(), fcntl.LOCK_UN)
        finally:
            handle.close()


def python_candidates(root=ROOT):
    candidates = []
    env_py = os.environ.get("ISOVISTA_PYTHON")
    if env_py:
        candidates.append(env_py)
    venv_py = Path(root) / ".venv" / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
    if venv_py.is_file():
        candidates.append(str(venv_py))
    candidates.append(sys.executable)
    for name in ("python3", "python"):
        found = shutil.which(name)
        if found:
            candidates.append(found)
    seen = set()
    unique = []
    for c in candidates:
        key = os.path.normcase(os.path.abspath(c))
        if key not in seen:
            seen.add(key)
            unique.append(c)
    return unique


DIST_TO_IMPORT_NAME = {"python-multipart": "multipart"}


def backend_python_modules(root=ROOT):
    """Import names derived from backend/requirements.txt (single source) plus graph_view's pyparsing import."""
    req_file = Path(root) / "backend" / "requirements.txt"
    names = {"pyparsing"}
    if req_file.is_file():
        for line in req_file.read_text(encoding="utf-8").splitlines():
            spec = line.split("#", 1)[0].strip()
            if not spec:
                continue
            dist = re.split(r"[~=<>\[!\s;]", spec, maxsplit=1)[0].strip().lower()
            if dist:
                names.add(DIST_TO_IMPORT_NAME.get(dist, dist.replace("-", "_")))
    else:
        names.update(("fastapi", "pydot", "pandas", "uvicorn", "multipart"))
    return tuple(sorted(names))


@functools.lru_cache(maxsize=32)
def _find_python_cached(modules, root_str, env_py):
    probe = "import importlib,sys\nfor m in sys.argv[1:]: importlib.import_module(m)\n"
    root = Path(root_str)
    for candidate in python_candidates(root):
        try:
            r = run_capture([candidate, "-B", "-c", probe, *modules], cwd=root, timeout=20)
            if r.returncode == 0:
                return candidate
        except (OSError, subprocess.TimeoutExpired):
            continue
    return None


def find_python_with_modules(modules, root=ROOT):
    return _find_python_cached(tuple(sorted(set(modules))), str(root), os.environ.get("ISOVISTA_PYTHON", ""))


def _major_from_groups(match):
    first = int(match.group(1))
    return int(match.group(2)) if first == 1 and match.group(2) else first


def java_version_major(text):
    """Parse major version from `java -version` or `mvn -version` Java version line text."""
    m = re.search(r'version "(\d+)(?:\.(\d+))?', text or "") or \
        re.search(r'Java version:\s*(\d+)(?:\.(\d+))?', text or "")
    return _major_from_groups(m) if m else None


def javac_version_major(text):
    m = re.search(r'javac\s+(\d+)(?:\.(\d+))?', text or "")
    return _major_from_groups(m) if m else None


def container_toolchain_errors(probe_output, expected_major=REQUIRED_JAVA_MAJOR):
    """Validate labeled java/javac/mvn/JAVA_HOME probe output for the required Temurin toolchain."""
    sections = {}
    current = None
    for line in (probe_output or "").splitlines():
        if line.startswith("===") and line.endswith("===") and len(line) > 6:
            current = line[3:-3]
            sections[current] = []
        elif current is not None:
            sections[current].append(line)

    errors = []
    for name in ("JAVA", "JAVAC", "MVN", "ENV"):
        if name not in sections:
            errors.append(f"missing {name} probe section")

    def body(name):
        lines = sections.get(name, [])
        if lines and lines[-1].startswith("rc="):
            if lines[-1] != "rc=0":
                errors.append(f"{name.lower()} command exited {lines[-1][3:]}")
            return "\n".join(lines[:-1])
        return "\n".join(lines)

    java_out = body("JAVA")
    if java_version_major(java_out) != expected_major:
        errors.append(f"java major must be {expected_major}, got {java_version_major(java_out)}")
    if "Temurin" not in java_out:
        errors.append("java runtime is not Eclipse Temurin")

    javac_out = body("JAVAC")
    if javac_version_major(javac_out) != expected_major:
        errors.append(f"javac major must be {expected_major}, got {javac_version_major(javac_out)}")

    mvn_out = body("MVN")
    if "Apache Maven" not in mvn_out or java_version_major(mvn_out) != expected_major:
        errors.append(f"Maven must run on Java {expected_major}, got Java {java_version_major(mvn_out)}")

    env_out = body("ENV")
    m_home = re.search(r"JAVA_HOME=(\S+)", env_out)
    if not m_home:
        errors.append("JAVA_HOME is unset")
    return errors


def java_major_version(java_bin="java"):
    try:
        r = run_capture([java_bin, "-version"], timeout=10)
    except (OSError, subprocess.TimeoutExpired):
        return None
    return java_version_major((r.stderr or "") + (r.stdout or ""))


def native_test_java_tool_options(backend):
    """JAVA_TOOL_OPTIONS for native Maven runs: keep library path and enforce deny on unconfigured JVMs."""
    if backend == "container":
        base = "-Djava.library.path=/lib/x86_64-linux-gnu -Dfile.encoding=UTF-8"
    else:
        base = os.environ.get("JAVA_TOOL_OPTIONS") or "-Dfile.encoding=UTF-8"
    if "--illegal-native-access=deny" not in base:
        base = (base + " --illegal-native-access=deny").strip()
    return base


def docker_container_state(name):
    r = run_capture(["docker", "inspect", "-f", "{{.State.Running}}", name], timeout=20)
    if r.returncode != 0:
        return None
    return r.stdout.strip() == "true"


def default_playwright_env(root=ROOT):
    env = os.environ.copy()
    browsers = Path(root) / ".local" / "isovista-playwright"
    if not env.get("PLAYWRIGHT_BROWSERS_PATH") and browsers.is_dir():
        env["PLAYWRIGHT_BROWSERS_PATH"] = str(browsers)
    return env


class JavaBackendRunner:
    """Runs Maven / Java in either a persistent Linux container or native Linux host."""

    def __init__(self, backend="auto", container="isovista-dev-runner", image=None, root=ROOT):
        self.root = Path(root)
        self.container = container
        self.image = image
        self.backend = self._resolve_backend(backend)
        self.workdir = "/workspace" if self.backend == "container" else str(self.root)

    def _resolve_backend(self, requested):
        if requested in ("container", "native"):
            return requested
        if os.name != "nt" and sys.platform.startswith("linux"):
            major = java_major_version()
            if major == REQUIRED_JAVA_MAJOR and shutil.which("mvn"):
                return "native"
        return "container"

    def _pick_image(self):
        image = self.image or "isovista-test-env:local"
        # Docker 29 removed the -q shorthand on `docker image inspect`; --format works on all versions.
        r = run_capture(["docker", "image", "inspect", "--format", "{{.Id}}", image], timeout=20)
        if r.returncode == 0:
            return image
        raise RuntimeError(
            f"Image {image} not found locally. "
            "Build the test-env image (scripts/standalone/test-env.Dockerfile) or pass --image.")

    def ensure_ready(self):
        if self.backend == "native":
            major = java_major_version()
            if major != REQUIRED_JAVA_MAJOR:
                raise RuntimeError(
                    f"Native Java backend requires JDK {REQUIRED_JAVA_MAJOR}, found java major {major}. "
                    "Use --backend container with a Java 25 test-env image.")
            return
        state = docker_container_state(self.container)
        if state is None:
            image = self._pick_image()
            r = run_capture([
                "docker", "run", "-d", "--name", self.container, "-w", "/workspace",
                "-e", "JAVA_TOOL_OPTIONS=-Djava.library.path=/lib/x86_64-linux-gnu -Dfile.encoding=UTF-8",
                "-v", "isovista-m2:/root/.m2", image, "tail", "-f", "/dev/null",
            ], timeout=60)
            if r.returncode != 0:
                raise RuntimeError(f"Failed to start dev container {self.container}: {r.stderr.strip()}")
        elif not state:
            r = run_capture(["docker", "start", self.container], timeout=60)
            if r.returncode != 0:
                raise RuntimeError(f"Failed to start container {self.container}: {r.stderr.strip()}")
        check = run_capture([
            "docker", "exec", "-w", self.workdir, self.container, "bash", "-c", CONTAINER_TOOLCHAIN_PROBE,
        ], timeout=60)
        issues = container_toolchain_errors(check.stdout if check.returncode == 0 else "")
        if check.returncode != 0 or issues:
            detail = "; ".join(issues) if issues else (check.stderr or check.stdout or "probe failed").strip()[:300]
            raise RuntimeError(
                f"Container {self.container} does not provide the required Temurin JDK 25 + Maven toolchain "
                f"({detail}). Rebuild test-env (docker build -t isovista:local . && "
                "docker build -f scripts/standalone/test-env.Dockerfile -t isovista-test-env:local .) and "
                "recreate the container, or pass a Java 25 test-env container via --container.")
        init = ("mkdir -p /workspace; "
                "if [ -d /app/third_party ] && [ ! -e /workspace/third_party ]; then "
                "ln -s /app/third_party /workspace/third_party; fi")
        run_capture(["docker", "exec", self.container, "bash", "-c", init], timeout=30)
        self.sync()

    def sync(self):
        if self.backend != "container":
            return
        payload = pack_sync_bytes(self.root)
        r = subprocess.run(
            ["docker", "exec", "-i", self.container, "python3", "-c", CONTAINER_SYNC_SCRIPT],
            input=payload, capture_output=True, timeout=120)
        if r.returncode != 0:
            raise RuntimeError(f"Container sync failed: {r.stderr.decode('utf-8', 'replace')}")
        sys.stderr.write(r.stderr.decode("utf-8", "replace"))

    def run(self, cmd, log=None, extra_env=None, timeout=1800):
        if self.backend == "native":
            env = os.environ.copy()
            if extra_env:
                env.update(extra_env)
            full_cmd, cwd = cmd, str(self.root)
        else:
            full_cmd = ["docker", "exec", "-w", self.workdir]
            for k, v in (extra_env or {}).items():
                full_cmd.extend(["-e", f"{k}={v}"])
            full_cmd.extend([self.container, *cmd])
            cwd = None
        if log is None:
            return subprocess.run(full_cmd, cwd=cwd, timeout=timeout).returncode
        own_handle = not hasattr(log, "write")
        fh = open(log, "a", encoding="utf-8") if own_handle else log
        try:
            fh.write(f"\n$ {' '.join(cmd)}\n")
            fh.flush()
            proc = subprocess.run(full_cmd, cwd=cwd, stdout=fh, stderr=subprocess.STDOUT,
                                  text=True, timeout=timeout)
        finally:
            if own_handle:
                fh.close()
        return proc.returncode

    def _host_git_commit(self):
        if not hasattr(self, "_host_git_sha"):
            self._host_git_sha = None
            try:
                r = subprocess.run(["git", "-C", str(self.root), "rev-parse", "HEAD"],
                                   capture_output=True, text=True, timeout=15)
                value = (r.stdout or "").strip()
                if r.returncode == 0 and len(value) == 40:
                    int(value, 16)
                    self._host_git_sha = value
            except (OSError, ValueError, subprocess.SubprocessError):
                self._host_git_sha = None
        return self._host_git_sha

    def mvn(self, args, log=None, timeout=1800, extra_env=None):
        sha = self._host_git_commit()
        prefix = ["-Disovista.commit=" + sha] if sha else []
        return self.run(["mvn", "-B", *prefix, *args], log=log, timeout=timeout, extra_env=extra_env)

    def surefire_totals(self, report_subdir):
        if self.backend == "native":
            folder = Path(self.root) / report_subdir
            if not folder.is_dir():
                return None
            totals = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0}
            files = list(folder.glob("TEST-*.xml"))
            if not files:
                return None
            for f in files:
                part = parse_surefire_xml_text(f.read_text(encoding="utf-8"))
                for k in totals:
                    totals[k] += part[k]
            return totals
        py = (
            "import glob,json,sys,xml.etree.ElementTree as E;"
            "t=dict(tests=0,failures=0,errors=0,skipped=0);"
            "fs=glob.glob(sys.argv[1]);"
            "[(t.__setitem__(k,t[k]+int(s.attrib.get(k,0)))) for f in fs for s in E.parse(f).getroot().iter('testsuite') for k in t];"
            "print(json.dumps(dict(t,files=len(fs))))"
        )
        r = run_capture(["docker", "exec", self.container, "python3", "-c", py,
                         f"{self.workdir}/{report_subdir}/TEST-*.xml"], timeout=30)
        if r.returncode != 0:
            return None
        data = json.loads(r.stdout.strip().splitlines()[-1])
        return None if data.get("files", 0) == 0 else data

    def clean_reports(self, report_subdir):
        folder = f"{self.workdir}/{report_subdir}"
        if self.backend == "native":
            p = Path(self.root) / report_subdir
            if p.exists():
                for f in p.glob("TEST-*.xml"):
                    f.unlink()
        else:
            self.run(["bash", "-c", f"mkdir -p '{folder}' && rm -f '{folder}'/TEST-*.xml"], timeout=30)

    def read_workspace_text(self, rel):
        if self.backend == "native":
            p = Path(self.root) / rel
            return p.read_text(encoding="utf-8") if p.is_file() else None
        r = run_capture(["docker", "exec", self.container, "cat", f"{self.workdir}/{rel}"], timeout=30)
        return r.stdout if r.returncode == 0 else None

    def resolve_test_classpath(self, log=None):
        raw_cp = None
        report_dirs = ("target/surefire-reports",)
        if self.backend == "native":
            for rd in report_dirs:
                folder = Path(self.root) / rd
                if not folder.is_dir():
                    continue
                for f in sorted(folder.glob("TEST-*.xml")):
                    found = surefire_classpath_from_xml_text(f.read_text(encoding="utf-8"))
                    if found:
                        raw_cp = found
                        break
                if raw_cp:
                    break
        else:
            py_lookup = (
                "import glob,sys,xml.etree.ElementTree as E\n"
                "for pat in sys.argv[1:]:\n"
                "    for f in sorted(glob.glob(pat)):\n"
                "        for p in E.parse(f).iter('property'):\n"
                "            if p.attrib.get('name')=='java.class.path':\n"
                "                print(p.attrib['value']); sys.exit(0)\n"
            )
            r = run_capture([
                "docker", "exec", self.container, "python3", "-c", py_lookup,
                *[f"{self.workdir}/{rd}/TEST-*.xml" for rd in report_dirs],
            ], timeout=30)
            if r.returncode == 0 and r.stdout.strip():
                raw_cp = r.stdout.strip()
        if not raw_cp:
            rc = self.mvn(["dependency:build-classpath", "-Dmdep.outputFile=target/dev-classpath.txt",
                           "-Dmdep.includeScope=test"], log=log)
            if rc != 0:
                raise RuntimeError("test-compile succeeded but dependency:build-classpath failed")
            raw_cp = (self.read_workspace_text("target/dev-classpath.txt") or "").strip()
        sep = os.pathsep if self.backend == "native" else ":"
        if self.backend == "native":
            classes = str(Path(self.root) / "target/classes")
            test_classes = str(Path(self.root) / "target/test-classes")
        else:
            classes = f"{self.workdir}/target/classes"
            test_classes = f"{self.workdir}/target/test-classes"
        return build_thin_classpath(raw_cp, classes, test_classes, sep)


# ---------- Step logging & parallel stream execution ----------

def run_stream(name, actions, log_file, use_java_lock=False):
    started = time.perf_counter()
    log_file = Path(log_file)
    log_file.parent.mkdir(parents=True, exist_ok=True)
    details = []
    failed = False
    with open(log_file, "w", encoding="utf-8") as log:
        log.write(f"# Stream {name} started {datetime.datetime.now().isoformat()}\n")

        def run_actions():
            nonlocal failed
            for label, fn in actions:
                t0 = time.perf_counter()
                rc, detail = fn(log)
                wall = time.perf_counter() - t0
                info = {"label": label, "rc": rc, "wall_s": round(wall, 3)}
                if detail:
                    info.update(detail)
                details.append(info)
                log.write(f"\n[{'PASS' if rc == 0 else 'FAIL'}] {label} ({wall:.3f}s) {detail or ''}\n")
                log.flush()
                print(f"  [{'ok' if rc == 0 else 'FAIL'}] {name}/{label}: {wall:.2f}s"
                      + (f" {detail}" if detail else ""), flush=True)
                if rc != 0:
                    failed = True
                    break

        if use_java_lock:
            with exclusive_java_lock(ROOT):
                run_actions()
        else:
            run_actions()

    wall = time.perf_counter() - started
    return {"stream": name, "ok": not failed, "wall_s": round(wall, 3), "log": str(log_file), "steps": details}


def run_streams_parallel(streams):
    with concurrent.futures.ThreadPoolExecutor(max_workers=max(1, len(streams))) as pool:
        futures = [pool.submit(run_stream, name, actions, log, lock)
                   for name, actions, log, lock in streams]
        return [f.result() for f in futures]


def summarize_streams(results):
    LOG_DIR.mkdir(parents=True, exist_ok=True)
    payload = {
        "finished_at": datetime.datetime.now().isoformat(),
        "ok": all(r["ok"] for r in results),
        "streams": results,
    }
    (LOG_DIR / "last-run.json").write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
    print("\nSummary:")
    for r in results:
        print(f"  {'PASS' if r['ok'] else 'FAIL'}  {r['stream']:<12} {r['wall_s']:>7.2f}s  ({r['log']})")
    for r in results:
        if not r["ok"]:
            lines = Path(r["log"]).read_text(encoding="utf-8", errors="replace").splitlines()
            print(f"\n--- Last 30 log lines from {r['log']} ---")
            for line in lines[-30:]:
                print(line)
    return 0 if payload["ok"] else 1


# ---------- L0 ----------

def run_docs_inprocess(log, extra_args=None):
    sys.path.insert(0, str(ROOT / "scripts"))
    old_argv = sys.argv[:]
    old_cwd = Path.cwd()
    try:
        import check_docs
        sys.argv = ["scripts/check_docs.py", *(extra_args or [])]
        os.chdir(str(ROOT))
        with contextlib.redirect_stdout(log), contextlib.redirect_stderr(log):
            failed = check_docs.main()
        return (1 if failed else 0), None
    finally:
        os.chdir(str(old_cwd))
        sys.argv = old_argv
        if sys.path and sys.path[0] == str(ROOT / "scripts"):
            sys.path.pop(0)


def run_l0():
    started = time.perf_counter()
    print("Running L0 static checks (target <5s)...", flush=True)

    def step_docs(log):
        t0 = time.perf_counter()
        rc, _ = run_docs_inprocess(log)
        return rc, {"wall_s": round(time.perf_counter() - t0, 3)}

    def step_pkg(log):
        bad = find_package_mismatches(ROOT)
        if bad:
            for rel, declared, expected in bad:
                log.write(f"{rel}: package '{declared}' != directory package '{expected}'\n")
        return (1 if bad else 0), {"mismatches": len(bad)}

    def step_pyast(log):
        errs = python_syntax_errors(ROOT)
        for e in errs:
            log.write(e + "\n")
        return (1 if errs else 0), {"errors": len(errs)}

    def step_git_diff(log):
        r = run_capture(["git", "diff", "--check", "HEAD"], cwd=ROOT)
        log.write(r.stdout + r.stderr)
        return r.returncode, None

    LOG_DIR.mkdir(parents=True, exist_ok=True)
    log_path = LOG_DIR / "l0.log"
    with open(log_path, "w", encoding="utf-8") as log:
        results = []
        for name, fn in (("docs-links-config", step_docs),
                         ("java-package-path", step_pkg),
                         ("python-ast", step_pyast),
                         ("git-diff-check", step_git_diff)):
            t0 = time.perf_counter()
            rc, detail = fn(log)
            dt = time.perf_counter() - t0
            results.append({"check": name, "ok": rc == 0, "wall_s": round(dt, 3), "detail": detail})
            print(f"  [{'ok' if rc == 0 else 'FAIL'}] {name}: {dt:.3f}s", flush=True)
    wall = time.perf_counter() - started
    ok = all(r["ok"] for r in results) and wall < 5.0
    (LOG_DIR / "l0-last.json").write_text(json.dumps({"ok": ok, "wall_s": round(wall, 3), "checks": results}, indent=2),
                                         encoding="utf-8")
    print(f"L0 {'PASS' if ok else 'FAIL'}: total {wall:.3f}s (budget <5s)")
    return 0 if ok else 1


# ---------- L1 ----------

def _maven_targeted_step(jbr, classes, native_profile, report_subdir="target/surefire-reports"):
    def _step(log):
        jbr.clean_reports(report_subdir)
        args = []
        if native_profile:
            args.append("-Pnative-tests")
        args.extend(["test", f"-Dtest={','.join(classes)}"])
        extra_env = {"JAVA_TOOL_OPTIONS": native_test_java_tool_options(jbr.backend)} if native_profile else None
        rc = jbr.mvn(args, log=log, extra_env=extra_env)
        totals = jbr.surefire_totals(report_subdir)
        if rc == 0 and (totals is None or totals["tests"] == 0 or totals["failures"] or totals["errors"]):
            log.write(f"\nTargeted test contract violated (0 tests or failures/errors): {totals}\n")
            rc = 1
        return rc, {"totals": totals}
    return _step


def _maven_full_nonnative_step(jbr, report_subdir="target/surefire-reports"):
    def _step(log):
        jbr.clean_reports(report_subdir)
        rc = jbr.mvn(["test"], log=log)
        totals = jbr.surefire_totals(report_subdir)
        if rc == 0 and (totals is None or totals["tests"] == 0 or totals["failures"] or totals["errors"]):
            rc = 1
        return rc, {"totals": totals}
    return _step


def run_l1(args):
    jbr = JavaBackendRunner(args.backend, args.container, args.image)
    if args.files:
        changed = [x.strip() for x in args.files.split(",") if x.strip()]
    else:
        changed = git_changed_files(ROOT)
    java_paths, native_names = discover_java_test_names(ROOT)
    java_stems = [Path(p).stem for p in java_paths]
    plan = plan_l1(changed, java_stems, native_names)
    if args.tests and not args.files:
        for k in ("python_backend", "python_docs_tests", "python_dev_tests",
                  "python_experiments", "docs_check", "frontend_unit", "frontend_browser_dev"):
            plan[k] = False
    if plan["java_full_nonnative"]:
        plan["java_classes"] = []
    if args.tests:
        explicit = [x.strip() for x in args.tests.split(",") if x.strip()]
        plan["java_full_nonnative"] = False
        plan["java_classes"] = [c for c in explicit if c not in native_names]
        plan["java_native_classes"] = [c for c in explicit if c in native_names]
        plan["java_jdbc_drivers"] = False
        plan["java_scan_conflict_h2"] = False
        plan["java_unmapped"] = []

    if args.tests and not args.files:
        print(f"L1 Java tests override (only these classes): {', '.join(args.tests.split(','))}", flush=True)
    else:
        print(f"L1 changed files ({len(changed)}): " + (", ".join(changed[:10]) + (" ..." if len(changed) > 10 else "") if changed else "(clean tree -> runs L0 only)"), flush=True)
    if not changed and not args.tests:
        return run_l0()

    stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
    java_actions = []
    py_actions = []
    fe_actions = []
    need_java = bool(plan["java_classes"] or plan["java_native_classes"] or plan["java_full_nonnative"]
                     or plan["java_jdbc_drivers"] or plan["java_scan_conflict_h2"] or plan["java_unmapped"])
    if need_java:
        def prep(log):
            jbr.ensure_ready()
            return 0, {"backend": jbr.backend, "note": "compiled by mvn test in same session below"}
        if plan["java_unmapped"]:
            def unmapped_java_step(log):
                lines = [
                    "L1 mapping error: own Java source paths have no L1 Java acceptance mapping:",
                    *(f"  {p}" for p in plan["java_unmapped"]),
                    "Refusing to run L0 fallback or partial Java tests and report Java acceptance as passed.",
                    "Add an explicit mapping in scripts/dev.py plan_l1() for these paths.",
                ]
                log.write("\n".join(lines) + "\n")
                return 1, {"unmapped_java": plan["java_unmapped"]}
            java_actions.append(("unmapped own Java sources require an explicit L1 mapping", unmapped_java_step))
        java_actions.append(("java backend ready + incremental source sync", prep))
        if plan["java_full_nonnative"]:
            java_actions.append(("mvn default non-native tests", _maven_full_nonnative_step(jbr)))
        if plan["java_classes"]:
            java_actions.append((
                f"mvn targeted non-native ({len(plan['java_classes'])})",
                _maven_targeted_step(jbr, plan["java_classes"], False),
            ))
        if plan["java_native_classes"]:
            java_actions.append((
                f"mvn targeted native ({len(plan['java_native_classes'])})",
                _maven_targeted_step(jbr, plan["java_native_classes"], True),
            ))
        if plan["java_jdbc_drivers"] or plan["java_scan_conflict_h2"]:
            def package_shaded_step(log):
                rc = jbr.mvn(["-Dmaven.test.skip=true", "package"], log=log)
                return rc, None
            java_actions.append(("mvn package shaded JAR for Java tools", package_shaded_step))
        if plan["java_jdbc_drivers"]:
            def jdbc_drivers_step(log):
                rc = jbr.run(["java", "-cp", SHADED_JAR, "scripts/standalone/CheckJdbcDrivers.java"], log=log)
                return rc, None
            java_actions.append(("CheckJdbcDrivers on shaded JAR", jdbc_drivers_step))
        if plan["java_scan_conflict_h2"]:
            def scan_conflict_h2_step(log):
                log.flush()
                before_bytes = os.path.getsize(log.name)
                rc = jbr.run(["java", "-cp", SHADED_JAR, "scripts/experiments/ScanConflict.java", "h2"],
                             log=log, timeout=120)
                log.flush()
                rows = []
                try:
                    with open(log.name, "rb") as rf:
                        rf.seek(before_bytes)
                        text = rf.read().decode("utf-8", errors="replace")
                    for line in text.splitlines():
                        line = line.strip()
                        if line.startswith("{"):
                            rows.append(json.loads(line))
                except (OSError, ValueError):
                    rows = []
                ok = (rc == 0 and len(rows) == 2
                      and [r.get("jdbc_isolation") for r in rows] == [2, 4]
                      and all("h2" in str(r.get("database", "")).lower()
                              and r.get("final_absent") is True and r.get("stale_delete_rows") == 0
                              for r in rows))
                return (0 if ok else 1), {"rows": len(rows), "java_rc": rc}
            java_actions.append(("ScanConflict H2 controls (source mode on shaded JAR)", scan_conflict_h2_step))

    # Order fast checks first so short-circuiting on failure reports feedback quickly.
    if plan["python_dev_tests"]:
        def py_dev_test_step(log):
            proc = subprocess.run([sys.executable, "-B", "-m", "unittest", "discover", "-s", "scripts", "-p", "test_dev.py"],
                                  cwd=str(ROOT), stdout=log, stderr=subprocess.STDOUT)
            return proc.returncode, None
        py_actions.append(("test_dev.py", py_dev_test_step))
    if plan["python_docs_tests"]:
        def py_docs_test_step(log):
            proc = subprocess.run([sys.executable, "-B", "-m", "unittest", "discover", "-s", "scripts", "-p", "test_check_docs.py"],
                                  cwd=str(ROOT), stdout=log, stderr=subprocess.STDOUT)
            return proc.returncode, None
        py_actions.append(("test_check_docs.py", py_docs_test_step))
    if plan["docs_check"]:
        py_actions.append(("docs check", lambda log: run_docs_inprocess(log)))
    if plan["python_backend"]:
        def py_backend_step(log):
            backend_py = find_python_with_modules(backend_python_modules(ROOT), ROOT)
            if not backend_py:
                log.write("Missing Python interpreter providing backend/requirements.txt modules\n")
                return 1, {"missing_modules": list(backend_python_modules(ROOT))}
            proc = subprocess.run([backend_py, "-B", "-W", "ignore", "-m", "unittest", "discover", "-s", "backend"],
                                  cwd=str(ROOT), stdout=log, stderr=subprocess.STDOUT)
            return proc.returncode, None
        py_actions.append(("backend unittest discovery", py_backend_step))
    if plan["python_experiments"]:
        def py_exp_step(log):
            exp_py = find_python_with_modules(["yaml", "matplotlib"], ROOT)
            if not exp_py:
                log.write("Missing Python interpreter providing PyYAML/matplotlib\n")
                return 1, {"missing_modules": ["yaml", "matplotlib"]}
            proc = subprocess.run([exp_py, "-B", "-m", "unittest", "discover", "-s", "scripts/experiments"],
                                  cwd=str(ROOT), stdout=log, stderr=subprocess.STDOUT)
            return proc.returncode, None
        py_actions.append(("experiments unittest discovery", py_exp_step))

    npm = "npm.cmd" if os.name == "nt" else "npm"
    if plan["frontend_unit"]:
        def fe_unit_step(log):
            proc = subprocess.run([npm, "run", "test:unit"], cwd=str(ROOT / "frontend"), stdout=log, stderr=subprocess.STDOUT)
            return proc.returncode, None
        fe_actions.append(("frontend unit tests", fe_unit_step))
    if plan["frontend_browser_dev"] and not args.no_browser:
        def fe_dev_browser_step(log):
            proc = subprocess.run([npm, "run", "test:browser:dev"], cwd=str(ROOT / "frontend"),
                                  env=default_playwright_env(ROOT), stdout=log, stderr=subprocess.STDOUT)
            return proc.returncode, None
        fe_actions.append(("frontend browser dev (vite, no build)", fe_dev_browser_step))

    streams = []
    if java_actions:
        streams.append(("java", java_actions, LOG_DIR / f"l1-java-{stamp}.log", True))
    if py_actions:
        streams.append(("python", py_actions, LOG_DIR / f"l1-py-{stamp}.log", False))
    if fe_actions:
        streams.append(("frontend", fe_actions, LOG_DIR / f"l1-fe-{stamp}.log", False))
    if not streams:
        print("No L1 checks matched these changed paths; falling back to L0 static gate.")
        return run_l0()
    results = run_streams_parallel(streams)
    rc = summarize_streams(results)
    total_wall = max(r["wall_s"] for r in results)
    print(f"L1 parallel critical path: {total_wall:.2f}s (budget <60s)")
    return rc


# ---------- L2 ----------

def run_l2(args):
    jbr = JavaBackendRunner(args.backend, args.container, args.image)
    print("Running L2 pre-merge full gate (3 parallel streams, Maven serial within Java stream)...", flush=True)
    stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")

    def j_prep(log):
        jbr.ensure_ready()
        return 0, None

    def j_package(log):
        sub = "target/surefire-reports"
        jbr.clean_reports(sub)
        rc = jbr.mvn(["-Pslow-tests", "package"], log=log)
        totals = jbr.surefire_totals(sub)
        if rc == 0 and (totals is None or totals["tests"] == 0 or totals["failures"] or totals["errors"]):
            rc = 1
        return rc, {"totals": totals}

    def j_jdbc(log):
        return jbr.run(["java", "-cp", SHADED_JAR, "scripts/standalone/CheckJdbcDrivers.java"], log=log), None

    def j_native(log):
        sub = "target/surefire-reports"
        jbr.clean_reports(sub)
        rc = jbr.mvn(["-Pnative-tests", "test"], log=log,
                     extra_env={"JAVA_TOOL_OPTIONS": native_test_java_tool_options(jbr.backend)})
        totals = jbr.surefire_totals(sub)
        if rc == 0 and (totals is None or totals["tests"] == 0 or totals["failures"] or totals["errors"]
                        or totals.get("skipped", 0)):
            log.write(f"\nNative gate requires tests > 0 and zero failures/errors/skips: {totals}\n")
            rc = 1
        return rc, {"totals": totals}

    java_actions = [
        ("container/workspace sync check" if jbr.backend == "container" else "native backend ready", j_prep),
        ("mvn -Pslow-tests package", j_package),
        ("CheckJdbcDrivers on shaded JAR", j_jdbc),
        ("mvn -Pnative-tests test", j_native),
    ]

    def make_py_unittest(label, args, cwd=ROOT, modules=None):
        def _step(log):
            py = sys.executable if modules is None else find_python_with_modules(modules, ROOT)
            if not py:
                log.write(f"Missing Python interpreter providing {list(modules)} for {label}\n")
                return 1, {"missing_modules": list(modules)}
            log.flush()
            before = log.tell()
            proc = subprocess.run([py, *args], cwd=str(cwd), stdout=log, stderr=subprocess.STDOUT)
            log.flush()
            try:
                with open(log.name, "rb") as rf:
                    rf.seek(before)
                    out = rf.read().decode("utf-8", errors="replace")
            except OSError:
                out = ""
            ran, skipped = parse_unittest_summary(out)
            rc = proc.returncode
            if rc == 0 and ran == 0:
                rc = 1
            return rc, {"tests_ran": ran, "skipped": skipped}
        return label, _step

    py_actions = [
        make_py_unittest("scripts test_dev", ["-B", "-m", "unittest", "discover", "-s", "scripts", "-p", "test_dev.py"]),
        make_py_unittest("scripts test_check_docs", ["-B", "-m", "unittest", "discover", "-s", "scripts", "-p", "test_check_docs.py"]),
        ("docs & links & examples check", lambda log: run_docs_inprocess(log)),
        make_py_unittest("backend unittest", ["-B", "-W", "ignore", "-m", "unittest", "discover", "-s", "backend"],
                         modules=backend_python_modules(ROOT)),
        make_py_unittest("experiments unittest", ["-B", "-m", "unittest", "discover", "-s", "scripts/experiments"],
                         modules=["yaml", "matplotlib"]),
    ]

    npm = "npm.cmd" if os.name == "nt" else "npm"

    def ensure_node_modules(log):
        fe = ROOT / "frontend"
        nm_marker = fe / "node_modules/.package-lock.json"
        lock = fe / "package-lock.json"
        if not nm_marker.exists() or (lock.exists() and lock.stat().st_mtime > nm_marker.stat().st_mtime):
            rc = subprocess.run([npm, "ci", "--no-audit", "--no-fund"], cwd=str(fe), stdout=log, stderr=subprocess.STDOUT).returncode
            return rc, {"npm_ci": True}
        return 0, {"npm_ci": False, "reused": True}

    def fe_unit(log):
        return subprocess.run([npm, "run", "test:unit"], cwd=str(ROOT / "frontend"), stdout=log, stderr=subprocess.STDOUT).returncode, None

    def fe_build(log):
        return subprocess.run([npm, "run", "build"], cwd=str(ROOT / "frontend"), stdout=log, stderr=subprocess.STDOUT).returncode, None

    def fe_browser(log):
        rc = subprocess.run([npm, "run", "test:browser"], cwd=str(ROOT / "frontend"),
                            env=default_playwright_env(ROOT), stdout=log, stderr=subprocess.STDOUT).returncode
        return rc, None

    fe_actions = [
        ("reuse or npm ci frontend deps", ensure_node_modules),
        ("frontend unit tests", fe_unit),
        ("vite production build", fe_build),
        ("playwright against production build", fe_browser),
    ]

    results = run_streams_parallel([
        ("java", java_actions, LOG_DIR / f"l2-java-{stamp}.log", True),
        ("python", py_actions, LOG_DIR / f"l2-py-{stamp}.log", False),
        ("frontend", fe_actions, LOG_DIR / f"l2-fe-{stamp}.log", False),
    ])
    return summarize_streams(results)


# ---------- L3 (real runtime image, mirrors docker-image.yml) ----------

def run_l3(args):
    LOG_DIR.mkdir(parents=True, exist_ok=True)
    stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
    log_path = LOG_DIR / f"l3-{stamp}.log"
    started = time.perf_counter()

    def sh(cmd, log, env=None, cwd=None):
        log.write(f"\n$ {' '.join(str(c) for c in cmd)}\n")
        log.flush()
        return subprocess.run([str(c) for c in cmd], cwd=str(cwd) if cwd else str(ROOT), env=env,
                              stdout=log, stderr=subprocess.STDOUT).returncode

    with open(log_path, "w", encoding="utf-8") as log:
        image = args.image
        if not image:
            image = f"isovista:l3-{stamp}"
            head = run_capture(["git", "rev-parse", "HEAD"], cwd=ROOT).stdout.strip() or "local"
            # Official archive.ubuntu.com throttles large index downloads locally (apt-get update times out);
            # pip official source is reachable. Default local builds to USTC apt mirror via Dockerfile ARG
            # (Dockerfile itself stays on official defaults; set ISOVISTA_APT_MIRROR="" to build with official apt).
            apt_mirror = os.environ.get("ISOVISTA_APT_MIRROR", "mirrors.ustc.edu.cn").strip()
            build_cmd = ["docker", "build", "--build-arg", f"ISOVISTA_COMMIT={head}"]
            if apt_mirror:
                build_cmd += ["--build-arg", f"APT_MIRROR={apt_mirror}"]
            build_cmd += ["-t", image, "."]
            rc = sh(build_cmd, log)
            if rc != 0:
                print(f"L3 image build failed; see {log_path}")
                return 1
        print(f"L3 testing runtime image: {image}", flush=True)
        checks = []
        for label, cmd in [
            ("strict regression in image", ["docker", "run", "--rm", "--env", "PYTHONHASHSEED=1", image,
                                            "java", ENABLE_NATIVE_ACCESS_ARG, "-cp", "DBTest-1.0-SNAPSHOT-shaded.jar", "regression.RegressionSuite", "--strict"]),
            ("real-chain backend IT in image", ["docker", "run", "--rm", "--env", "PYTHONHASHSEED=1",
                                                "--env", "ISOVISTA_REAL_CHAIN_IT=1", image,
                                                "python3", "-m", "unittest", "backend.test_real_chain", "-v"]),
        ]:
            t0 = time.perf_counter()
            rc = sh(cmd, log)
            dt = time.perf_counter() - t0
            checks.append({"check": label, "ok": rc == 0, "wall_s": round(dt, 3)})
            print(f"  [{'ok' if rc == 0 else 'FAIL'}] {label}: {dt:.2f}s", flush=True)
            if rc != 0:
                break

        if all(c["ok"] for c in checks):
            t0 = time.perf_counter()
            cname = f"isovista-l3-web-{stamp}"
            env_url = f"http://127.0.0.1:{L3_WEB_PORT}"
            back_url = f"http://127.0.0.1:{L3_BACKEND_PORT}"
            rc = 1
            try:
                rc_c = sh(["docker", "run", "-d", "--name", cname,
                           "--env", f"VITE_BACKEND_URL={back_url}/",
                           f"--publish=127.0.0.1:{L3_WEB_PORT}:8080", f"--publish=127.0.0.1:{L3_BACKEND_PORT}:8000", image], log)
                if rc_c == 0:
                    ready = False
                    deadline = time.perf_counter() + 45
                    while time.perf_counter() < deadline:
                        try:
                            with urllib.request.urlopen(f"{env_url}/", timeout=3) as r1, \
                                 urllib.request.urlopen(f"{back_url}/run_list", timeout=3) as r2:
                                if r1.status == 200 and r2.status == 200:
                                    ready = True
                                    break
                        except (OSError, urllib.error.URLError):
                            time.sleep(1.0)
                    if ready:
                        fe_env = default_playwright_env(ROOT)
                        fe_env.update({"ISOVISTA_WEB_URL": env_url, "BACKEND_URL": back_url})
                        npm = "npm.cmd" if os.name == "nt" else "npm"
                        rc = sh([npm, "run", "test:docker-web"], log, env=fe_env, cwd=ROOT / "frontend")
            finally:
                sh(["docker", "rm", "-f", cname], log)
            dt = time.perf_counter() - t0
            checks.append({"check": "docker web smoke in Chromium", "ok": rc == 0, "wall_s": round(dt, 3)})
            print(f"  [{'ok' if rc == 0 else 'FAIL'}] docker web smoke: {dt:.2f}s", flush=True)

        wall = time.perf_counter() - started
        ok = len(checks) == 3 and all(c["ok"] for c in checks)
        (LOG_DIR / "l3-last.json").write_text(json.dumps({"ok": ok, "wall_s": round(wall, 3), "image": image, "checks": checks}, indent=2),
                                             encoding="utf-8")
        print(f"L3 {'PASS' if ok else 'FAIL'}: total {wall:.2f}s (log: {log_path})")
        return 0 if ok else 1


# ---------- reg / build / diag ----------

def run_reg(args):
    jbr = JavaBackendRunner(args.backend, args.container, args.image)
    LOG_DIR.mkdir(parents=True, exist_ok=True)
    log_path = LOG_DIR / "reg-last.log"
    jbr.ensure_ready()
    with exclusive_java_lock(ROOT):
        rc = jbr.mvn(["test-compile"], log=log_path)
        if rc != 0:
            print(f"mvn test-compile failed; see {log_path}")
            return rc
    cp = jbr.resolve_test_classpath(log=log_path)
    reg_args = []
    if args.only:
        reg_args.extend(["--only", args.only])
    if args.probe:
        reg_args.append("--probe")
    if args.strict:
        reg_args.append("--strict")
    if args.jobs is not None:
        reg_args.extend(["--jobs", str(args.jobs)])
    extra = list(args.passthrough or [])
    if extra and extra[0] == "--":
        extra = extra[1:]
    reg_args.extend(extra)
    env = {"ISOVISTA_ROOT": str(jbr.workdir), "PYTHONHASHSEED": os.environ.get("PYTHONHASHSEED", "1")}
    cmd = ["java", ENABLE_NATIVE_ACCESS_ARG, "-cp", cp, "regression.RegressionSuite", *reg_args]
    print(f"Running regression.RegressionSuite {' '.join(reg_args)} on thin classpath ({jbr.backend})...", flush=True)
    return jbr.run(cmd, extra_env=env)


def run_build(args):
    jbr = JavaBackendRunner(args.backend, args.container, args.image)
    jbr.ensure_ready()
    with exclusive_java_lock(ROOT):
        rc = jbr.mvn(["-Dmaven.test.skip=true", "package"])
    print(f"build {'succeeded' if rc == 0 else 'FAILED'} ({jbr.backend})")
    return rc


def build_local_diag_zip(root, out_zip):
    """Create a local CLI diagnostic bundle reusing backend.diagnostics redaction (single source)."""
    sys.path.insert(0, str(root))
    try:
        from backend.diagnostics import redact_config_text, redact_json_text, redact_log_text
    finally:
        sys.path.remove(str(root))
    head = run_capture(["git", "rev-parse", "HEAD"], cwd=root).stdout.strip()
    manifest = {
        "schema_version": 1,
        "generated_at": datetime.datetime.now(datetime.timezone.utc).isoformat(),
        "platform": platform.platform(),
        "python": sys.version.split()[0],
        "git_head": head,
    }
    with zipfile.ZipFile(out_zip, "w", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("manifest.json", json.dumps(manifest, ensure_ascii=False, indent=2))
        cfg = Path(root) / "config.properties"
        if cfg.is_file():
            archive.writestr("config.properties", redact_config_text(cfg.read_text(encoding="utf-8", errors="replace")))
        last_run = Path(root) / ".local/dev-logs/last-run.json"
        for candidate in (last_run, Path(root) / ".local/dev-logs/l0-last.json"):
            if candidate.is_file():
                text = candidate.read_text(encoding="utf-8", errors="replace")
                archive.writestr(candidate.name, redact_json_text(text))
        logs_dir = Path(root) / ".local/dev-logs"
        if logs_dir.is_dir():
            recent = sorted(logs_dir.glob("*.log"), key=lambda p: p.stat().st_mtime, reverse=True)[:10]
            for log in recent:
                with open(log, "rb") as fh:
                    fh.seek(max(0, log.stat().st_size - 64 * 1024))
                    text = fh.read().decode("utf-8", errors="replace")
                archive.writestr(f"logs/{log.name}", redact_log_text(text))
    return out_zip


def run_diag(args):
    DIAG_DIR.mkdir(parents=True, exist_ok=True)
    stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
    target = DIAG_DIR / f"diag-{stamp}.zip"
    build_local_diag_zip(ROOT, target)
    print(f"Diagnostic bundle written: {target} ({target.stat().st_size} bytes)")
    return 0


def build_parser():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--backend", choices=("auto", "container", "native"), default="auto",
                        help="Java execution backend (default auto: native JDK 25 on Linux, else persistent container)")
    parser.add_argument("--container", default="isovista-dev-runner",
                        help="Container name to reuse or create (reused only after passing the Temurin JDK 25 check)")
    parser.add_argument("--image", default=None,
                        help="Image for container dev backend (default isovista-test-env:local); for l3 an existing runtime image to test")

    sub = parser.add_subparsers(dest="command", required=True)
    for name in ("l0", "l2", "build"):
        sub.add_parser(name)

    l1 = sub.add_parser("l1")
    l1.add_argument("--files", help="Comma-separated changed paths to override git working-tree detection")
    l1.add_argument("--tests", help="Run only these Java test simple class names (with --files, also run mapped non-Java checks)")
    l1.add_argument("--no-browser", action="store_true", help="Skip dev-mode browser tests in L1")

    sub.add_parser("l3")

    reg = sub.add_parser("reg")
    reg.add_argument("--only", help="Filter regression cases (passed through to RegressionSuite --only)")
    reg.add_argument("--probe", action="store_true", help="Run in probe mode")
    reg.add_argument("--strict", action="store_true", help="Fail on skipped/unavailable checks")
    reg.add_argument("--jobs", type=int, default=None, help="Parallel regression check workers (RegressionSuite default applies if omitted)")
    reg.add_argument("passthrough", nargs=argparse.REMAINDER, help="Extra RegressionSuite args after --")

    sub.add_parser("diag")
    return parser


def main(argv=None):
    args = build_parser().parse_args(argv)
    os.chdir(str(ROOT))
    if args.command == "l0":
        return run_l0()
    if args.command == "l1":
        return run_l1(args)
    if args.command == "l2":
        return run_l2(args)
    if args.command == "l3":
        return run_l3(args)
    if args.command == "reg":
        return run_reg(args)
    if args.command == "build":
        return run_build(args)
    if args.command == "diag":
        return run_diag(args)
    return 2


if __name__ == "__main__":
    sys.exit(main())
