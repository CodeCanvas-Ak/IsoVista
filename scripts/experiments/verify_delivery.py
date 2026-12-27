"""Prepare fresh runs from a captured SI experiment and verify their evidence offline."""
import argparse
from pathlib import Path

import yaml

from analyze import collect, completed, load
from capture import inspect_capture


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
            required = {f"captures/{name}/{file}" for file in ("trace.jsonl", "capture.json", "history.txt")}
            if "schedule" in source:
                required.update({f"plans/{name}/schedule.json", f"captures/{name}/schedule.json"})
            if not required.issubset(case["evidence"]):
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
        spec = dict(config, image=manifest["image_id"], cases=[])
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    modes = parser.add_mutually_exclusive_group(required=True)
    modes.add_argument("--prepare", type=Path, metavar="NEW_DIRECTORY")
    modes.add_argument("--verify", type=Path, nargs=2, metavar=("REPLAY", "RECAPTURE"))
    args = parser.parse_args()
    archive = args.archive.resolve()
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
