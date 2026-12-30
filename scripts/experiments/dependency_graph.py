"""Compile single-writer register dependency graphs into auditable JDBC schedules."""
import argparse
import hashlib
import json
from collections import Counter
from functools import lru_cache
from graphlib import CycleError, TopologicalSorter
from pathlib import Path
from typing import NamedTuple

import yaml

import directed

# Reserve a recipe range distinct from the original nine-bit goal mask.
BASE = 10000
SI = "SNAPSHOT_ISOLATION"
SER = "SERIALIZABLE"


class Edge(NamedTuple):
    kind: str
    source: int
    target: int

    @property
    def reader(self):
        return self.source if self.kind == "RW" else self.target

    @property
    def writer(self):
        return self.target if self.kind == "RW" else self.source

    def flip(self):
        return Edge("WR" if self.kind == "RW" else "RW", self.target, self.source)


def parse(document):
    if not isinstance(document, dict) or set(document) != {"sessions", "edges"}:
        raise ValueError("Expected sessions and edges")
    n, rows = document["sessions"], document["edges"]
    if type(n) is not int or not 2 <= n <= 16 or not isinstance(rows, list) or not 1 <= len(rows) <= 128:
        raise ValueError("Expected 2..16 sessions and 1..128 edges")
    edges = []
    for row in rows:
        if (not isinstance(row, list) or len(row) != 3 or row[0] not in ("RW", "WR")
                or any(type(x) is not int or not 1 <= x <= n for x in row[1:]) or row[1] == row[2]):
            raise ValueError(f"Invalid dependency: {row}")
        edges.append(Edge(*row))
    if len(set(edges)) != len(edges):
        raise ValueError("Duplicate dependency")
    return n, tuple(sorted(edges))


def order(arcs):
    graph = TopologicalSorter()
    for a, b in arcs:
        graph.add(b, a)
    try:
        return list(graph.static_order()), []
    except CycleError as exc:
        return [], exc.args[1]


def snapshots(n, edges):
    # S_i precedes C_i. A zero read needs S_reader < C_writer,
    # a one read needs C_writer < S_reader. No two transactions write a key.
    arcs = [(f"S{i}", f"C{i}") for i in range(1, n + 1)]
    for e in edges:
        start, commit = f"S{e.reader}", f"C{e.writer}"
        arcs.append((start, commit) if e.kind == "RW" else (commit, start))
    return order(arcs)


def analyze(n, edges):
    serial, cycle = order([(e.source, e.target) for e in edges])
    if not cycle:
        serial.extend(i for i in range(1, n + 1) if i not in serial)
    timeline, conflict = snapshots(n, edges)
    return {SER: dict(expected="reject" if cycle else "accept", order=serial, cycle=cycle),
            SI: dict(expected="reject" if conflict else "accept", order=timeline, cycle=conflict)}


@lru_cache(maxsize=32)
def nearest_serial(n, edges):
    """Exact minimum changed edge reads over all permutations, by subset DP."""
    incoming = [[] for _ in range(n)]
    for e in edges:
        incoming[e.target - 1].append(1 << (e.source - 1))
    cost = [0] * (1 << n)
    first = [0] * len(cost)
    for mask in range(1, len(cost)):
        best = len(edges) + 1
        choices = mask
        while choices:
            bit = choices & -choices
            i = bit.bit_length() - 1
            value = cost[mask ^ bit] + sum(bool(mask & src) for src in incoming[i])
            if value < best:
                best, first[mask] = value, i + 1
            choices ^= bit
        cost[mask] = best
    result = []
    mask = len(cost) - 1
    while mask:
        result.append(first[mask])
        mask ^= 1 << (first[mask] - 1)
    return tuple(result), cost[-1]


def compile_plan(n, edges):
    # A common read-only key anchors the snapshot. A second anchor before
    # writes provides a wait slot even for transactions without writes.
    anchor = len(edges) + 1
    steps = [[] for _ in range(n)]
    for key, e in enumerate(edges, 1):
        steps[e.reader - 1].append(dict(type="READ", key=key))
    for row in steps:
        row.insert(0, dict(type="READ", key=anchor))
        row.append(dict(type="READ", key=anchor))
    for key, e in enumerate(edges, 1):
        steps[e.writer - 1].append(dict(type="WRITE", key=key, value=1))
    size = max(map(len, steps))
    sessions = []
    for i, row in enumerate(steps, 1):
        row.extend(dict(type="READ", key=anchor) for _ in range(size - len(row)))
        sessions.append(dict(id=i, transactions=[dict(id=i, operations=row)]))
    params = dict(sessions=n, transactions=1, operations=size, readRatio=(size * n - len(edges)) / (size * n),
                  keys=anchor, distribution="uniform", seed=0)
    return directed.make_plan(params, BASE + sum(e.kind == "RW" for e in edges), sessions)


def recover(plan):
    params = plan.get("parameters")
    if not isinstance(params, dict):
        raise ValueError("Missing graph parameters")
    n, m, recipe = params.get("sessions"), params.get("keys"), plan.get("historyIndex")
    if (type(m) is not int or not 2 <= m <= 129 or type(recipe) is not int
            or not BASE <= recipe < BASE + m):
        raise ValueError("Invalid graph recipe")
    if type(n) is not int or not 2 <= n <= 16 or not isinstance(plan.get("sessions"), list):
        raise ValueError("Invalid graph sessions")
    endpoints = {}
    try:
        for session in plan["sessions"]:
            for op in session["transactions"][0]["operations"]:
                if op["key"] != m:
                    endpoints[op["key"], op["type"]] = session["id"]
    except (KeyError, IndexError, TypeError) as exc:
        raise ValueError("Invalid graph operations") from exc
    rows = []
    for k in range(1, m):
        r, w = endpoints.get((k, "READ")), endpoints.get((k, "WRITE"))
        rows.append(["RW", r, w] if k <= recipe - BASE else ["WR", w, r])
    n, edges = parse(dict(sessions=n, edges=rows))
    if directed.compact(compile_plan(n, edges)) != directed.compact(plan):
        raise ValueError("Graph operations differ from recipe")
    return n, edges


