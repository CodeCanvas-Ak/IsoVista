"""Plot-free read/write helpers and experiment evidence verification."""

import csv
import hashlib
import json
from collections import Counter
from pathlib import Path

import yaml

from protocol import CAPABILITIES, CAPTURE_INPUTS, check_group, verify_checker, viper_hash_seed

VERDICTS = {"accept", "reject"}
METRICS = ("wall_ms", "checker_ms", "peak_cgroup_bytes", "cpu_ms")
STATUSES = VERDICTS | {"timeout", "oom", "error", "skipped"}


def load(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def write_json(path, value):
    path = Path(path)
    temp = path.with_suffix(".tmp")
    temp.write_bytes((json.dumps(value, indent=2) + "\n").encode("utf-8"))
    temp.replace(path)


def sha256(path):
    digest = hashlib.sha256()
    with Path(path).open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def verify_limits(actual, budget):
    return (actual.get("memory_bytes") == budget["memory_mib"] * 1024 ** 2
            and actual.get("swap_bytes") == 0
            and (actual.get("cpu_period") or 0) > 0
            and actual.get("cpu_quota") == budget["cpus"] * actual["cpu_period"])


def validate_measurement(folder, case, job, budget, row):
    folder = Path(folder)
    if (any(row.get(key) != value for key, value in job.items()) or row["history_sha256"] != case["sha256"]
            or row["status"] not in STATUSES
            or row["limits_verified"] != verify_limits(row["limits"], budget)):
        raise ValueError(f"Measurement identity or limits mismatch: {job['id']}")
    if row["status"] in VERDICTS:
        if row["result_path"] != "run_check/run.json":
            raise ValueError(f"Missing Java archive reference: {job['id']}")
        path = folder / row["result_path"]
        record = load(path)
        row.update(started_at=record.get("started_at"), ended_at=record.get("ended_at"))
        checks = record["checker_results"]
        if "parsed_sha256" in row:
            check = verify_checker(record, job)
            if row["parsed_sha256"] != check["history_sha256"]:
                raise ValueError(f"Parsed history mismatch: {job['id']}")
        if (record["history_source_sha256"] != case["sha256"]
                or sha256(path.with_name("history_source.txt")) != case["sha256"]
                or len(checks) != 1 or checks[0]["checker"] != job["checker"]
                or checks[0]["status"] != row["status"] or checks[0]["duration_ms"] != row["checker_ms"]
                or checks[0]["stages_ms"] != row["stages_ms"]):
            raise ValueError(f"Java archive mismatch: {job['id']}")


def save_csv(path, columns, rows):
    with Path(path).open("w", newline="", encoding="utf-8") as stream:
        writer = csv.DictWriter(stream, fieldnames=columns, extrasaction="ignore")
        writer.writeheader()
        writer.writerows(rows)


def verify_inputs(config, root, *, frozen):
    """Verify the source or staged copy against the delivery configuration."""
    root = Path(root)
    if "input_sha256" not in config:
        return
    pins = config["input_sha256"]
    if not isinstance(pins, dict) or set(pins) != {case["id"] for case in config["cases"]}:
        raise ValueError("Input hashes must cover exactly the configured cases")
    for case in config["cases"]:
        name = case["id"]
        files = {"history": f"inputs/{name}.txt"} if config["schema_version"] == 1 else {
            key: f"plans/{name}/{key}.json" for key in CAPTURE_INPUTS if key in case}
        if not isinstance(pins[name], dict) or set(pins[name]) != set(files):
            raise ValueError(f"Invalid input hashes for {name}")
        for key, relative in files.items():
            if sha256(root / (relative if frozen else case[key])) != pins[name][key]:
                raise ValueError(f"Changed delivery input: {name}/{key}")


def verify_evidence(archive, case):
    archive = Path(archive)
    name = case["id"]
    evidence = case["evidence"]
    for path, digest in evidence.items():
        if sha256(archive / path) != digest:
            raise ValueError(f"Changed capture evidence: {path}")
    if case.get("capture_error"):
        return
    if (archive / "captures" / name / "incomplete").exists():
        raise ValueError(f"Incomplete capture: {name}")
    summary = load(archive / "captures" / name / "capture.json")
    if (summary["status"] != "complete" or summary["requested_isolation"] != case["db_isolation"]
            or summary["committed"] != case["transactions"] or summary["plan_sha256"] != case["plan_sha256"]
            or evidence[f"plans/{name}/plan.json"] != case["plan_sha256"]
            or evidence[f"captures/{name}/history.txt"] != case["sha256"]
            or summary["history_sha256"] != case["sha256"]):
        raise ValueError(f"Capture summary mismatch: {name}")
    if case["expected"] != "unknown":
        # Each controlled witness defines its own read slots, possibly across sessions.
        from capture import controlled_reads, inspect_capture
        from directed import GENERATORS
        plan = archive / "plans" / name
        observed = archive / "captures" / name
        document = load(plan / "plan.json")
        if document.get("generator") in GENERATORS:
            reads = inspect_capture(dict(case, schedule="schedule.json"), plan, observed)["reads"]
        else:
            events = [json.loads(line) for line in (observed / "trace.jsonl").read_text(encoding="utf-8").splitlines()]
            reads = controlled_reads(events, observed / "history.txt", case["db_isolation"],
                                     document["sessions"], load(plan / "schedule.json"))
        if reads != case.get("reads"):
            raise ValueError(f"Capture read mismatch: {name}")


def verify_experiment(archive, manifest):
    archive = Path(archive)
    path = archive / "experiment.yaml"
    if sha256(path) != manifest["config_sha256"]:
        raise ValueError("Experiment configuration changed")
    config = yaml.safe_load(path.read_text(encoding="utf-8"))
    verify_inputs(config, archive, frozen=True)
    check_group(config["checkers"], capture=config["schema_version"] == 2)
    seed = manifest.get("viper_hash_seed")
    if viper_hash_seed(config) != seed or (seed is not None and type(seed) is not int):
        raise ValueError("Experiment Viper hash seed changed")
    if config["schema_version"] != manifest["schema_version"] or config["budget"] != manifest["budget"]:
        raise ValueError("Experiment schema or budget changed")
    for source, case in zip(config["cases"], manifest["cases"], strict=True):
        if any(case.get(k) != source.get(k) for k in ("id", "expected", "db_isolation")):
            raise ValueError("Case identity changed")
        if config["schema_version"] == 2:
            verify_evidence(archive, case)
    expected = Counter((case["id"], checker, repeat) for case in config["cases"]
                       for checker in config["checkers"] for repeat in range(1, config["repeats"] + 1))
    if expected != Counter((job["case"], job["checker"], job["repeat"]) for job in manifest["jobs"]):
        raise ValueError("Scheduled measurements differ from the experiment configuration")


def collect(archive, manifest):
    archive = Path(archive)
    cases = {case["id"]: case for case in manifest["cases"]}
    if "config_sha256" in manifest:
        verify_experiment(archive, manifest)
    parameters = {}
    for case in cases.values():
        if case.get("capture_error"):
            continue
        if "plan" in case:
            plan = load(archive / case["plan"])
            parameters[case["id"]] = dict(plan["parameters"], generator=plan.get("generator"))
        if sha256(archive / case["history"]) != case["sha256"]:
            raise ValueError(f"History snapshot mismatch: {case['id']}")
    rows = []
    for job in manifest["jobs"]:
        source = archive / "runs" / job["id"] / "measurement.json"
        case = cases[job["case"]]
        if source.exists() and not case.get("capture_error"):
            row = load(source)
            validate_measurement(source.parent, case, job, manifest["budget"], row)
            if "capabilities" in manifest and row["status"] in VERDICTS:
                if (manifest["capabilities"][job["checker"]] != CAPABILITIES[job["checker"]]
                        or not row.get("parsed_sha256") or not row["limits_verified"]):
                    raise ValueError(f"Unverified checker or limits: {job['id']}")
                limits = (source.parent / "limits.txt").read_text(encoding="ascii").splitlines()
                if row["limits"] != {key: int(value) for key, value in (line.split("=") for line in limits)}:
                    raise ValueError(f"Raw limits mismatch: {job['id']}")
                seed = manifest.get("viper_hash_seed") if job["checker"] == "Viper" else None
                if row["limits"].get("viper_hash_seed") != seed:
                    raise ValueError(f"Viper hash seed mismatch: {job['id']}")
                usage = (source.parent / "usage.txt").read_text(encoding="ascii").splitlines()
                raw = {key: int(value) for key, value in (line.split("=") for line in usage)}
                if (row["peak_cgroup_bytes"] != raw.get("peak_bytes")
                        or row.get("cpu_ms") != raw.get("cpu_ms") or raw.get("oom_kill", 0)):
                    raise ValueError(f"Raw cgroup usage mismatch: {job['id']}")
        else:
            row = {**job, "status": "missing", "limits_verified": False, "detail": "Measurement missing",
                   "wall_ms": None, "checker_ms": None, "peak_cgroup_bytes": None, "stages_ms": {},
                   "history_sha256": case["sha256"]}
        if case.get("capture_error"):
            row.update(status="not_scheduled", detail=case["capture_error"])
        point = parameters.get(case["id"], {})
        requested = point["sessions"] * point["transactions"] if "sessions" in point and "transactions" in point else None
        row.update(viper_hash_seed=row.get("limits", {}).get("viper_hash_seed"),
                   expected=case["expected"], transactions=case["transactions"], requested=requested,
                   generator=point.get("generator"), sessions=point.get("sessions"),
                   txns_per_session=point.get("transactions"), read_ratio=point.get("readRatio"),
                   distribution=point.get("distribution"), seed=point.get("seed"), keys=point.get("keys"), ops_per_txn=point.get("operations"),
                   db_isolation=case.get("db_isolation"), plan_sha256=case.get("plan_sha256"),
                   record=f"../runs/{job['id']}/measurement.json")
        rows.append(row)
    fingerprints = {}
    for row in rows:
        if row.get("parsed_sha256"):
            fingerprints.setdefault(row["history_sha256"], set()).add(row["parsed_sha256"])
    for row in rows:
        row["input_mismatch"] = len(fingerprints.get(row["history_sha256"], ())) > 1
    return rows


def completed(row):
    return row["status"] in VERDICTS and row["limits_verified"] and not row.get("input_mismatch")
