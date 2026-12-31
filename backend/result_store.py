"""Filesystem indexes for persisted runs and counterexamples."""

import fnmatch
import json
import os
import tempfile
import zipfile
from pathlib import Path


class Bug:
    """Archived counterexample, its run artifacts and its editable tag."""

    def __init__(self, bug_id, db_type, db_isolation, checker_isolation, timestamp, bug_dir, config_path,
                 metadata_path, log_path, tag_name, tag_type, bug_uid=None, checker=None):
        self.bug_id = bug_id
        self.bug_uid = bug_uid
        self.checker = checker
        self.db_type = db_type
        self.db_isolation = db_isolation
        self.checker_isolation = checker_isolation
        self.timestamp = timestamp
        self.bug_dir = bug_dir
        self.dot_path = os.path.join(bug_dir, "conflict.dot")
        self.config_path = config_path
        self.metadata_path = metadata_path
        self.log_path = log_path
        self.tag_name = tag_name
        self.tag_type = tag_type

    def counterexample_path(self):
        """Path of the archived counterexample: DOT graph, or an SVG plot for checkers that
        only render one. Returns None when the checker does not provide a counterexample."""
        if os.path.isfile(self.dot_path):
            return self.dot_path
        if not os.path.isdir(self.bug_dir):
            return None
        plots = sorted(
            name for name in os.listdir(self.bug_dir)
            if name.startswith("conflict-") and name.endswith(".svg")
        )
        return os.path.join(self.bug_dir, plots[0]) if plots else None

    def zip(self, filename):
        file_paths = [self.config_path, self.metadata_path, self.log_path]
        for file in os.listdir(self.bug_dir):
            file_paths.append(os.path.join(self.bug_dir, file))
        with zipfile.ZipFile(filename, "w") as zip_file:
            for file_path in file_paths:
                if not os.path.isfile(file_path):
                    continue
                file_name = os.path.basename(file_path)
                zip_file.write(file_path, arcname=file_name)


REQUIRED_METADATA_FIELDS = {
    "db_type", "db_isolation", "checker_isolation", "timestamp", "history_count", "bug_count"
}


def load_run_metadata(metadata_path):
    if not os.path.isfile(metadata_path):
        return None
    try:
        with open(metadata_path, encoding="utf-8") as f:
            metadata = json.load(f)
    except (OSError, ValueError) as error:
        print(f"Skip invalid run metadata {metadata_path}: {error}")
        return None
    if not isinstance(metadata, dict):
        print(f"Skip invalid run metadata {metadata_path}: expected a JSON object")
        return None
    missing_fields = REQUIRED_METADATA_FIELDS - metadata.keys()
    if missing_fields:
        print(f"Skip incomplete run metadata {metadata_path}: missing {sorted(missing_fields)}")
        return None
    if any(type(metadata[key]) is not int or metadata[key] < 0
           for key in ("timestamp", "history_count", "bug_count")):
        print(f"Skip invalid run metadata {metadata_path}: invalid timestamp or count")
        return None
    return metadata


def load_bug_metadata(bug_dir):
    """Optional per-bug attribution written by the Java runner; older runs have none."""
    path = os.path.join(bug_dir, "bug.json")
    if not os.path.isfile(path):
        return {}
    try:
        with open(path, encoding="utf-8") as f:
            metadata = json.load(f)
    except (OSError, ValueError) as error:
        print(f"Skip invalid bug metadata {path}: {error}")
        return {}
    return metadata if isinstance(metadata, dict) else {}


def scan_metadata(directory, exclude, names=None):
    """Read metadata and directory entries once per run, without caching across refreshes."""
    for name in os.listdir(directory) if names is None else names:
        if not name.startswith("run_") or name in exclude:
            continue
        path = os.path.join(directory, name)
        metadata = load_run_metadata(os.path.join(path, "metadata.json"))
        if metadata is None:
            continue
        try:
            files = os.listdir(path)
        except OSError as error:
            print(f"Skip unavailable run {path}: {error}")
            continue
        yield name, metadata, files


