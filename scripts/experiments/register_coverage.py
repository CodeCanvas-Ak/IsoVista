"""Measure observable register behaviours in verified PostgreSQL archives."""
import argparse
import hashlib
import json
import re
from collections import Counter, defaultdict
from pathlib import Path

import yaml

from capture import ISOLATIONS
from reduce import TextHistory
from verify_delivery import inspect


FEATURES = ("initial_read", "own_write_read", "same_session_read", "other_session_read",
            "stable_reread", "changed_reread", "multi_session_write", "retry", "final_abort")


def attempt_sites(trace):
    """Attach outstanding requests and reciprocal write evidence to attempt ends."""
    writes = defaultdict(dict)
    owners = {}
    rolled_back = {}
    requests = {}
    for line, event in enumerate(trace, 1):
        kind = event["record_type"]
        if kind == "session":
            continue
        tid = event["txn_id"]
        if kind == "operation":
            requests.pop(tid, None)
            if event["type"] == "write":
                key = event["key"]
                writes[tid].setdefault(key, (line, event["end_ns"]))
                owners[key] = tid
        elif kind == "commit_request":
            requests[tid] = dict(line=line, stage="commit")
        elif kind == "request":
            key = event["key"]
            site = dict(line=line, stage=event["type"], start_ns=event["start_ns"], key=key, op_id=event["op_id"])
            requests[tid] = site
            other = owners.get(key)
            peer = requests.get(other)
            if (event["type"] != "write" or other == tid or not peer
                    or peer["stage"] != "write" or peer["key"] == key
                    or peer["key"] not in writes[tid]):
                continue
            # Both earlier writes must precede the opposing requests. Trace order
            # alone can be misleading when sessions wait to append their events.
            own_line, own_end = writes[tid][peer["key"]]
            peer_line, peer_end = writes[other][key]
            if max(own_end, peer_end) >= min(event["start_ns"], peer["start_ns"]):
                continue
            site["write_line"], peer["write_line"] = own_line, peer_line
            for source, target, owner, prior in ((site, peer, other, peer_line),
                                                  (peer, site, tid, own_line)):
                source["opposing_request"] = dict(txn_id=owner, key=target["key"],
                                                  line=target["line"], write_line=prior)
        elif kind == "rollback":
            rolled_back[tid] = requests.pop(tid, None)
        elif kind == "transaction":
            for key in writes.pop(tid, {}):
                if owners.get(key) == tid:
                    del owners[key]
            site = rolled_back.pop(tid, None) or requests.pop(tid, None)
            if site:
                site.pop("start_ns", None)
            yield event, site


def abort_evidence(trace):
    """Attribute each retry to its preceding aborted attempt in a verified trace."""
    pending = {}
    for event, site in attempt_sites(trace):
        tid = event["txn_id"]
        if tid in pending:
            yield dict(pending.pop(tid), outcome="retry")
        if event["status"] == "aborted":
            pending[tid] = dict(txn_id=tid, attempt=event["attempt"], outstanding=site,
                                sql_state=event.get("sql_state") or "unknown")
    for row in pending.values():
        yield dict(row, outcome="final_abort")


def shared_predecessors(history):
    """Group cross-session updates by the exact version read before the first write."""
    groups = defaultdict(list)
    for tid, indices in history.transactions.items():
        if tid == 0:
            continue
        reads = defaultdict(dict)
        written = set()
        for index in indices:
            op = history.operations[index]
            if op.key in written:
                continue
            if op.kind == b"r":
                reads[op.key][history.sources[index]] = index
            else:
                written.add(op.key)
                for source, read in reads.get(op.key, {}).items():
                    groups[source].append(dict(session=op.session, txn=tid, read_line=read + 1,
                                               first_write_line=index + 1))
    evidence = []
    for source, updates in groups.items():
        if len({update["session"] for update in updates}) < 2:
            continue
        version = history.operations[source]
        evidence.append(dict(key=version.key, value=version.value, source_txn=version.txn,
                             source_line=source + 1, updates=updates))
    return evidence


