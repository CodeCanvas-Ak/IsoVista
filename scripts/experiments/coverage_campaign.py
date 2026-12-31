"""Run bounded, feedback-driven register captures, or audit every decision offline."""
import argparse
import json
from pathlib import Path

import yaml

import directed
from evidence import load, sha256
from capture import ISOLATIONS
from protocol import CAPABILITIES
from register_coverage import FEATURES, generated_candidates, report, select, summarize
from run import ROOT, positive, run, write_json
from sweep import generate, normalize, verify_generated
from verify_delivery import inspect

RC = directed.RC
BATCH = 32


def strategy(missing, target, retry, synthesize=False):
    """Prefer a controlled observation when the target supports it."""
    gaps = set(missing)
    if synthesize:
        goals = gaps.intersection(directed.BEHAVIOURS)
        if target != RC:
            goals.discard("changed_reread")
        if goals:
            return "directed", sorted(goals)
    reread = {"initial_read", "own_write_read"}
    reread.update(("changed_reread", "other_session_read") if target == RC else ("stable_reread",))
    if gaps & reread:
        return "repeat-read", sorted(gaps & reread)
    if target == RC:
        serial = gaps & {"multi_session_write", "other_session_read", "initial_read"}
        if serial:
            return "serial-update", sorted(serial)
    if gaps & {"same_session_read", "stable_reread", "multi_session_write"}:
        return "locality", []
    if retry and "retry" in gaps:
        return "contention", []
    return None, []


def choose(directory, mode, adds, missing, seen, image, seed, audit, width=2):
    if mode == "directed":
        files = directed.materialize(directory / "synthesis", adds, seed, audit, width)
        return dict(plan=files["plan_sha256"], candidate=files["plan"], adds=adds,
                    schedule=files["schedule"], schedule_sha256=files["schedule_sha256"])
    if mode in ("repeat-read", "serial-update"):
        plan_name = "shared-update" if mode == "serial-update" else mode
        plan = Path("examples/plans") / (plan_name + ".json")
        schedule = plan.with_name(mode + ".schedule.json")
        return dict(plan=sha256(ROOT / plan), candidate=plan.as_posix(), adds=adds,
                    schedule=schedule.as_posix(), schedule_sha256=sha256(ROOT / schedule))
    contention = mode == "contention"
    point = normalize(dict(sessions=2, txns_per_session=1 if contention else 2,
                           ops_per_txn=8 if contention else 4, key_space=2 if contention else 4,
                           read_ratio=0.5, distribution="uniform", seed=seed))
    pool = directory / "pool"
    if not audit:
        generate(pool, point, image, histories=BATCH)
    generated = pool / "generated"
    records = (generated / "manifest.jsonl").read_text(encoding="utf-8").splitlines()
    if len(records) != BATCH:
        raise ValueError("Incomplete candidate batch")
    for i, line in enumerate(records, 1):
        verify_generated(point, generated / f"point-1-history-{i}.json", json.loads(line), index=i)
    rows = list(generated_candidates(generated, seen, probe_retry=contention))
    picks = select(rows, missing, distinct_plans=True)
    return picks[0] if picks else None


def experiment(template, image, target, mode, pick):
    case = dict(id=mode, db_isolation=target, plan=pick["candidate"], expected="unknown")
    pins = {"plan": pick["plan"]}
    if "schedule" in pick:
        if mode == "directed":
            spec = CAPABILITIES[template["checkers"][0]]["resolved_isolation"]
            verdict = directed.expected(pick["adds"], target, spec)
        else:
            verdict = ISOLATIONS[target][2] if mode == "repeat-read" else "accept"
        case.update(schedule=pick["schedule"], expected=verdict)
        pins["schedule"] = pick["schedule_sha256"]
    return dict(template, image=image, cases=[case], input_sha256={mode: pins})


def record(path, value, audit):
    if audit:
        if load(path) != value:
            raise ValueError(f"Campaign evidence changed: {path}")
    else:
        write_json(path, value)


