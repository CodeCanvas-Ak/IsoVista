"""Prepare fresh runs from a captured SI experiment and verify their evidence offline."""
import argparse
import json
import sys
from pathlib import Path

import yaml

from analyze import collect, completed, load, sha256
from capture import inspect_capture, plan_hashes


def required_evidence(source, name):
    paths = {f"captures/{name}/{file}" for file in ("trace.jsonl", "capture.json", "history.txt")}
    paths.add(f"plans/{name}/plan.json")
    if "schedule" in source:
        paths.update({f"plans/{name}/schedule.json", f"captures/{name}/schedule.json"})
    return paths


def inspect(archive, version):
    manifest = load(archive / "manifest.json")
    if manifest["schema_version"] != version or not manifest.get("config_sha256"):
        raise ValueError(f"Expected a version {version} experiment in {archive}")
    rows = collect(archive, manifest)
    config = yaml.safe_load((archive / "experiment.yaml").read_text(encoding="utf-8"))
    cases = {}
    for source, case in zip(config["cases"], manifest["cases"], strict=True):
        name = case["id"]
        if not name or name in cases or case.get("capture_error"):
            raise ValueError(f"Duplicate or incomplete case: {name}")
        if version == 2:
            if not required_evidence(source, name).issubset(case["evidence"]):
                raise ValueError(f"Missing evidence: {name}")
            plan = archive / "plans" / name
            actual = inspect_capture(source, plan, archive / "captures" / name)
            if any(case.get(k) != v for k, v in actual.items()):
                raise ValueError(f"Capture details changed: {name}")
        cases[name] = case
    checks = {}
    for row in rows:
        key = row["case"], row["checker"], row["repeat"]
        if key in checks or not completed(row) or not row.get("parsed_sha256"):
            raise ValueError(f"Duplicate, missing or inconclusive check: {key}")
        if row["expected"] not in ("unknown", row["status"]):
            raise ValueError(f"Unexpected verdict: {key}")
        checks[key] = row["parsed_sha256"], row["status"]
    if not checks or {key[0] for key in checks} != set(cases):
        raise ValueError("Missing checks")
    return manifest, config, cases, checks


def prepare(archive, output):
    manifest, config, cases, _ = inspect(archive, 2)
    root = Path(__file__).resolve().parents[2]
    if archive.is_relative_to(root):
        archive = archive.relative_to(root)
    output.mkdir(parents=True, exist_ok=False)
    # Use the frozen image ID and inputs, even if the checkout or image tag has moved.
    for mode in ("replay", "recapture"):
        spec = dict(config, image=manifest["image_id"], cases=[], input_sha256={})
        if mode == "replay":
            spec.pop("capture")
            spec["schema_version"] = 1
        for source in config["cases"]:
            name = source["id"]
            if mode == "replay":
                case = dict(id=name, expected=source["expected"], history=(archive / cases[name]["history"]).as_posix())
            else:
                case = source.copy()
                for field in ("plan", "schedule"):
                    if field in case:
                        case[field] = (archive / "plans" / name / (field + ".json")).as_posix()
            spec["input_sha256"][name] = (
                {"history": cases[name]["sha256"]} if mode == "replay" else
                {key: cases[name]["evidence"][f"plans/{name}/{key}.json"]
                 for key in ("plan", "schedule") if key in source})
            spec["cases"].append(case)
        (output / (mode + ".yaml")).write_text(yaml.safe_dump(spec), encoding="utf-8")


def compare(original, other, recapture):
    manifest, _, cases, checks = original
    second, _, observed, results = other
    for field in ("image_id", "budget", "viper_hash_seed", "capabilities"):
        if manifest.get(field) != second.get(field):
            raise ValueError(f"Different {field}")
    if cases.keys() != observed.keys() or checks.keys() != results.keys():
        raise ValueError("Different cases or checker schedule")
    for name, case in cases.items():
        new = observed[name]
        if case["expected"] != new["expected"]:
            raise ValueError(f"Different expectation: {name}")
        if recapture:
            schedule = f"plans/{name}/schedule.json"
            if (case["plan_sha256"] != new["plan_sha256"] or case["db_isolation"] != new["db_isolation"]
                    or case.get("reads") != new.get("reads")
                    or case["evidence"].get(schedule) != new["evidence"].get(schedule)):
                raise ValueError(f"Different plan, schedule or isolation: {name}")
        elif case["sha256"] != new["sha256"]:
            raise ValueError(f"Different replay input: {name}")
    for key, result in checks.items():
        # A new interleaving may produce a different history on a free-running plan.
        if cases[key[0]]["sha256"] == observed[key[0]]["sha256"] and result != results[key]:
            raise ValueError(f"Parsed history or verdict changed: {key}")
    return [name for name in cases if cases[name]["sha256"] != observed[name]["sha256"]]


