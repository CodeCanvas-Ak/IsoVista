"""Offline checks for IsoVista's documentation, CLI examples and repository boundaries."""

import argparse
import ast
import functools
import json
import posixpath
import re
import subprocess
import sys
from pathlib import Path, PurePosixPath
from urllib.parse import unquote, urlsplit

ROADMAP_MAX_BYTES = 14 * 1024
FORBIDDEN_RULE_PATHS = {
    "CLAUDE.md", "CLAUDE.local.md", "GEMINI.md", ".cursorrules",
    "AGENTS.local.md", ".github/copilot-instructions.md",
}
LOCAL_ONLY_FILES = ("AGENTS.md", "NEXT_SESSION_HANDOFF.md", "OPTIMIZATION_ISSUES.md")


def git_paths(*args):
    data = subprocess.check_output(["git", *args, "-z"])
    return set(data.decode("utf-8").split("\0")) - {""}


def check_scope(changes):
    vendor = {path for path in changes if path.startswith("third_party/")}
    if vendor and changes - vendor - {".gitmodules"}:
        yield "Review third_party updates separately from project changes."


def markdown(source):
    """Extract ATX headings, explicit anchors, local references and fenced examples."""
    anchors, links, examples = set(), [], []
    fence = None
    for n, line in enumerate(source.splitlines(), 1):
        if fence:
            if re.fullmatch(r" {0,3}" + fence + r"\s*", line):
                fence = None
            else:
                examples[-1][1].append((n, line))
            continue
        block = re.match(r"^ {0,3}(`{3,}|~{3,})\s*(\S*)", line)
        if block:
            fence, language = block.groups()
            examples.append((language.lower(), []))
            continue
        heading = re.match(r"^ {0,3}#{1,6}\s+(.+?)\s*$", line)
        if heading:
            label = re.sub(r"\s+#+$", "", heading[1])
            label = re.sub(r"\[([^]]+)\]\([^)]+\)", r"\1", label)
            slug = re.sub(r"[^\w -]", "", label.strip().lower()).replace(" ", "-")
            name, i = slug, 0
            while name in anchors:
                i += 1
                name = f"{slug}-{i}"
            anchors.add(name)
        line = re.sub(r"`[^`]*`", "", line)
        anchors.update(re.findall(r'<a\s+(?:id|name)=["\x27]([^"\x27]+)', line))
        links.extend((n, link) for link in re.findall(r"\]\(\s*<?([^\s)>]+)", line))
    if fence:
        raise ValueError("unterminated code fence")
    return anchors, links, examples


def check_links(files, documents):
    targets = files | {posixpath.normpath(str(d)) for f in files for d in PurePosixPath(f).parents}
    graph = {doc: set() for doc in documents}
    for doc, (_, links, _) in documents.items():
        for n, raw in links:
            url = urlsplit(raw)
            if url.netloc or url.scheme:
                continue
            path = unquote(url.path)
            dest = posixpath.normpath(posixpath.join(posixpath.dirname(doc), path)) if path else doc
            if dest not in targets:
                yield f"{doc}:{n}: missing or untracked target {raw}"
                continue
            if dest not in documents and posixpath.normpath(posixpath.join(dest, "README.md")) in documents:
                dest = posixpath.normpath(posixpath.join(dest, "README.md"))
            if dest in documents:
                graph[doc].add(dest)
                if url.fragment and unquote(url.fragment) not in documents[dest][0]:
                    yield f"{doc}:{n}: unknown anchor {raw}"
    visited, pending = set(), {"README.md"}
    while pending:
        doc = pending.pop()
        visited.add(doc)
        pending.update(graph.get(doc, set()) - visited)
    for doc in sorted(documents.keys() - visited):
        yield f"{doc}: unreachable from README.md"