def count_events(history, trace, *, evidence=None):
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
    for abort in abort_evidence(trace):
        counts[abort["outcome"]] += 1
        if evidence is not None:
            evidence.append(abort)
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
        source = ({"candidate": best["candidate"]} if "candidate" in best
                  else {"archive": best["archive"], "case": best["case"]})
        if "retry" in added and "opposing_writes" in best:
            source["opposing_writes"] = best["opposing_writes"]
        examples.append(dict(source, plan=best["plan"], adds=sorted(added)))
        remaining -= added
        if distinct_plans:
            rows = [row for row in rows if row["plan"] != best["plan"]]
    return examples


def summarize(rows):
    hits = {feature: sum(row["events"][feature] > 0 for row in rows) for feature in FEATURES}
    examples = select(rows, [feature for feature in FEATURES if hits[feature]])
    states = {key: dict(Counter(item["sql_state"] for row in rows for item in row.get("aborts", [])
                                if item["outcome"] == key)) for key in ("retry", "final_abort")}
    return dict(by_sql_state=states, captures=len(rows), hits=hits, missing=[key for key in FEATURES if not hits[key]],
                examples=examples, observations=rows)


def report(paths):
    traces = set()
    groups = defaultdict(list)
    for root in sorted(paths):
        _, _, cases, checks = inspect(root, 2)
        verdicts = defaultdict(lambda: defaultdict(Counter))
        for (case_id, checker, _), (_, verdict) in checks.items():
            verdicts[case_id][checker][verdict] += 1
        for name, case in sorted(cases.items()):
            digest = case["evidence"][f"captures/{name}/trace.jsonl"]
            if digest in traces:
                raise ValueError(f"Repeated capture trace: {name}")
            traces.add(digest)
            history = TextHistory((root / case["history"]).read_bytes())
            with (root / "captures" / name / "trace.jsonl").open(encoding="utf-8") as stream:
                aborts = []
                counts = count_events(history, map(json.loads, stream), evidence=aborts)
            groups[case["db_isolation"]].append(dict(archive=str(root), case=name, trace=digest,
                plan=case["plan_sha256"], history=case["sha256"], database=case["database_version"],
                scheduled=f"plans/{name}/schedule.json" in case["evidence"],
                driver=case["driver_version"], events=counts, aborts=aborts,
                shared_predecessors=shared_predecessors(history), verdicts=verdicts[name]))
    return {isolation: summarize(rows) for isolation, rows in groups.items()}


def predict_features(sessions):
    """Structural opportunities only, assuming commits. Do not predict a race or retry."""
    writers = defaultdict(set)
    for session in sessions:
        for txn in session["transactions"]:
            for op in txn["operations"]:
                if op["type"] == "WRITE":
                    writers[op["key"]].add(session["id"])
                elif op["type"] != "READ":
                    raise ValueError("Expected register reads and writes")
    features = set()
    if any(len(ids) > 1 for ids in writers.values()):
        features.add("multi_session_write")
    for session in sessions:
        prior = set()
        for txn in session["transactions"]:
            local, read = set(), set()
            for op in txn["operations"]:
                key = op["key"]
                if op["type"] == "WRITE":
                    local.add(key)
                    read.discard(key)
                    continue
                if key in local:
                    features.add("own_write_read")
                elif writers[key] - {session["id"]}:
                    continue  # another writer can change the source
                elif key in prior:
                    features.add("same_session_read")
                else:
                    features.add("initial_read")
                if key in read:
                    features.add("stable_reread")
                read.add(key)
            prior.update(local)
    return features


def opposing_writes(sessions):
    """Find two shared keys acquired in reverse order by different sessions."""
    previous = {}
    for session in sessions:
        for txn in session["transactions"]:
            order = dict.fromkeys(op["key"] for op in txn["operations"] if op["type"] == "WRITE")
            for sid, transactions in previous.items():
                if sid == session["id"]:
                    continue
                for tid, positions in transactions:
                    last = None
                    for key in order:
                        if key not in positions:
                            continue
                        if last is not None and positions[key] < positions[last]:
                            return dict(transactions=[tid, txn["id"]], keys=[key, last])
                        last = key
            previous.setdefault(session["id"], []).append(
                (txn["id"], {key: i for i, key in enumerate(order)}))


