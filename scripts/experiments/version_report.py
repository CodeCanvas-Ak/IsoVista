"""Verify observed version chains separately from existential checker witnesses."""
import json
from collections import Counter

import version_order as vo
from protocol import CAPABILITIES
from read_changes import load_trace, differences


def reconstruct(index, p):
    reads, writes = index
    chains, evidence = [], []
    for key, writers in enumerate(p.writers, 1):
        records = [writes[key, p.value(key, txn)] for txn in writers]
        records.sort(key=lambda w: w["commit_ns"][1])
        for a, b in zip(records, records[1:]):
            if a["commit_ns"][1] > b["interval_ns"][0]:
                raise ValueError(f"Ambiguous commit order for key {key}")
        chains.append(tuple(w["txn"] for w in records))
        evidence.append([dict(txn=w["txn"], value=w["value"], write_line=w["line"],
                              intermediate=[dict(value=value, line=op["line"])
                                            for (k, value), op in writes.items()
                                            if k == key and op["txn"] == w["txn"] and value != w["value"]],
                              commit_line=w["commit_lines"][1]) for w in records])
    positions = Counter()
    observed = []
    for reader, key, _ in p.reads:
        positions[reader] += 1
        pos = positions[reader] + 1
        read = reads[p.session(reader), reader, pos, key]
        value = read["value"]
        writer = writes[key, value] if value else None
        if writer and p.value(key, writer["txn"]) != value:
            raise ValueError("External read observed an intermediate write")
        observed.append(dict(reader=reader, key=key, op=pos, value=value, read_line=read["line"],
                             source=writer["txn"] if writer else 0, write_line=writer["line"] if writer else None))
    for (_, txn, pos, key), read in sorted(reads.items()):
        if key > len(p.writers) or pos <= positions[txn] + 1:
            continue
        local = [w for (k, _), w in writes.items() if k == key and w["txn"] == txn and w["op"] < pos]
        if not local or max(local, key=lambda w: w["op"])["value"] != read["value"]:
            raise ValueError("Local read did not observe latest write")
        observed.append(dict(reader=txn, key=key, op=pos, value=read["value"], read_line=read["line"],
                             source=txn, write_line=writes[key, read["value"]]["line"]))
    return tuple(chains), evidence, observed


def report(root, inspected):
    _, config, cases, checks = inspected
    target = cases["directed"]
    level = target["db_isolation"]
    spec = CAPABILITIES[config["checkers"][0]]["resolved_isolation"]
    p = vo.parse(json.loads((root / "plans/directed/constraints.json").read_bytes()))
    orders = vo.feasible(p, level)
    cost, sequence, _ = vo.nearest(p, orders[0])
    wanted = ["directed", "serial"] + [f"order-{i}" for i in range(2, len(cases))]
    if list(cases) != wanted:
        raise ValueError("Missing or reordered version cases")
    result = dict(sessions=len(p.sessions), transactions=p.sessions, isolation=level, plan=target["plan_sha256"],
                  specification=spec, **vo.coverage(p, orders), minimum_changed_reads=cost, serial_order=sequence,
                  verdicts={}, cases={})
    baseline = load_trace(root, "directed")
    for name, case in cases.items():
        if (any(case[k] != target[k] for k in ("plan_sha256", "db_isolation", "database_version", "driver_version"))
                or case["evidence"][f"plans/{name}/constraints.json"] !=
                target["evidence"]["plans/directed/constraints.json"]):
            raise ValueError(f"Different version experiment inputs for {name}")
        actual, expected, _ = vo.variant(p, level, name)
        index = load_trace(root, name)
        versions, writes, reads = reconstruct(index, p)
        external = tuple((r["reader"], r["key"], r["source"]) for r in reads if r["reader"] != r["source"])
        if versions != expected or external != actual.reads:
            raise ValueError(f"Unexpected versions or sources for {name}")
        changes = differences(baseline, index)
        if len(changes) != (cost if name == "serial" else 0):
            raise ValueError("Incorrect serial distance or changed target observations")
        predictions = vo.predictions(actual)
        counts = Counter(v[1] for k, v in checks.items() if k[0] == name)
        if counts != {predictions[spec]["expected"]: len(config["checkers"]) * config["repeats"]}:
            raise ValueError(f"Unexpected version verdicts for {name}")
        result["verdicts"][name] = counts
        fixed = {}
        for model in (vo.SI, vo.SER):
            timeline, cycle = vo.solve(actual, versions, model)
            fixed[model] = dict(order=timeline, cycle=cycle, expected="reject" if cycle else "accept")
        result["cases"][name] = dict(history=case["sha256"], versions=versions, writes=writes, reads=reads,
                                     dependencies=list(vo.dependencies(actual, versions)), predictions=predictions,
                                     fixed_order=fixed, changed_reads=changes)
    return result


def session_comparison(left, right):
    """Compare only the directed case, holding operations, versions and checker settings fixed."""
    from reduce import TextHistory
    from verify_delivery import inspect

    def load(root):
        inspected = inspect(root, 2)
        manifest, config, cases, _ = inspected
        data = report(root, inspected)
        case = cases["directed"]
        history = TextHistory((root / case["history"]).read_bytes())
        operations = [(op.kind, op.key, op.value, op.txn) for op in history.operations]
        settings = (manifest["image_id"], manifest["budget"], manifest.get("viper_hash_seed"),
                    config["checkers"], config["repeats"], case["db_isolation"],
                    case["database_version"], case["driver_version"])
        row = data["cases"]["directed"]
        return (operations, settings, row["versions"]), dict(
            sessions=data["transactions"], versions=row["versions"], history=row["history"],
            verdicts=data["verdicts"]["directed"], specification=data["specification"],
            predictions={k: v["expected"] for k, v in row["predictions"].items()})

    first, baseline = load(left)
    second, trial = load(right)
    if first != second or baseline["sessions"] == trial["sessions"]:
        raise ValueError("Expected different sessions with identical operations, versions and settings")
    return dict(baseline=baseline, trial=trial)


if __name__ == "__main__":
    import argparse
    from pathlib import Path

    parser = argparse.ArgumentParser(description="Compare two captures differing only in session grouping")
    parser.add_argument("baseline", type=Path)
    parser.add_argument("trial", type=Path)
    args = parser.parse_args()
    print(json.dumps(session_comparison(args.baseline, args.trial), indent=2))