def unescape_property(text):
    out = []
    i = 0
    escapes = {"t": "\t", "n": "\n", "r": "\r", "f": "\f"}
    while i < len(text):
        ch = text[i]
        if ch == "\\" and i + 1 < len(text):
            nxt = text[i + 1]
            if nxt == "u" and re.fullmatch(r"[0-9a-fA-F]{4}", text[i + 2:i + 6]):
                out.append(chr(int(text[i + 2:i + 6], 16)))
                i += 6
                continue
            out.append(escapes.get(nxt, nxt))
            i += 2
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def parse_property_line(line):
    """Split one logical java.util.Properties line into (key, value)."""
    i, size = 0, len(line)
    while i < size and line[i] in " \t\f":
        i += 1
    if i == size or line[i] in "#!":
        return None
    start, escaped = i, False
    key_end = size
    while i < size:
        ch = line[i]
        if not escaped and (ch in "=:" or ch in " \t\f"):
            key_end = i
            break
        if ch == "\\" and not escaped:
            escaped = True
        else:
            escaped = False
        i += 1
    i = key_end
    while i < size and line[i] in " \t\f":
        i += 1
    if i < size and line[i] in "=:":
        i += 1
    while i < size and line[i] in " \t\f":
        i += 1
    return unescape_property(line[start:key_end]), unescape_property(line[i:])


def property_entries(lines):
    """Join backslash-continued physical lines and yield (line_number, key, value)."""
    pending = None
    for n, raw in lines:
        line = raw.rstrip() if pending is not None else raw
        if pending is None:
            stripped = line.lstrip(" \t\f")
            if not stripped or stripped.startswith(("#", "!")):
                continue
            pending = (n, line)
        else:
            pending = (pending[0], pending[1] + line.lstrip(" \t\f"))
        trailing = len(pending[1]) - len(pending[1].rstrip("\\"))
        if trailing % 2 == 1:
            pending = (pending[0], pending[1][:-1])
            continue
        parsed = parse_property_line(pending[1])
        if parsed is not None:
            yield pending[0], parsed[0], parsed[1]
        pending = None
    if pending is not None:
        parsed = parse_property_line(pending[1])
        if parsed is not None:
            yield pending[0], parsed[0], parsed[1]


def checker_choices(raw):
    """Mirror Main + ConfigParser.parseListString: bare name or bracketed single-quote list."""
    if raw.startswith("["):
        if not raw.endswith("]"):
            return None
        inner = raw.replace("[", "").replace("]", "").replace(" ", "").replace("'", "")
        choices = inner.split(",")
        while choices and choices[-1] == "":
            choices.pop()
        return choices
    return [raw]


def collector_types():
    names = {"NONE"}
    for source in Path("src/main/java/collector").rglob("*.java"):
        names.update(m.group(1).upper() for m in re.finditer(r'\bNAME\s*=\s*"([^"]+)"', source.read_text(encoding="utf-8")))
    duty = Path("src/main/java/collector/DutyCollector.java").read_text(encoding="utf-8")
    body = re.search(r"dutyOnly\([^)]*\)\s*\{(.*?)\}", duty, re.S)
    if body:
        names.update(re.findall(r'"([A-Z][A-Z0-9_-]+)"', body.group(1)))
    tidb = re.search(r"TIDB\s*=\s*Map\.of\((.*?)\)", duty, re.S)
    if tidb:
        names.update(re.findall(r'"([A-Z][A-Z0-9_-]+)"\s*,', tidb.group(1)))
    return names


def check_properties(name, lines, files, keys, formats, collectors=None):
    values = {}
    for n, key, value in property_entries(lines):
        if key not in keys or key in values:
            yield f"{name}:{n}: unknown or repeated configuration key {key}"
        if collectors and key == "db.type" and value.upper() not in collectors:
            yield f"{name}:{n}: unknown db.type {value}"
        values[key] = value
    path = values.get("history.path")
    if path and path.removeprefix("./") not in files:
        yield f"{name}: missing history {path}"
    if "checker.isolation" in values:
        kind = values.get("history.type", "text" if name.endswith(".properties") else "").lower()
        choices = checker_choices(values["checker.isolation"])
        if choices is None:
            yield f"{name}: malformed checker.isolation list {values['checker.isolation']}"
            return
        if not choices:
            yield f"{name}: empty checker.isolation list"
        for checker in choices:
            if checker not in formats or (kind and kind not in formats[checker]):
                yield f"{name}: unknown or incompatible checker {checker} for {kind}"


def shell_lines(lines):
    """Join backslash-continued shell lines, yielding (first_line_number, command)."""
    start, buffer = None, ""
    for n, raw in lines:
        stripped = raw.strip()
        if start is None:
            if not stripped or stripped.startswith("#"):
                continue
            start = n
        buffer += raw.rstrip()
        if buffer.endswith("\\"):
            buffer = buffer[:-1] + " "
            continue
        yield start, buffer
        start, buffer = None, ""
    if start is not None and buffer.strip():
        yield start, buffer