def generated_candidates(directory, seen, probe_retry=False):
    """Read a Java --save-plans batch in manifest order, checking each exact input."""
    for line in (directory / "manifest.jsonl").read_text(encoding="utf-8").splitlines():
        entry = json.loads(line)
        name = entry["file"]
        if not re.fullmatch(r"point-[1-9][0-9]*-history-[1-9][0-9]*\.json", name):
            raise ValueError("Invalid generated plan filename")
        path = directory / name
        if path.is_symlink():
            raise ValueError("Expected a regular generated plan file")
        data = path.read_bytes()
        digest = hashlib.sha256(data).hexdigest()
        if digest != entry["plan_sha256"]:
            raise ValueError(f"Candidate digest mismatch: {name}")
        plan = json.loads(data)
        if (plan.get("version") != 1 or plan.get("template") != "rw-register/v1"
                or (plan.get("generator"), plan["parameters"].get("sampling"))
                not in (("general/v1", None), ("general/v2", "split")) or plan.get("waits") != []
                or plan["instanceId"] != entry["instance_id"] or plan["historyIndex"] != entry["history_index"]
                or plan["parameters"]["seed"] != entry["seed"]):
            raise ValueError(f"Expected a matching general register plan: {name}")
        if digest not in seen:
            features = predict_features(plan["sessions"])
            row = dict(candidate=path.as_posix(), plan=digest,
                       events={key: int(key in features) for key in FEATURES})
            if probe_retry and (pair := opposing_writes(plan["sessions"])):
                row["opposing_writes"] = pair
                row["events"]["retry"] = 1
            yield row


def propose(results, target, pool=None, probe_retry=False):
    if target not in results:
        raise ValueError("Missing target baseline")
    baseline = results[target]
    seen = {row["plan"] for row in baseline["observations"] if not row["scheduled"]}
    if pool is None:
        candidates = [row for level, group in results.items() if level != target
                      for row in group["observations"] if not row["scheduled"] and row["plan"] not in seen]
    else:
        candidates = list(generated_candidates(pool, seen, probe_retry and "retry" in baseline["missing"]))
    picks = select(candidates, baseline["missing"], distinct_plans=True)
    if not picks:
        raise ValueError("No untried free-running plan covers a gap")
    template = Path(baseline["observations"][0]["archive"])
    manifest, config, _, _ = inspect(template, 2)
    config.update(image=manifest["image_id"], cases=[], input_sha256={})
    for index, pick in enumerate(picks, 1):
        path = (Path(pick["candidate"]) if pool is not None else
                Path(pick["archive"]) / "plans" / pick["case"] / "plan.json")
        config["input_sha256"][f"probe-{index}"] = {"plan": pick["plan"]}
        config["cases"].append(dict(id=f"probe-{index}", plan=path.as_posix(),
                                    expected="unknown", db_isolation=target))
    return config, dict(template=str(template), target=target, missing=baseline["missing"], picks=picks)


def evaluate(results, target, output, pool=None, probe_retry=False):
    config, selection = propose(results, target, pool, probe_retry)
    actual = yaml.safe_load((output / "experiment.yaml").read_text(encoding="utf-8"))
    if "input_sha256" not in actual:
        config.pop("input_sha256", None)  # Legacy probes still get the per-plan check below.
    if actual != config:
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
    parser.add_argument("--candidates", type=Path, help="select from a general --save-plans directory")
    parser.add_argument("--probe-retry", action="store_true",
                        help="try reverse write orders for a missing retry without assuming a deadlock")
    action = parser.add_mutually_exclusive_group()
    action.add_argument("--prepare", type=Path)
    action.add_argument("--evaluate", type=Path)
    args = parser.parse_args()
    if bool(args.target) != bool(args.prepare or args.evaluate):
        parser.error("Pair --target with --prepare or --evaluate")
    if args.candidates and not args.target:
        parser.error("--candidates requires --target and --prepare or --evaluate")
    if args.probe_retry and not args.candidates:
        parser.error("--probe-retry requires --candidates")
    results = report(args.archives)
    if args.prepare:
        try:
            config, selection = propose(results, args.target, args.candidates, args.probe_retry)
        except ValueError as error:
            parser.error(str(error))
        args.prepare.mkdir(parents=True, exist_ok=False)
        (args.prepare / "experiment.yaml").write_text(yaml.safe_dump(config), encoding="utf-8")
        (args.prepare / "selection.json").write_text(json.dumps(selection, indent=2), encoding="utf-8")
    elif args.evaluate:
        print(json.dumps(evaluate(results, args.target, args.evaluate, args.candidates, args.probe_retry), indent=2))
    else:
        print(json.dumps(results, indent=2))
