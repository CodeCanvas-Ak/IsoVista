"""Compare PolySI cycle candidates across complete PostgreSQL recaptures."""
import argparse
import json
from pathlib import Path

from evidence import load, sha256
from read_changes import differences, load_trace
from reduce import witness_path
from verify_delivery import compare, inspect
from witnesses import evidence


def verified_dot(folder, parsed):
    check = load(folder / "run.json")["checker_results"][0]
    reference = check.get("counterexample_ref")
    fmt = check.get("counterexample_format")
    if fmt == "none" and not reference:
        return None
    if reference != "conflict.dot" or fmt != "dot":
        raise ValueError(f"Unexpected PolySI graph reference in {folder}")
    path = witness_path(folder)
    bug = load(path.with_name("bug.json"))
    expected = dict(checker="PolySI", isolation="SNAPSHOT_ISOLATION", status="reject",
                    counterexample=reference, counterexample_format=fmt, history_sha256=parsed)
    if any(bug.get(key) != value for key, value in expected.items()):
        raise ValueError(f"Counterexample metadata mismatch in {folder}")
    if sha256(path.with_name("bug_hist.txt")) != parsed:
        raise ValueError(f"Counterexample history mismatch in {folder}")
    return evidence(path)


def observation(root, archive, name):
    manifest, _, cases, checks = archive
    case = cases[name]
    samples = []
    for job in manifest["jobs"]:
        if job["checker"] != "PolySI" or job["case"] != name:
            continue
        parsed, verdict = checks[name, "PolySI", job["repeat"]]
        sample = dict(job=job["id"], verdict=verdict)
        if verdict == "reject":
            folder = root / "runs" / job["id"] / "run_check"
            dot = verified_dot(folder, parsed)
            if dot is not None:
                sample["dot"] = dot
        samples.append(sample)
    if not samples or len({sample["verdict"] for sample in samples}) != 1:
        raise ValueError(f"Missing or inconsistent PolySI checks: {name}")
    candidates = {sample.get("dot", {}).get("candidate") for sample in samples}
    return dict(archive=str(root), history=case["sha256"], reads=case.get("reads"),
                trace=case["evidence"][f"captures/{name}/trace.jsonl"],
                verdict=samples[0]["verdict"], samples=samples,
                candidate=candidates.pop() if len(candidates) == 1 else None)


def summarize(baseline, trials):
    traces = {baseline["trace"], *(trial["trace"] for trial in trials)}
    if len(traces) != len(trials) + 1:
        raise ValueError("Repeated capture trace")
    rejects = [trial for trial in trials if trial["verdict"] == "reject"]
    candidate = baseline["candidate"]
    return dict(baseline=baseline, trials=trials, captures=len(trials), rejects=len(rejects),
                same_history=sum(trial["history"] == baseline["history"] for trial in trials),
                unresolved_rejects=sum(not trial["candidate"] for trial in rejects),
                same_candidate=sum(trial["candidate"] == candidate for trial in rejects) if candidate else None)


def report(paths):
    archives = [inspect(path, 2) for path in paths]
    original = archives[0]
    for archive in archives[1:]:
        compare(original, archive, True)
    results = {}
    for name, case in original[2].items():
        for archive in archives[1:]:
            for field in ("database_version", "driver_version"):
                if case[field] != archive[2][name][field]:
                    raise ValueError(f"Changed {field}: {name}")
        baseline, *trials = [observation(path, archive, name) for path, archive in zip(paths, archives)]
        reference = None
        for path, trial in zip(paths[1:], trials, strict=True):
            trial["read_changes"] = []
            if trial["history"] != baseline["history"]:
                if reference is None:
                    reference = load_trace(paths[0], name)
                trial["read_changes"] = differences(reference, load_trace(path, name))
        results[name] = dict(plan=case["plan_sha256"], isolation=case["db_isolation"],
                             schedule=case["evidence"].get(f"plans/{name}/schedule.json"),
                             database=case["database_version"], driver=case["driver_version"],
                             **summarize(baseline, trials))
    return results


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("recaptures", type=Path, nargs="+")
    args = parser.parse_args()
    print(json.dumps(report([args.baseline, *args.recaptures]), indent=2))
