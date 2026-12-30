"""Explain changed register reads using only final committed JDBC attempts."""
import argparse
import json
from collections import Counter, defaultdict
from pathlib import Path


def index_trace(events):
    ends = {}
    requests = {}
    operations = []
    for line, event in enumerate(events, 1):
        kind = event["record_type"]
        if kind == "transaction" and event["status"] == "committed":
            ends[event["txn_id"]] = (event["attempt"], event["end_ns"], line)
        elif kind == "commit_request":
            key = event["txn_id"], event["attempt"]
            if key in requests:
                raise ValueError("Duplicate commit request")
            requests[key] = (event["start_ns"], line)
        elif kind == "operation":
            operations.append((line, event))

    reads, writes, first = {}, {}, {}
    for line, event in operations:
        txn = event["txn_id"]
        attempt = event["attempt"]
        if txn not in ends or ends[txn][0] != attempt:
            continue
        start, end = event["start_ns"], event["end_ns"]
        if not 0 <= start <= end <= ends[txn][1]:
            raise ValueError(f"Invalid operation interval at line {line}")
        slot = event["session_id"], txn, event["op_id"], event["key"]
        record = dict(line=line, attempt=attempt, interval_ns=[start, end], value=event["value"])
        if slot[2] == 1:
            first[txn] = dict(line=line, interval_ns=[start, end])
        if event["type"] == "read":
            reads[slot] = dict(record, first_operation=first[txn])
        else:
            version = event["key"], event["value"]
            if version in writes or event["value"] == 0:
                raise ValueError(f"Ambiguous write at line {line}")
            request, request_line = requests.get((txn, attempt), (None, None))
            _, ack, ack_line = ends[txn]
            if request is not None and not end <= request <= ack:
                raise ValueError(f"Invalid commit interval at line {line}")
            writes[version] = dict(record, session=slot[0], txn=txn, op=slot[2],
                                   commit_ns=[request, ack], commit_lines=[request_line, ack_line])
    return reads, writes


def describe(index, slot, versions):
    reads, writes = index
    read = reads.get(slot)
    if read is None:
        return None
    start, end = read["interval_ns"]
    writers = []
    for value in versions:
        if value == 0:
            continue
        writer = writes.get((slot[3], value))
        if writer is None:
            if value == read["value"]:
                raise ValueError(f"No committed source for {slot}")
            continue
        request, ack = writer["commit_ns"]
        if writer["txn"] == slot[1]:
            relation = "own_transaction"
        elif ack < start:
            relation = "ack_before_read"
        elif request is None:
            relation = "unknown"
        elif request > end:
            relation = "request_after_read"
        else:
            relation = "overlap_or_tie"
        writers.append(dict(writer, relation=relation, source=value == read["value"]))
    return dict(read, initial=read["value"] == 0, writers=writers)


def differences(first, second):
    changes = []
    for slot in sorted(first[0].keys() | second[0].keys()):
        values = [index[0].get(slot, {}).get("value") for index in (first, second)]
        if values[0] == values[1]:
            continue
        versions = sorted(value for value in values if value is not None)
        changes.append(dict(session=slot[0], txn=slot[1], op=slot[2], key=slot[3],
                            baseline=describe(first, slot, versions), trial=describe(second, slot, versions)))
    return changes


def load_trace(root, name):
    with (root / "captures" / name / "trace.jsonl").open(encoding="utf-8") as stream:
        return index_trace(map(json.loads, stream))


def compare_cases(root, cases):
    groups = defaultdict(list)
    traces = set()
    for name, case in sorted(cases.items()):
        digest = case["evidence"][f"captures/{name}/trace.jsonl"]
        if digest in traces:
            raise ValueError(f"Repeated trace for {name}")
        traces.add(digest)
        key = (case["plan_sha256"], case["db_isolation"], case["database_version"],
               case["driver_version"], case["evidence"].get(f"plans/{name}/schedule.json"))
        groups[key].append(name)
    pairs = []
    for (plan, isolation, database, driver, schedule), names in groups.items():
        if len(names) < 2:
            continue
        base = names[0]
        reference = load_trace(root, base)
        for name in names[1:]:
            pairs.append(dict(plan=plan, isolation=isolation, database=database, driver=driver,
                              schedule=schedule, baseline=base, trial=name,
                              same_history=cases[base]["sha256"] == cases[name]["sha256"],
                              read_changes=differences(reference, load_trace(root, name))))
    return pairs


def directed_pair(root):
    """Contrast a synthesized schedule with its session-serial control only."""
    from directed import decode, expected
    from protocol import CAPABILITIES
    from verify_delivery import inspect

    _, config, cases, checks = inspect(root, 2)
    if set(cases) != {"directed", "serial"}:
        raise ValueError("Expected a directed and serial pair")
    trial, base = cases["directed"], cases["serial"]
    for field in ("plan_sha256", "db_isolation", "database_version", "driver_version"):
        if trial[field] != base[field]:
            raise ValueError(f"Different {field} in directed pair")
    spec = CAPABILITIES[config["checkers"][0]]["resolved_isolation"]
    verdicts = {}
    for name, case in cases.items():
        folder = root / "plans" / name
        plan = json.loads((folder / "plan.json").read_bytes())
        gates = json.loads((folder / "schedule.json").read_bytes())
        goals, _, serial = decode(plan, gates)
        verdict = expected(goals, case["db_isolation"], spec)
        if serial != (name == "serial") or case["expected"] != ("accept" if serial else verdict):
            raise ValueError(f"Unexpected directed control or expectation: {name}")
        verdicts[name] = Counter(result[1] for key, result in checks.items() if key[0] == name)
    changes = differences(load_trace(root, "serial"), load_trace(root, "directed"))
    if not changes:
        raise ValueError("No changed read in directed pair")
    return dict(plan=trial["plan_sha256"], goals=goals, isolation=trial["db_isolation"], specification=spec,
                database=trial["database_version"], driver=trial["driver_version"],
                baseline="serial", trial="directed", verdicts=verdicts, read_changes=changes)


if __name__ == "__main__":
    from verify_delivery import inspect

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--directed-pair", action="store_true")
    args = parser.parse_args()
    root = args.archive
    result = directed_pair(root) if args.directed_pair else compare_cases(root, inspect(root, 2)[2])
    print(json.dumps(result, indent=2))
