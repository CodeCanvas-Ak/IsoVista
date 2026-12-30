"""Replay a verified directed experiment under the other isolation specification."""
import argparse
import json
from collections import Counter
from pathlib import Path

import yaml

from directed import expected
from protocol import CAPABILITIES
from read_changes import directed_pair
from verify_delivery import inspect


def replay_config(root, report, manifest, config, cases):
    target = ("SNAPSHOT_ISOLATION" if report["specification"] == "SERIALIZABLE" else "SERIALIZABLE")
    checkers = [name for name, entry in CAPABILITIES.items() if entry["resolved_isolation"] == target]

    def verdict(name):
        if "cases" in report:
            return report["cases"][name]["predictions"][target]["expected"]
        return expected(report["goals"], report["isolation"], target) if name == "directed" else "accept"

    return dict(schema_version=1, image=manifest["image_id"], budget=manifest["budget"],
                repeats=config["repeats"], checkers=checkers,
                input_sha256={name: {"history": case["sha256"]} for name, case in cases.items()},
                cases=[dict(id=name, expected=verdict(name),
                            history=(root / case["history"]).as_posix()) for name, case in cases.items()])


def verify(spec, replay):
    manifest, config, cases, checks = replay
    if (manifest["image_id"] != spec["image"] or manifest["budget"] != spec["budget"]
            or config["repeats"] != spec["repeats"] or config["checkers"] != spec["checkers"]
            or cases.keys() != spec["input_sha256"].keys()):
        raise ValueError("Different image, budget, cases or checker schedule")
    expected_jobs = {(name, checker, repeat) for name in cases for checker in spec["checkers"]
                     for repeat in range(1, spec["repeats"] + 1)}
    if checks.keys() != expected_jobs:
        raise ValueError("Missing or extra checker results")
    results = {}
    for entry in spec["cases"]:
        name = entry["id"]
        if (cases[name]["sha256"] != spec["input_sha256"][name]["history"]
                or cases[name]["expected"] != entry["expected"]):
            raise ValueError(f"Different history or expectation for {name}")
        counts = Counter(value[1] for key, value in checks.items() if key[0] == name)
        if counts != {entry["expected"]: len(spec["checkers"]) * spec["repeats"]}:
            raise ValueError(f"Unexpected checker results for {name}")
        results[name] = counts
    return results


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument("--prepare", type=Path, metavar="NEW_YAML")
    action.add_argument("--verify", type=Path, metavar="REPLAY")
    args = parser.parse_args()
    root = args.archive.resolve()
    from dependency_graph import is_graph
    from graph_report import report as graph_report
    inspected = inspect(root, 2)
    manifest, config, cases, _ = inspected
    plan = json.loads((root / "plans/directed/plan.json").read_bytes())
    report = graph_report(root, inspected) if is_graph(plan) else directed_pair(root)
    spec = replay_config(root, report, manifest, config, cases)
    if args.prepare:
        with args.prepare.open("x", encoding="utf-8") as stream:
            yaml.safe_dump(spec, stream)
        return
    results = verify(spec, inspect(args.verify, 1))
    target = CAPABILITIES[spec["checkers"][0]]["resolved_isolation"]
    rows = {name: {"history": case["sha256"], report["specification"]: report["verdicts"][name],
                   target: results[name]} for name, case in cases.items()}
    print(json.dumps(rows, indent=2))


if __name__ == "__main__":
    main()