@functools.lru_cache(maxsize=None)
def python_flags(directory):
    flags = {"--help", "--version"}
    path = Path(directory)
    if not path.is_dir():
        return flags
    for script in path.glob("*.py"):
        try:
            tree = ast.parse(script.read_text(encoding="utf-8"))
        except (SyntaxError, UnicodeDecodeError):
            continue
        for node in ast.walk(tree):
            if isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute) and node.func.attr == "add_argument":
                for arg in node.args:
                    if isinstance(arg, ast.Constant) and isinstance(arg.value, str) and arg.value.startswith("--"):
                        flags.add(arg.value)
    return flags


def cli_flags_in_args(args_text, allowed):
    args_no_strings = re.sub(r'"[^"]*"|\'[^\']*\'', "", args_text)
    errors = []
    for token in args_no_strings.split():
        if token == "--":
            break
        for flag in re.findall(r"--[A-Za-z][\w-]*", token):
            if flag not in allowed:
                errors.append(flag)
    return sorted(set(errors))


def check_cli_line(doc, n, line, pools, main_opts, regression_opts):
    line_noq_split = re.split(r"\s*(?:&&|\|\||[;|]|\$\(|\bthen\b|\bdo\b|\bdone\b)\s*", line)
    for segment in line_noq_split:
        cleaned = re.sub(r"^(?:[A-Za-z_][A-Za-z0-9_]*=\S+\s+)+", "", segment.strip()).lstrip("( ").strip()
        m = re.match(r"^python(?:3(?:\.\d+)?)?\s+((?:-[A-Za-z]\s+)*)?(\S+\.py)(.*)$", cleaned)
        if m and m.group(2).endswith(".py"):
            script = m.group(2).replace("\\", "/")
            while script.startswith("./"):
                script = script[2:]
            directory = posixpath.dirname(script)
            if Path(directory).is_dir():
                pool = pools.get(directory)
                if pool is None:
                    pool = pools[directory] = python_flags(directory)
                for flag in cli_flags_in_args(m.group(3), pool):
                    yield f"{doc}:{n}: unknown option {flag} for {script}"
        jar = re.search(r"(?:^|\s)-jar\s+\S*DBTest-1\.0-SNAPSHOT-shaded\.jar\s*(.*)$", segment)
        if jar:
            for flag in cli_flags_in_args(jar.group(1), main_opts):
                yield f"{doc}:{n}: unknown Main option {flag}"
        cp = re.search(r"(?:^|\s)-cp\s+\S+\s+(\S+)\s*(.*)$", segment)
        if cp and cp.group(1) == "regression.RegressionSuite":
            for flag in cli_flags_in_args(cp.group(2), regression_opts):
                yield f"{doc}:{n}: unknown RegressionSuite option {flag}"
        elif cp and cp.group(1) == "Main":
            for flag in cli_flags_in_args(cp.group(2), main_opts):
                yield f"{doc}:{n}: unknown Main option {flag}"


def check_examples(files, documents):
    config = Path("src/main/java/config/Config.java").read_text(encoding="utf-8")
    keys = set(re.findall(r'public static final String (?!DEFAULT_)\w+\s*=\s*"([^"]+)"', config))
    catalog = json.loads(Path("src/main/resources/isovista-checkers.json").read_text(encoding="utf-8"))
    formats = {row["config"]: row["formats"] for row in catalog}
    collectors = collector_types()
    main_src = Path("src/main/java/Main.java").read_text(encoding="utf-8")
    main_opts = set(re.findall(r'"(--[\w-]+)"', main_src)) | {"--help", "--version"}
    reg_src = Path("src/main/java/regression/RegressionSuite.java").read_text(encoding="utf-8")
    reg_opts = set(re.findall(r'"(--[\w-]+)"', reg_src)) | {"--help"}
    pools = {}
    shell_langs = ("sh", "bash", "shell", "powershell")
    for doc, (_, _, examples) in documents.items():
        for language, lines in examples:
            if language == "properties":
                yield from check_properties(doc, lines, files, keys, formats, collectors)
            elif language in shell_langs:
                for n, logical in shell_lines(lines):
                    posix_line = logical.replace("\\", "/")
                    for match in re.finditer(r"(?<![\w/.-])(?:\./)*((?:scripts|examples|benchmarks)/[^\s\"'`<>|;&*()]+)", posix_line):
                        path = match.group(1).rstrip(".,;")
                        if not PurePosixPath(path).suffix:
                            continue
                        prefix = posix_line[:match.start()]
                        if re.search(r"(?:^|\s)(?:-o|--output(?:-dir)?|--out|-t|--tag|--name)(?:\s*=\s*|\s+)$", prefix):
                            continue
                        if path not in files:
                            yield f"{doc}:{n}: missing example input or script {path}"
                    yield from check_cli_line(doc, n, logical, pools, main_opts, reg_opts)
    for name in sorted(files):
        if name == "config.properties" or (name.startswith(("benchmarks/", "examples/"))
                                            and name.endswith(".properties")):
            lines = Path(name).read_text(encoding="utf-8").splitlines()
            yield from check_properties(name, enumerate(lines, 1), files, keys, formats, collectors)