def refresh_indexes(bugs, runs, exclude=(), *, names=None):
    if bugs.directory != runs.directory:
        bugs.scan(exclude)
        runs.scan(exclude)
        return
    snapshot = list(scan_metadata(runs.directory, exclude, names))
    bugs.scan(snapshot=snapshot)
    bugs_by_run = {}
    for bug in bugs.bug_map.values():
        if bug.bug_uid and ":" in bug.bug_uid:
            run_uid = bug.bug_uid.split(":", 1)[0]
            bugs_by_run.setdefault(run_uid, []).append({
                "bug_uid": bug.bug_uid,
                "checker": bug.checker,
                "isolation": bug.checker_isolation,
            })
    runs.scan(snapshot=snapshot, bugs_by_run=bugs_by_run)


class BugStore:
    def __init__(self, directory):
        if not os.path.exists(directory):
            os.makedirs(directory)
        self.directory = directory
        self.bug_count = 0
        self.hist_count = 0
        self.bug_map = {}
        self.bug_uid_map = {}

    def scan(self, exclude=(), *, snapshot=None):
        bug_list = []
        bug_count = 0
        hist_count = 0
        if snapshot is None:
            snapshot = scan_metadata(self.directory, exclude)
        for run_dir, run_meta, files in snapshot:
            bug_count += run_meta["bug_count"]
            hist_count += run_meta["history_count"]
            bug_dirs = [name for name in files if name.startswith("bug_")]
            if not bug_dirs:
                continue
            run_path = os.path.join(self.directory, run_dir)
            metadata_path = os.path.join(run_path, "metadata.json")
            config_path = os.path.join(run_path, "config.properties")
            log_path = os.path.join(run_path, "output.log")
            for bug_dir in bug_dirs:
                bug_path = os.path.join(run_path, bug_dir)
                if not os.path.isdir(bug_path):
                    continue
                bug_meta = load_bug_metadata(bug_path)
                tags = load_tags(bug_path)
                tag_name = tags.get("tag_name", run_meta.get("tag_name", ""))
                tag_type = tags.get("tag_type", run_meta.get("tag_type", ""))
                checker_isolation = bug_meta.get("isolation") or run_meta["checker_isolation"]
                bug_list.append(Bug(0, run_meta["db_type"], run_meta["db_isolation"],
                                    checker_isolation, run_meta["timestamp"],
                                    bug_path,
                                    config_path, metadata_path, log_path, tag_name, tag_type,
                                    bug_uid=f"{run_dir}:{bug_dir}", checker=bug_meta.get("checker")))
        bug_list.sort(key=lambda bug: (bug.timestamp, bug.bug_uid))
        for index, bug in enumerate(bug_list):
            bug.bug_id = index + 1
        self.bug_count = bug_count
        self.hist_count = hist_count
        self.bug_uid_map = {bug.bug_uid: bug for bug in bug_list}
        self.bug_map = {bug.bug_id: bug for bug in bug_list}

    def publish(self, fresh):
        self.bug_count, self.hist_count = fresh.bug_count, fresh.hist_count
        self.bug_map, self.bug_uid_map = fresh.bug_map, fresh.bug_uid_map

    def get(self, bug_id):
        if isinstance(bug_id, str):
            if not bug_id.isascii() or not bug_id.isdecimal():
                return self.bug_uid_map[bug_id]
            bug_id = int(bug_id)
        return self.bug_map[bug_id]


