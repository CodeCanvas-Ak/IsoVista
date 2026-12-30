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


def ring_changes(plan, trial, controls):
    """Locate the unique changed read and its committed writer for every cut."""
    width = len(plan["sessions"])
    changes = []
    for writer in range(1, width + 1):
        reader = writer % width + 1
        key = plan["sessions"][writer - 1]["transactions"][0]["operations"][1]["key"]
        name = f"cut-{writer}"
        delta = differences(trial, controls[name])
        if len(delta) != 1:
            raise ValueError(f"Expected exactly one changed read in {name}")
        item = delta[0]
        before, after = item["baseline"], item["trial"]
        if ((item["session"], item["txn"], item["op"], item["key"]) != (reader, reader, 1, key)
                or not before or not after or before["value"] != 0 or after["value"] != 1
                or len(after["writers"]) != 1 or after["writers"][0]["txn"] != writer):
            raise ValueError(f"Wrong read source in {name}")
        changes.append(dict(baseline="directed", trial=name, writer=writer, reader=reader, change=item))
    return changes


def directed_pair(root):
    """Contrast a synthesized schedule with its serial and optional one-edge controls."""
    from directed import identify, expected
    from protocol import CAPABILITIES
    from verify_delivery import inspect

    _, config, cases, checks = inspect(root, 2)
    if not {"directed", "serial"} <= cases.keys():
        raise ValueError("Expected a directed and serial pair")
    base = cases["serial"]
    trial = cases["directed"]
    for field in ("plan_sha256", "db_isolation", "database_version", "driver_version"):
        if any(case[field] != base[field] for case in cases.values()):
            raise ValueError(f"Different {field} in directed pair")
    spec = CAPABILITIES[config["checkers"][0]]["resolved_isolation"]
    verdicts = {}
    for name, case in cases.items():
        folder = root / "plans" / name
        plan = json.loads((folder / "plan.json").read_bytes())
        gates = json.loads((folder / "schedule.json").read_bytes())
        goals, _, role = identify(plan, gates)
        verdict = expected(goals, case["db_isolation"], spec)
        if role != name or case["expected"] != (verdict if role == "directed" else "accept"):
            raise ValueError(f"Unexpected directed control or expectation: {name}")
        verdicts[name] = Counter(result[1] for key, result in checks.items() if key[0] == name)
    width = len(plan["sessions"])
    cuts = cases.keys() - {"directed", "serial"}
    if cuts and cuts != {f"cut-{i}" for i in range(1, width + 1)}:
        raise ValueError("Incomplete ring controls")
    target = load_trace(root, "directed")
    changes = differences(load_trace(root, "serial"), target)
    if not changes:
        raise ValueError("No changed read in directed pair")
    result = dict(plan=trial["plan_sha256"], goals=goals, sessions=width,
                  isolation=trial["db_isolation"], specification=spec,
                  database=trial["database_version"], driver=trial["driver_version"],
                  baseline="serial", trial="directed", verdicts=verdicts, read_changes=changes)
    if cuts:
        result["ring_controls"] = ring_changes(plan, target, {name: load_trace(root, name) for name in cuts})
    return result


if __name__ == "__main__":
    from verify_delivery import inspect

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--directed-pair", action="store_true")
    args = parser.parse_args()
    root = args.archive
    result = directed_pair(root) if args.directed_pair else compare_cases(root, inspect(root, 2)[2])
    print(json.dumps(result, indent=2))
