"""Group PolySI register cycle candidates without changing their source evidence."""
import argparse
import hashlib
import json
import re
from collections import defaultdict
from pathlib import Path


EDGE = re.compile(r'^"Transaction\(id=(\d+)\)" -> "Transaction\(id=(\d+)\)" '
                  r'\[id="[^"]+" label="([^"]+)" relate_to="[^"]*" in_cycle=true\];$')
DEPENDENCY = re.compile(r'SO|(?:WR|RW|WW) -?\d+')


def marked_cycle(dot):
    """Return one closed cycle in traversal order, retaining transaction and key IDs."""
    edges = {}
    lines = dot.strip().splitlines()
    if not lines or lines[0] != "digraph Anomaly {" or lines[-1] != "}":
        raise ValueError("Incomplete or unsupported PolySI DOT")
    for line in lines[1:-1]:
        if '->' not in line.partition(' [')[0]:
            continue
        if line.endswith((" in_cycle=false];", " style=dotted];")):
            continue
        match = EDGE.fullmatch(line)
        if not match:
            raise ValueError("Unsupported marked edge")
        source, target, label = match.groups()
        labels = label.removesuffix("\\n").split("\\n")
        if source in edges or not all(DEPENDENCY.fullmatch(item) for item in labels):
            raise ValueError("Branching cycle or unsupported dependency")
        edges[source] = target, labels
    if not edges or len(edges) > 512:
        raise ValueError("Expected 1 to 512 marked edges")
    start = node = next(iter(edges))
    cycle = []
    while node in edges:
        source = node
        node, labels = edges.pop(node)
        cycle.append((source, node, sorted(labels)))
    if edges or node != start:
        raise ValueError("Expected one closed directed cycle")

    return cycle


def canonical_cycle(dot):
    cycle = [labels for _, _, labels in marked_cycle(dot)]
    # A key is identified by all its occurrences, including the edge position.
    # Sorting these lists removes key names and label order without losing aliases.
    def rotation(offset):
        sessions = []
        keys = defaultdict(list)
        for index, labels in enumerate(cycle[offset:] + cycle[:offset]):
            for label in labels:
                if label == "SO":
                    sessions.append(index)
                else:
                    kind, key = label.split()
                    keys[key].append((index, kind))
        return sessions, sorted(keys.values())

    sessions, keys = min(rotation(i) for i in range(len(cycle)))
    return dict(length=len(cycle), session_order=sessions, keys=keys)


def evidence(path):
    raw = path.read_bytes()
    item = dict(path=str(path), sha256=hashlib.sha256(raw).hexdigest())
    try:
        shape = canonical_cycle(raw.decode("utf-8"))
    except ValueError as error:
        return dict(item, reason=str(error))
    digest = hashlib.sha256(json.dumps(shape, sort_keys=True).encode()).hexdigest()
    return dict(item, candidate=digest, shape=shape)


def group(paths):
    groups = {}
    unsupported = []
    for path in sorted(set(paths)):
        item = evidence(path)
        if "reason" in item:
            unsupported.append(item)
            continue
        candidate = item.pop("candidate")
        shape = item.pop("shape")
        groups.setdefault(candidate, dict(shape=shape, sources=[]))["sources"].append(item)
    return dict(groups=groups, unsupported=unsupported)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dots", nargs="+", type=Path)
    print(json.dumps(group(parser.parse_args().dots), indent=2))
