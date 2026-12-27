"""Measure observable register behaviours in verified PostgreSQL archives."""
import argparse
import json
from collections import Counter, defaultdict
from pathlib import Path

import yaml

from capture import ISOLATIONS
from reduce import TextHistory
from verify_delivery import inspect


FEATURES = ("initial_read", "own_write_read", "same_session_read", "other_session_read",
            "stable_reread", "changed_reread", "multi_session_write", "retry", "final_abort")


def count_events(history, trace):
    counts = Counter()
    writers = defaultdict(set)
    last_read = {}
    for index, op in enumerate(history.operations):
        if op.txn == 0:
            continue
        slot = op.txn, op.key
        if op.kind == b"w":
            writers[op.key].add(op.session)
            last_read.pop(slot, None)
            continue
        source = history.operations[history.sources[index]]
        if source.txn == 0:
            counts["initial_read"] += 1
        elif source.txn == op.txn:
            counts["own_write_read"] += 1
        elif source.session == op.session:
            counts["same_session_read"] += 1
        else:
            counts["other_session_read"] += 1
        if slot in last_read:
            counts["stable_reread" if last_read[slot] == op.value else "changed_reread"] += 1
        last_read[slot] = op.value
    counts["multi_session_write"] = sum(len(sessions) > 1 for sessions in writers.values())
    outcomes = {}
    for event in trace:
        if event["record_type"] == "transaction":
            outcomes[event["txn_id"]] = event["status"]
            if event["attempt"] > 0:
                counts["retry"] += 1
    counts["final_abort"] = sum(status == "aborted" for status in outcomes.values())
    return {feature: counts[feature] for feature in FEATURES}


def select(rows, goals, *, distinct_plans=False):
    remaining = set(goals)
    examples = []
    while remaining and rows:
        def gain(row):
            return {feature for feature in remaining if row["events"][feature]}
        best = max(rows, key=lambda row: len(gain(row)))
        added = gain(best)
        if not added:
            break
        examples.append(dict(archive=best["archive"], case=best["case"], plan=best["plan"], adds=sorted(added)))
        remaining -= added
        if distinct_plans:
            rows = [row for row in rows if row["plan"] != best["plan"]]
    return examples


def summarize(rows):
    hits = {feature: sum(row["events"][feature] > 0 for row in rows) for feature in FEATURES}
    examples = select(rows, [feature for feature in FEATURES if hits[feature]])
    return dict(captures=len(rows), hits=hits, missing=[key for key in FEATURES if not hits[key]],
                examples=examples, observations=rows)


def report(paths):
    traces = set()
    groups = defaultdict(list)
    for root in sorted(paths):
        _, _, cases, _ = inspect(root, 2)
        for name, case in sorted(cases.items()):
            digest = case["evidence"][f"captures/{name}/trace.jsonl"]
            if digest in traces:
                raise ValueError(f"Repeated capture trace: {name}")
            traces.add(digest)
            history = TextHistory((root / case["history"]).read_bytes())
            with (root / "captures" / name / "trace.jsonl").open(encoding="utf-8") as stream:
                counts = count_events(history, map(json.loads, stream))
            groups[case["db_isolation"]].append(dict(archive=str(root), case=name, trace=digest,
                plan=case["plan_sha256"], history=case["sha256"], database=case["database_version"],
                scheduled=f"plans/{name}/schedule.json" in case["evidence"],
                driver=case["driver_version"], events=counts))
    return {isolation: summarize(rows) for isolation, rows in groups.items()}


def propose(results, target):
    if target not in results:
        raise ValueError("Missing target baseline")
    baseline = results[target]
    seen = {row["plan"] for row in baseline["observations"] if not row["scheduled"]}
    candidates = [row for level, group in results.items() if level != target
                  for row in group["observations"] if not row["scheduled"] and row["plan"] not in seen]
    picks = select(candidates, baseline["missing"], distinct_plans=True)
    if not picks:
        raise ValueError("No untried free-running plan covers a gap")
    template = Path(baseline["observations"][0]["archive"])
    manifest, config, _, _ = inspect(template, 2)
    config.update(image=manifest["image_id"], cases=[])
    for index, pick in enumerate(picks, 1):
        path = Path(pick["archive"]) / "plans" / pick["case"] / "plan.json"
        config["cases"].append(dict(id=f"probe-{index}", plan=path.as_posix(),
                                    expected="unknown", db_isolation=target))
    return config, dict(template=str(template), target=target, missing=baseline["missing"], picks=picks)


def evaluate(results, target, output):
    config, selection = propose(results, target)
    if yaml.safe_load((output / "experiment.yaml").read_text(encoding="utf-8")) != config:
        raise ValueError("Different probe configuration")
    observations = report([output])[target]["observations"]
    observed = {row["case"]: row for row in observations}
    previous = {row["trace"] for group in results.values() for row in group["observations"]}
    missing = set(selection["missing"])
    gained = set()
    for case, pick in zip(config["cases"], selection["picks"], strict=True):
        row = observed[case["id"]]
        if row["plan"] != pick["plan"] or row["trace"] in previous:
            raise ValueError("Changed probe plan or reused trace")
        hits = {name for name in missing if row["events"][name]}
        gained.update(hits)
        pick.update(probe=row, observed=sorted(hits), missed=sorted(set(pick["adds"]) - hits))
    return dict(selection, gained=sorted(gained), remaining=sorted(missing - gained))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archives", type=Path, nargs="+")
    parser.add_argument("--target", choices=ISOLATIONS)
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--prepare", type=Path)
    action.add_argument("--evaluate", type=Path)
    args = parser.parse_args()
    if bool(args.target) != bool(args.prepare or args.evaluate):
        parser.error("Pair --target with --prepare or --evaluate")
    results = report(args.archives)
    if args.prepare:
        config, selection = propose(results, args.target)
        args.prepare.mkdir(parents=True, exist_ok=False)
        (args.prepare / "experiment.yaml").write_text(yaml.safe_dump(config), encoding="utf-8")
        (args.prepare / "selection.json").write_text(json.dumps(selection, indent=2), encoding="utf-8")
    elif args.evaluate:
        print(json.dumps(evaluate(results, args.target, args.evaluate), indent=2))
    else:
        print(json.dumps(results, indent=2))