def recover(archive, output):
    """Prepare separate replay and recapture inputs without touching interrupted work."""
    from run import archive_lock, load_config, write_json
    from capture import verify_sources

    archive, output = archive.resolve(), output.resolve()
    if output.is_relative_to(archive) or not (archive / ".lock").is_file():
        raise ValueError("Expected a separate output and an existing capture archive")
    with archive_lock(archive):
        journal = archive / "checkpoints"
        if ((archive / "manifest.json").exists() or not (journal / "_index.json").is_file()
                or any((archive / "runs").iterdir())):
            raise ValueError("Recovery requires an interrupted capture with checkpoints")
        index = load(journal / "_index.json")
        path = archive / "experiment.yaml"
        if sha256(path) != index["config_sha256"]:
            raise ValueError("Changed capture configuration")
        config = load_config(path, frozen=True)
        if config["schema_version"] != 2 or index["plans"] != plan_hashes(config, archive):
            raise ValueError("Changed frozen plans")
        replay = dict(config, schema_version=1, image=index["image_id"], cases=[], input_sha256={})
        replay.pop("capture")
        remaining = dict(config, image=index["image_id"], cases=[], input_sha256={})
        state = {}
        attempted = []
        for source in config["cases"]:
            name = source["id"]
            record = journal / (name + ".json")
            case = load(record) if record.is_file() else None
            started = case == {"id": name, "state": "started"}
            if record.is_file() and (not isinstance(case, dict) or case.get("id") != name
                                     or ("state" in case and not started)):
                raise ValueError(f"Invalid checkpoint for {name}")
            if case is None or started or "capture_error" in case:
                state[name] = "failed" if case is not None and not started else "unsealed"
                remaining["input_sha256"][name] = index["plans"][name]
                if (case is not None or (archive / "captures" / name).exists()
                        or (archive / "inputs" / (name + ".txt")).exists()):
                    attempted.append(name)
                remaining["cases"].append(source)
                continue
            if set(case["evidence"]) != required_evidence(source, name):
                raise ValueError(f"Unexpected evidence for {name}")
            verify_sources({"cases": [source]}, archive, archive, [case])
            history = archive / "inputs" / (name + ".txt")
            if sha256(history) != case["sha256"]:
                raise ValueError(f"Changed frozen history for {name}")
            state[name] = "verified"
            replay["input_sha256"][name] = {"history": case["sha256"]}
            replay["cases"].append(dict(id=name, expected=source["expected"], history=history.as_posix()))
        output.mkdir(parents=True, exist_ok=False)
        for filename, spec in (("replay", replay), ("remaining", remaining)):
            if spec["cases"]:
                (output / (filename + ".yaml")).write_text(yaml.safe_dump(spec), encoding="utf-8")
        write_json(output / "recovery.json", dict(archive=archive.as_posix(), image=index["image_id"],
                                                  cases=state, possibly_executed=attempted))
        if attempted:
            print("Database work may still be running or committed for: " + ", ".join(attempted)
                  + ". Check the original instance and use a fresh disposable database for remaining.yaml.",
                  file=sys.stderr)
        print(json.dumps(state, indent=2))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    modes = parser.add_mutually_exclusive_group(required=True)
    modes.add_argument("--recover", type=Path, metavar="NEW_DIRECTORY")
    modes.add_argument("--prepare", type=Path, metavar="NEW_DIRECTORY")
    modes.add_argument("--verify", type=Path, nargs=2, metavar=("REPLAY", "RECAPTURE"))
    args = parser.parse_args()
    archive = args.archive.resolve()
    if args.recover:
        recover(archive, args.recover)
        return
    if args.prepare:
        prepare(archive, args.prepare)
        return
    replay, recapture = (path.resolve() for path in args.verify)
    if len({archive, replay, recapture}) != 3:
        parser.error("Expected three distinct archives")
    original = inspect(archive, 2)
    compare(original, inspect(replay, 1), False)
    changed = compare(original, inspect(recapture, 2), True)
    print(f"Verified {len(original[2])} cases and {len(original[3])} checks per archive.")
    print("Changed histories on recapture:", ", ".join(changed) or "none")


if __name__ == "__main__":
    main()
