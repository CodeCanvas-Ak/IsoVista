"""Reconstruct register dependencies and verify graph interventions offline."""
import argparse
import json
from collections import Counter
from pathlib import Path

import dependency_graph as graph
from protocol import CAPABILITIES
from read_changes import differences, load_trace
from verify_delivery import inspect


def reconstruct(index, count):
    reads, writes = index
    observed = {}
    evidence = {}
    for (_, reader, _, key), record in reads.items():
        if key == count + 1:
            continue
        writer = writes.get((key, 1))
        if not writer or key in observed or record["value"] not in (0, 1):
            raise ValueError(f"Ambiguous graph read at key {key}")
        txn = writer["txn"]
        observed[key] = graph.Edge("WR", txn, reader) if record["value"] else graph.Edge("RW", reader, txn)
        evidence[key] = dict(read_line=record["line"], write_line=writer["line"], value=record["value"])
    if set(observed) != set(range(1, count + 1)) or len(writes) != count:
        raise ValueError("Incomplete graph observations")
    return tuple(observed[k] for k in sorted(observed)), evidence


def report(root, inspected):
    _, config, cases, checks = inspected
    plan = json.loads((root / "plans/directed/plan.json").read_bytes())
    from version_order import is_versioned
    if is_versioned(plan):
        from version_report import report as version_report
        return version_report(root, inspected)
    n, edges = graph.recover(plan)
    target = cases["directed"]
    level = target["db_isolation"]
    spec = CAPABILITIES[config["checkers"][0]]["resolved_isolation"]
    baseline = load_trace(root, "directed")
    sequence, cost = graph.nearest_serial(n, edges)
    result = dict(sessions=n, isolation=level, specification=spec, plan=target["plan_sha256"],
                  minimum_changed_reads=cost, serial_order=sequence, infeasible=[], verdicts={}, cases={})
    for name, expected, gates in graph.variants(n, edges, level, len(cases) > 2):
        if gates is None:
            result["infeasible"].append(name)
            continue
        case = cases.get(name)
        if not case or any(case[field] != target[field] for field in
                           ("plan_sha256", "db_isolation", "database_version", "driver_version")):
            raise ValueError(f"Missing or incompatible graph case {name}")
        index = load_trace(root, name)
        observed, evidence = reconstruct(index, len(edges))
        proofs = graph.analyze(n, observed)
        if observed != expected or proofs[spec]["expected"] != case["expected"]:
            raise ValueError(f"Graph or verdict mismatch for {name}")
        changes = differences(baseline, index)
        if name == "serial" and len(changes) != cost:
            raise ValueError("Serial control is not optimal")
        if name.startswith("flip-") and [c["key"] for c in changes] != [int(name[5:])]:
            raise ValueError(f"Unexpected changed reads in {name}")
        results = Counter(value[1] for key, value in checks.items() if key[0] == name)
        if results != {case["expected"]: len(config["checkers"]) * config["repeats"]}:
            raise ValueError(f"Missing or unexpected verdicts for {name}")
        result["verdicts"][name] = results
        result["cases"][name] = dict(history=case["sha256"], edges=observed, evidence=evidence,
                                     predictions=proofs, changed_reads=changes)
    if result["cases"].keys() != cases.keys():
        raise ValueError("Unexpected graph cases")
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--html", type=Path, help="new offline HTML report, requires Graphviz dot")
    parser.add_argument("--cross", type=Path, help="verified replay under the other specification")
    args = parser.parse_args()
    inspected = inspect(args.archive, 2)
    result = report(args.archive, inspected)
    confirmed = {result["specification"]: result["verdicts"]}
    if args.cross:
        from cross_spec import replay_config, verify
        spec = replay_config(args.archive, result, *inspected[:3])
        target = CAPABILITIES[spec["checkers"][0]]["resolved_isolation"]
        confirmed[target] = verify(spec, inspect(args.cross, 1))
        result["cross"] = {target: confirmed[target]}
    if args.html:
        from graph_view import render
        html = render(result, confirmed)
        with args.html.open("x", encoding="utf-8") as stream:
            stream.write(html)
    print(json.dumps(result, indent=2))