def schedule(n, edges, level):
    if level == directed.RR:
        timeline, cycle = snapshots(n, edges)
        # A start emits the first anchor. The remaining operations run as
        # one block ending at commit, using the already fixed snapshot.
        blocks = [(int(x[1:]), 1, 1) if x[0] == "S" else (int(x[1:]), 2, 0) for x in timeline]
    elif level == directed.RC:
        # Split at every business read. Commit blocks contain all writes.
        arcs = []
        counts = Counter()
        for e in edges:
            i = e.reader
            counts[i] += 1
            pos = counts[i] + 1
            read, commit = (i, pos, pos), (e.writer, 0, 0)
            arcs.append(((i, pos - 1, pos - 1), read))
            arcs.append((read, commit) if e.kind == "RW" else (commit, read))
        for i in range(1, n + 1):
            pos = counts[i] + 1
            arcs.append(((i, pos, pos), (i, 0, 0)))
        timeline, cycle = order(arcs)
        blocks = [(i, pos or counts[i] + 2, signal) for i, pos, signal in timeline]
    else:
        raise ValueError("Graph capture requires RC or RR")
    if cycle:
        raise ValueError(f"Impossible schedule at {level}: {cycle}")
    return [dict(before_txn=b, before_op=pos, after_txn=a, after_op=signal)
            for (a, _, signal), (b, pos, _) in zip(blocks, blocks[1:]) if a != b]


def variants(n, edges, level, flips):
    yield "directed", edges, schedule(n, edges, level)
    sequence, _ = nearest_serial(n, edges)
    serial = tuple(e if sequence.index(e.source) < sequence.index(e.target) else e.flip() for e in edges)
    yield "serial", serial, [dict(before_txn=b, before_op=1, after_txn=a, after_op=0)
                             for a, b in zip(sequence, sequence[1:])]
    if flips:
        for i, edge in enumerate(edges):
            changed = edges[:i] + (edge.flip(),) + edges[i + 1:]
            try:
                gates = schedule(n, changed, level)
            except ValueError:
                gates = None
            yield f"flip-{i + 1}", changed, gates


def identify(plan, gates, level, name):
    if not isinstance(name, str):
        raise ValueError("Missing graph case name")
    n, edges = recover(plan)
    for role, actual, expected in variants(n, edges, level, name.startswith("flip-")):
        if role == name and expected and directed.compact(expected) == directed.compact(gates):
            reads = {}
            for session in plan["sessions"]:
                for pos, op in enumerate(session["transactions"][0]["operations"], 1):
                    if op["type"] == "READ":
                        key = op["key"]
                        reads[session["id"], pos] = int(key <= len(actual) and actual[key - 1].kind == "WR")
            return analyze(n, actual), reads
    raise ValueError(f"Invalid graph schedule for {name}")


def is_graph(plan):
    mask = plan.get("historyIndex")
    return plan.get("generator") in directed.GENERATORS and type(mask) is int and mask >= BASE


def generate(document, directory, image, level, checkers, flips=False, repeats=3):
    from protocol import CAPABILITIES, check_group
    check_group(checkers, capture=True)
    if type(repeats) is not int or repeats < 1:
        raise ValueError("Expected positive repeats")
    spec = CAPABILITIES[checkers[0]]["resolved_isolation"]
    n, edges = parse(document)
    plan = compile_plan(n, edges)
    matrix = list(variants(n, edges, level, flips))
    config = dict(schema_version=2, image=image, capture=dict(db_type="POSTGRES-SAVE", connection_ref="pg_test"),
                  budget=dict(timeout_ms=240000, cpus=1, memory_mib=2048), repeats=repeats, checkers=checkers,
                  input_sha256={}, cases=[])
    directory = directory.resolve()
    directory.mkdir(parents=True, exist_ok=False)

    def save(name, value):
        path = directory / (name + ".json")
        data = directed.compact(value) + b"\n"
        path.write_bytes(data)
        return path.as_posix(), hashlib.sha256(data).hexdigest()

    path, digest = save("plan", plan)
    skipped = []
    for name, actual, gates in matrix:
        if not gates:
            skipped.append(name)
            continue
        schedule_path, gate_hash = save(name, gates)
        config["input_sha256"][name] = dict(plan=digest, schedule=gate_hash)
        config["cases"].append(dict(id=name, expected=analyze(n, actual)[spec]["expected"],
                                    db_isolation=level, plan=path, schedule=schedule_path))
    (directory / "experiment.yaml").write_text(yaml.safe_dump(config), encoding="utf-8")
    sequence, cost = nearest_serial(n, edges)
    return dict(edges=edges, serial_order=sequence, minimum_changed_reads=cost, infeasible=skipped,
                predictions=analyze(n, edges), captures=len(config["cases"]))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("graph", type=Path)
    parser.add_argument("--target", choices=[directed.RC, directed.RR], default=directed.RC)
    parser.add_argument("--image", required=True)
    parser.add_argument("--checkers", nargs="+", default=["PolySER", "SMT_SER"])
    parser.add_argument("--flips", action="store_true")
    parser.add_argument("--repeats", type=int, default=3)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    try:
        result = generate(json.loads(args.graph.read_bytes()), args.output, args.image, args.target,
                          args.checkers, args.flips, args.repeats)
    except ValueError as exc:
        parser.error(str(exc))
    print(json.dumps(result, indent=2))


if __name__ == "__main__":
    main()