def check_hygiene(files, tracked):
    for name in LOCAL_ONLY_FILES:
        if name in tracked:
            yield f"{name}: local-only file must not be tracked"
        ignored = subprocess.run(["git", "check-ignore", "-q", name]).returncode == 0
        if not ignored:
            yield f"{name}: must be ignored by .gitignore"
    dockerignore = Path(".dockerignore").read_text(encoding="utf-8").splitlines()
    docker_patterns = {line.strip() for line in dockerignore if line.strip() and not line.startswith("#")}
    for pattern in ("AGENTS.md", "NEXT_SESSION_HANDOFF.md", "OPTIMIZATION_ISSUES.md", ".local"):
        if pattern not in docker_patterns:
            yield f".dockerignore: missing exclusion for local-only path {pattern}"
    for name in sorted(FORBIDDEN_RULE_PATHS & files):
        yield f"{name}: parallel AI rule files are not allowed; keep local rules in gitignored AGENTS.md"
    for name in sorted(files):
        if name.startswith(".cursor/rules/") or name.endswith("/SKILL.md") or name == "SKILL.md":
            yield f"{name}: skills and rule directories are not part of this repository's doc layout"
    roadmap = Path("ROADMAP.md")
    if roadmap.exists() and roadmap.stat().st_size > ROADMAP_MAX_BYTES:
        yield f"ROADMAP.md: exceeds {ROADMAP_MAX_BYTES}-byte budget; condense or link a task guide instead of appending"
    ci = Path(".github/workflows/ci.yaml").read_text(encoding="utf-8")
    if "python scripts/check_docs.py" not in ci or "test_check_docs.py" not in ci:
        yield ".github/workflows/ci.yaml: must run check_docs.py and test_check_docs.py"
    docker_ci = Path(".github/workflows/docker-image.yml").read_text(encoding="utf-8")
    if "regression.RegressionSuite --strict" not in docker_ci:
        yield ".github/workflows/docker-image.yml: strict regression gate is required"


def workspace_files():
    candidates = git_paths("ls-files", "--cached", "--others", "--exclude-standard", "--full-name")
    return {name for name in candidates if Path(name).is_file()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base", help="check for mixed vendor changes since this commit")
    args = parser.parse_args()
    tracked = git_paths("ls-files", "--cached", "--full-name")
    files = workspace_files()
    errors = [f"{p}: tracked despite .gitignore" for p in
              sorted(git_paths("ls-files", "--cached", "--ignored", "--exclude-per-directory=.gitignore"))]
    if not args.base:
        changes = git_paths("diff", "--name-only", "--no-renames", "HEAD") | git_paths("ls-files", "--others", "--exclude-standard")
        errors.extend(check_scope(changes))
    elif args.base.strip("0"):
        errors.extend(check_scope(git_paths("diff", "--name-only", "--no-renames", args.base, "HEAD")))
    errors.extend(check_hygiene(files, tracked))
    documents = {}
    for name in sorted(files):
        if name.lower().endswith(".md"):
            try:
                documents[name] = markdown(Path(name).read_text(encoding="utf-8"))
            except (ValueError, OSError) as error:
                errors.append(f"{name}: {error}")
    errors.extend(check_links(files, documents))
    errors.extend(check_examples(files, documents))
    for error in errors:
        print(error, file=sys.stderr)
    print(f"Checked {len(documents)} documents, {sum(len(d[1]) for d in documents.values())} links, "
          f"{len(errors)} errors")
    return bool(errors)


if __name__ == "__main__":
    sys.exit(main())
