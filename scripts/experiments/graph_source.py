"""Extract a typed graph from a committed register history and audit a new capture."""
import argparse
import hashlib
import json
from pathlib import Path

import dependency_graph as graph
from graph_report import report
from reduce import TextHistory
from verify_delivery import inspect


def extract(data):
    history = TextHistory(data)
    txns = sorted(t for t in history.transactions if t)
    ids = {t: i for i, t in enumerate(txns, 1)}
    sessions = [history.operations[history.transactions[t][0]].session for t in txns]
    if not 2 <= len(txns) <= 16 or len(set(sessions)) != len(txns) or 0 in sessions:
        raise ValueError("Expected 2..16 distinct nonzero sessions with one transaction each")
    initial = {}
    writes = {}
    for line, op in enumerate(history.operations, 1):
        if not op.txn:
            if op.session or op.value or op.key in initial:
                raise ValueError("Expected unique zero initialization in session 0")
            initial[op.key] = line
        elif op.key not in initial:
            raise ValueError(f"Missing initialization for key {op.key}")
        elif op.kind == b"w":
            if op.key in writes:
                raise ValueError(f"Multiple business writes for key {op.key}")
            writes[op.key] = (ids[op.txn], line)
    evidence = {}
    for index, source in history.sources.items():
        read = history.operations[index]
        if read.key not in writes:
            continue
        writer, write_line = writes[read.key]
        reader = ids[read.txn]
        if writer == reader:
            if (index + 1 > write_line) != bool(read.value):
                raise ValueError("Invalid read of a local write")
            continue
        edge = graph.Edge("WR", writer, reader) if read.value else graph.Edge("RW", reader, writer)
        if edge in evidence:
            raise ValueError(f"Repeated dependency {edge}")
        evidence[edge] = dict(key=read.key, read_line=index + 1, source_line=source + 1,
                              write_line=write_line, value=read.value)
    doc = dict(sessions=len(txns), edges=[list(e) for e in sorted(evidence)])
    graph.parse(doc)
    return dict(sha256=hashlib.sha256(data).hexdigest(), graph=doc, transactions=txns,
                sessions=sessions, evidence=[evidence[e] for e in sorted(evidence)])


def verify(data, directory, archive):
    extracted = extract(data)
    if (extracted != json.loads((directory / "source.json").read_bytes())
            or extracted["graph"] != json.loads((directory / "graph.json").read_bytes())):
        raise ValueError("Source history or graph provenance changed")
    observed = report(archive, inspect(archive, 2))
    n, edges = graph.parse(extracted["graph"])
    if observed["sessions"] != n or observed["cases"]["directed"]["edges"] != edges:
        raise ValueError("Captured dependencies differ from the source")
    return dict(source=extracted["sha256"], history=observed["cases"]["directed"]["history"],
                edges=len(edges), sessions=n, minimum_changed_reads=observed["minimum_changed_reads"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("history", type=Path)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--verify", type=Path, metavar="NEW_ARCHIVE")
    args = parser.parse_args()
    source = args.history.read_bytes()
    if args.verify:
        print(json.dumps(verify(source, args.directory, args.verify), indent=2))
    else:
        result = extract(source)
        args.directory.mkdir(parents=True, exist_ok=False)
        for name, value in (("source", result), ("graph", result["graph"])):
            (args.directory / f"{name}.json").write_text(json.dumps(value, indent=2), encoding="utf-8")