def campaign(baseline, target, output, rounds, seed=43, retry=False, *, audit=False, synthesize=False,
             width=2):
    directed.validate_width(width)
    if width != 2 and not synthesize:
        raise ValueError("Custom session count requires --directed")
    if not positive(rounds) or type(seed) is not int or not -2**63 <= seed <= seed + rounds - 1 < 2**63:
        raise ValueError("Expected positive rounds and signed 64-bit seeds")
    baseline, output = baseline.resolve(), output.resolve()
    if output.is_relative_to(baseline):
        raise ValueError("Keep campaign results outside the baseline")
    groups = report([baseline])
    if target not in groups:
        raise ValueError("Missing target baseline")
    manifest, template, _, _ = inspect(baseline, 2)
    image = manifest["image_id"]
    if not audit:
        output.mkdir(parents=True, exist_ok=False)
    before = groups[target]["missing"]
    rows = list(groups[target]["observations"])
    traces = {row["trace"] for group in groups.values() for row in group["observations"]}
    settings = dict(baseline=str(baseline), manifest_sha256=sha256(baseline / "manifest.json"),
                    target=target, rounds=rounds, seed=seed, retry=retry)
    if synthesize:
        settings["directed"] = True
        if width != 2:
            settings["directed_sessions"] = width
    record(output / "campaign.json", settings, audit)
    steps = []
    stop = "round_limit"
    directories = set()
    for number in range(1, rounds + 1):
        missing = summarize(rows)["missing"]
        mode, adds = strategy(missing, target, retry, synthesize)
        if not mode:
            stop = "no_supported_gap" if missing else "complete"
            break
        directory = output / f"round-{number}"
        directories.add(directory)
        if not audit:
            directory.mkdir()
        seen = {row["plan"] for row in rows if not row["scheduled"]}
        pick = choose(directory, mode, adds, missing, seen, image, seed + number - 1, audit, width)
        decision = dict(mode=mode, missing=missing, pick=pick)
        record(directory / "selection.json", decision, audit)
        if not pick:
            stop = "no_candidate"
            break
        spec = experiment(template, image, target, mode, pick)
        path, archive = directory / "experiment.yaml", directory / "experiment"
        if not audit:
            path.write_text(yaml.safe_dump(spec), encoding="utf-8")
            if run(path, archive, False):
                raise ValueError(f"Inconclusive round {number}. Preserve {archive}")
        if (yaml.safe_load(path.read_text(encoding="utf-8")) != spec
                or sha256(path) != sha256(archive / "experiment.yaml")
                or load(archive / "manifest.json")["image_id"] != image):
            raise ValueError(f"Changed experiment in round {number}")
        row, = report([archive])[target]["observations"]
        if row["trace"] in traces or row["plan"] != pick["plan"]:
            raise ValueError("Repeated trace or changed campaign plan")
        traces.add(row["trace"])
        rows.append(row)
        gained = sorted(key for key in missing if row["events"][key])
        if mode == "directed" and set(adds) - set(gained):
            raise ValueError(f"Unconfirmed directed goals in round {number}")
        step = dict(round=number, mode=mode, gained=gained, missed=sorted(set(pick["adds"]) - set(gained)),
                    trace=row["trace"], plan=row["plan"], history=row["history"], verdicts=row["verdicts"],
                    events=row["events"], database=row["database"], driver=row["driver"])
        steps.append(step)
        record(directory / "observed.json", step, audit)
        if not audit:
            print(f"Round {number} {mode}: gained {gained}", flush=True)
    if set(output.glob("round-*")) != directories:
        raise ValueError("Unexpected campaign round")
    after = summarize(rows)["missing"]
    summary = dict(initial=len(FEATURES) - len(before), covered=len(FEATURES) - len(after),
                   total=len(FEATURES), missing=after, stop="complete" if not after else stop, steps=steps)
    record(output / "coverage.json", summary, audit)
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("--target", required=True, choices=ISOLATIONS)
    parser.add_argument("--rounds", required=True, type=int, help="maximum new database captures")
    parser.add_argument("--seed", type=int, default=43)
    parser.add_argument("--probe-retry", action="store_true")
    parser.add_argument("--directed-sessions", type=int, default=2)
    parser.add_argument("--directed", action="store_true", help="synthesize deterministic goals in one round")
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument("--output", type=Path)
    action.add_argument("--verify", type=Path, help="recompute selections and gains without Docker or JDBC")
    args = parser.parse_args()
    result = campaign(args.baseline, args.target, args.output or args.verify, args.rounds,
                      args.seed, args.probe_retry, audit=bool(args.verify),
                      synthesize=args.directed, width=args.directed_sessions)
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