class Run:
    def __init__(self, run_id, db_type, db_isolation, checker_isolation, timestamp, hist_count, bug_count,
                 dir_path, status="Finished", percentage=100, error='', run_uid=None, checker_results=None,
                 bugs=None, *, files=None):
        self.run_id = run_id
        self.db_type = db_type
        self.db_isolation = db_isolation
        self.checker_isolation = checker_isolation
        self.timestamp = timestamp
        self.hist_count = hist_count
        self.bug_count = bug_count
        self.dir_path = dir_path
        self.status = status
        self.percentage = percentage
        self.error = error
        self.run_uid = run_uid or os.path.basename(str(dir_path))
        self.checker_results = checker_results
        self.bugs = list(bugs) if bugs else []
        self.progress = None
        self.log_tail = None
        if files is None:
            try:
                files = os.listdir(dir_path) if dir_path else []
            except OSError:
                files = []
        self.profile_path_list = [os.path.join(dir_path, name) for name in fnmatch.filter(files, "*-profile.csv")
                                  if not name.startswith(".")]
        names = {os.path.normcase(name) for name in files}
        self.runtime_info_path = os.path.join(dir_path, "runtime_info.csv") if "runtime_info.csv" in names else None
        self.runtime_stage_path = os.path.join(dir_path, "runtime_stage.csv") if "runtime_stage.csv" in names else None

    def zip(self, filename):
        with zipfile.ZipFile(filename, 'w', zipfile.ZIP_DEFLATED) as zipf:
            for root, dirs, files in os.walk(self.dir_path):
                for file in files:
                    file_path = os.path.join(root, file)
                    zipf.write(file_path, os.path.relpath(file_path, self.dir_path))


class RunStore:
    def __init__(self, directory):
        if not os.path.exists(directory):
            os.makedirs(directory)
        self.directory = directory
        self.run_count = 0
        self.run_map = {}
        self.run_uid_map = {}

    def scan(self, exclude=(), *, snapshot=None, bugs_by_run=None):
        run_list = []
        if snapshot is None:
            snapshot = scan_metadata(self.directory, exclude)
        for run_dir, run_meta, files in snapshot:
            if bugs_by_run is not None:
                run_bugs = bugs_by_run.get(run_dir, [])
            else:
                run_bugs = []
                for entry in sorted(files):
                    if not entry.startswith("bug_"):
                        continue
                    bug_path = os.path.join(self.directory, run_dir, entry)
                    if not os.path.isdir(bug_path):
                        continue
                    bug_meta = load_bug_metadata(bug_path)
                    run_bugs.append({
                        "bug_uid": f"{run_dir}:{entry}",
                        "checker": bug_meta.get("checker"),
                        "isolation": bug_meta.get("isolation") or run_meta["checker_isolation"],
                    })
            run_list.append(Run(0, run_meta["db_type"], run_meta["db_isolation"],
                                run_meta["checker_isolation"], run_meta["timestamp"],
                                run_meta["history_count"], run_meta["bug_count"],
                                os.path.join(self.directory, run_dir),
                                status=run_meta.get("status", "Finished"),
                                error=run_meta.get("error", ""),
                                checker_results=run_meta.get("checker_results"),
                                bugs=run_bugs, files=files))
        run_list.sort(key=lambda run: (run.timestamp, run.run_uid))
        for index, run in enumerate(run_list):
            run.run_id = index + 1
        self.run_count = len(run_list)
        self.run_uid_map = {run.run_uid: run for run in run_list}
        self.run_map = {run.run_id: run for run in run_list}

    def publish(self, fresh):
        self.run_count = fresh.run_count
        self.run_map, self.run_uid_map = fresh.run_map, fresh.run_uid_map

    def get(self, run_id):
        if isinstance(run_id, str):
            if not run_id.isascii() or not run_id.isdecimal():
                return self.run_uid_map.get(run_id)
            run_id = int(run_id)
        return self.run_map.get(run_id)


def load_tags(bug_dir):
    path = os.path.join(bug_dir, "tags.json")
    try:
        with open(path, encoding="utf-8") as source:
            tags = json.load(source)
        return tags if isinstance(tags, dict) else {}
    except (OSError, ValueError):
        return {}


def write_json(path, value):
    """Publish one complete JSON file, including when readers race with archive updates."""
    with tempfile.NamedTemporaryFile(mode="w", dir=path.parent, encoding="utf-8",
                                     suffix=".tmp", delete=False) as output:
        staging = Path(output.name)
        try:
            json.dump(value, output)
            output.close()
            staging.replace(path)
        finally:
            staging.unlink(missing_ok=True)
