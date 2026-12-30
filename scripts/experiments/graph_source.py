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


def extract_versions(data):
    """Normalize IDs and preserve session and read order, leaving WW unknown."""
    import version_order as vo
    from collections import defaultdict

    history = TextHistory(data)
    initial = {history.operations[i].key for i in history.initial}
    if any(history.operations[i].session or history.operations[i].value for i in history.initial):
        raise ValueError("Expected zero initialization in session 0")
    sessions = defaultdict(list)
    keys = set()
    for txn, lines in history.transactions.items():
        if not txn:
            continue
        session = history.operations[lines[0]].session
        if not session:
            raise ValueError("Expected nonzero business sessions")
        sessions[session].append(txn)
        for i in lines:
            op = history.operations[i]
            if op.key not in initial:
                raise ValueError("Missing initialization")
            if op.kind == b"w":
                keys.add(op.key)
    # A session cannot start another transaction and later resume the first.
    last = {}
    seen = set()
    for op in history.operations:
        if last.get(op.session) != op.txn:
            if op.txn in seen:
                raise ValueError("Interleaved transactions within one session")
            seen.add(op.txn)
            last[op.session] = op.txn
    keys = sorted(keys)
    ids = {key: k for k, key in enumerate(keys, 1)}
    txns = [t for sid in sorted(sessions) for t in sessions[sid]]
    mapped = {t: i for i, t in enumerate(txns, 1)}
    doc = dict(sessions=[[mapped[t] for t in sessions[s]] for s in sorted(sessions)],
               writers=[[] for _ in keys], reads=[], ww=[])
    evidence, tail = [], []
    finals = {}
    for t in txns:
        local = {}
        for i in history.transactions[t]:
            op = history.operations[i]
            if op.key not in ids:
                continue
            k = ids[op.key]
            if op.kind == b"w":
                if k not in local:
                    doc["writers"][k - 1].append(mapped[t])
                local[k] = finals[t, k] = i
                tail.append([mapped[t], k])
            elif local:
                if local.get(k) != history.sources[i]:
                    raise ValueError("Expected the latest local version after writes")
                tail.append([mapped[t], -k])
                evidence.append(dict(read_line=i + 1, source_line=history.sources[i] + 1))
            else:
                source = history.sources[i]
                doc["reads"].append([mapped[t], k, mapped.get(history.operations[source].txn, 0)])
                evidence.append(dict(read_line=i + 1, source_line=source + 1))
    for i, source in history.sources.items():
        writer, reader = history.operations[source], history.operations[i]
        if writer.txn and writer.txn != reader.txn and finals[writer.txn, ids[writer.key]] != source:
            raise ValueError("External read of an intermediate write")
    default = sorted([[i, k] for k, row in enumerate(doc["writers"], 1) for i in row])
    if tail != default:
        doc["tail"] = tail
    vo.parse(doc)
    return dict(sha256=hashlib.sha256(data).hexdigest(), graph=doc, transactions=txns,
                sessions=sorted(sessions), keys=keys, evidence=evidence)


def verify(data, directory, archive, *, versioned=False):
    extracted = extract_versions(data) if versioned else extract(data)
    if (extracted != json.loads((directory / "source.json").read_bytes())
            or extracted["graph"] != json.loads((directory / "graph.json").read_bytes())):
        raise ValueError("Source history or graph provenance changed")
    observed = report(archive, inspect(archive, 2))
    if versioned:
        import version_order as vo
        original = vo.parse(extracted["graph"])
        actual = vo.parse(json.loads((archive / "plans/directed/constraints.json").read_bytes()))

        def projection(p):
            return (p.sessions, p.writers, sorted(p.reads, key=lambda r: r[0]),
                    sorted(p.write_steps, key=lambda r: r[0]))

        if projection(actual) != projection(original):
            raise ValueError("Captured sessions, writers or reads differ from source")
        return dict(source=extracted["sha256"], history=observed["cases"]["directed"]["history"],
                    transactions=len(actual.ids), versions=observed["cases"]["directed"]["versions"])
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
    parser.add_argument("--versioned", action="store_true")
    args = parser.parse_args()
    source = args.history.read_bytes()
    if args.verify:
        print(json.dumps(verify(source, args.directory, args.verify, versioned=args.versioned), indent=2))
    else:
        result = extract_versions(source) if args.versioned else extract(source)
        args.directory.mkdir(parents=True, exist_ok=False)
        for name, value in (("source", result), ("graph", result["graph"])):
            (args.directory / f"{name}.json").write_text(json.dumps(value, indent=2), encoding="utf-8")
