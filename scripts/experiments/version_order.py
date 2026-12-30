"""Bounded version-order search for register histories with session order."""
from collections import Counter, defaultdict
from dataclasses import dataclass, replace
from functools import lru_cache
from itertools import combinations, islice, permutations, product
from math import factorial, prod

import directed
from dependency_graph import SI, SER, order

RECIPE = 20000
EXHAUSTIVE_LIMIT = 4096
MAX_ORDERS = 64


@dataclass(frozen=True)
class Problem:
    sessions: tuple
    writers: tuple
    reads: tuple
    ww: tuple
    tail: tuple = ()

    @property
    def variable(self):
        return bool(self.tail) or len({len(row) for row in self.sessions}) > 1

    @property
    def write_steps(self):
        if self.tail:
            return self.tail
        return tuple((i, k) for k, row in enumerate(self.writers, 1) for i in row)

    @property
    def combinations(self):
        return prod(factorial(len(row)) for row in self.writers)

    @property
    def ids(self):
        return range(1, sum(map(len, self.sessions)) + 1)

    @property
    def so(self):
        return [(a, b) for row in self.sessions for a, b in zip(row, row[1:])]

    def session(self, txn):
        return next(s for s, row in enumerate(self.sessions, 1) if txn in row)

    def value(self, key, txn):
        # The Java loader numbers writes by plan traversal, not commit time.
        if not txn:
            return 0
        return sum(i <= txn and k == key for i, k in self.write_steps)


def parse(doc):
    if not isinstance(doc, dict) or set(doc) - {"tail"} != {"sessions", "writers", "reads", "ww"}:
        raise ValueError("Expected sessions, writers, reads and ww")

    def rows(name):
        items = doc[name]
        if not isinstance(items, list) or any(not isinstance(row, list) or not row
                or any(type(i) is not int for i in row) for row in items):
            raise ValueError(f"Expected integer rows in {name}")
        return tuple(map(tuple, items))

    sessions = rows("sessions")
    if len(sessions) < 2:
        raise ValueError("Expected at least two sessions")
    p = Problem(sessions, tuple(tuple(sorted(row)) for row in rows("writers")), rows("reads"), rows("ww"),
                rows("tail") if "tail" in doc else ())
    if len(p.ids) > 16 or [i for row in sessions for i in row] != list(p.ids):
        raise ValueError("Expected consecutive transaction IDs from 1 in session order, at most 16")
    if not 1 <= len(p.writers) <= 64 or not 1 <= len(p.reads) <= 128:
        raise ValueError("Expected 1..64 keys and 1..128 reads")
    for row in p.writers:
        if len(set(row)) != len(row) or any(i not in p.ids for i in row):
            raise ValueError("Invalid or duplicate writer")
    if "tail" in doc:
        # Positive keys write, negative keys read the latest local write.
        seen = set()
        if not 1 <= len(p.tail) <= 256:
            raise ValueError("Expected 1..256 tail operations")
        for row in p.tail:
            if len(row) != 2 or not 1 <= abs(row[1]) <= len(p.writers):
                raise ValueError("Invalid transaction tail")
            txn, k = row
            if txn not in p.writers[abs(k) - 1] or (k < 0 and (txn, -k) not in seen):
                raise ValueError("Undeclared writer or local read before write")
            if k > 0:
                seen.add(row)
        if seen != {(i, k) for k, writers in enumerate(p.writers, 1) for i in writers}:
            raise ValueError("Missing declared writes in tail")
    for row in p.reads:
        if (len(row) != 3 or row[0] not in p.ids or not 1 <= row[1] <= len(p.writers)
                or row[2] == row[0] or (row[2] != 0 and row[2] not in p.writers[row[1] - 1])):
            raise ValueError(f"Invalid read [reader, key, source]: {row}")
    for row in p.ww:
        if (len(row) != 3 or not 1 <= row[0] <= len(p.writers) or row[1] == row[2]
                or not set(row[1:]) <= set(p.writers[row[0] - 1])):
            raise ValueError(f"Invalid WW [key, earlier, later]: {row}")
    return p


def orders(p, requested):
    if p.combinations > EXHAUSTIVE_LIMIT:
        raise ValueError("Use shared writer search for large version spaces")
    for versions in product(*(permutations(row) for row in p.writers)):
        if requested and any(versions[k - 1].index(a) > versions[k - 1].index(b) for k, a, b in p.ww):
            continue
        yield versions


def compile_plan(p):
    anchor = len(p.writers) + 1
    steps = {i: [dict(type="READ", key=anchor)] for i in p.ids}
    for reader, key, _ in p.reads:
        steps[reader].append(dict(type="READ", key=key))
    for row in steps.values():
        row.append(dict(type="READ", key=anchor))
    values = Counter()
    for txn, key in sorted(p.write_steps, key=lambda item: item[0]):
        if key < 0:
            steps[txn].append(dict(type="READ", key=-key))
        else:
            values[key] += 1
            steps[txn].append(dict(type="WRITE", key=key, value=values[key]))
    size = max(map(len, steps.values()))
    if not p.variable:
        for row in steps.values():
            row.extend(dict(type="READ", key=anchor) for _ in range(size - len(row)))
    sessions = [dict(id=s, transactions=[dict(id=i, operations=steps[i]) for i in row])
                for s, row in enumerate(p.sessions, 1)]
    total = sum(map(len, steps.values()))
    params = dict(sessions=len(sessions), transactions=max(map(len, p.sessions)), operations=size,
                  readRatio=(total - sum(values.values())) / total, keys=anchor, distribution="uniform", seed=0)
    return directed.make_plan(params, RECIPE, sessions, directed.VARIABLE if p.variable else directed.GENERATOR)


def dependencies(p, versions):
    # A read depends on its source and precedes the next overwrite only.
    # Transitivity along WW accounts for all later versions.
    for a, b in p.so:
        yield "SO", 0, a, b, 0
    for k, chain in enumerate(versions, 1):
        for a, b in zip(chain, chain[1:]):
            yield "WW", k, a, b, 0
    positions = Counter()
    for reader, key, source in p.reads:
        positions[reader] += 1
        pos = positions[reader] + 1
        chain = versions[key - 1]
        if source:
            yield "WR", key, source, reader, pos
        next_index = chain.index(source) + 1 if source else 0
        if next_index < len(chain) and chain[next_index] != reader:
            yield "RW", key, reader, chain[next_index], pos


def solve(p, versions, model):
    return solve_edges(p, dependencies(p, versions), model)


def solve_edges(p, edges, model):
    # Nodes are (transaction, operation). 1 is the snapshot anchor and 0
    # is the indivisible write/commit block. RC separates business reads.
    if model not in (SER, SI, directed.RC):
        raise ValueError("Unknown version-order model")
    arcs = []
    counts = Counter(i for i, _, _ in p.reads)
    if model != SER:
        for i in p.ids:
            last = counts[i] + 1 if model == directed.RC else 1
            arcs.extend(((i, j), (i, j + 1)) for j in range(1, last))
            arcs.append(((i, last), (i, 0)))
    for kind, _, a, b, pos in edges:
        if model == SER:
            arcs.append((a, b))
        elif kind == "RW":
            arcs.append(((a, pos if model == directed.RC else 1), (b, 0)))
        elif model == directed.RC and kind == "WW":
            arcs.append(((a, 0), (b, 0)))
        else:
            arcs.append(((a, 0), (b, pos if kind == "WR" and model == directed.RC else 1)))
    timeline, cycle = order(arcs)
    if model == SER and not cycle:
        timeline.extend(i for i in p.ids if i not in timeline)
    return timeline, cycle


def search(p, model, requested, *, budget=100000):
    """Orient each pair of co-writers once across all keys, pruning cyclic prefixes."""
    pairs = Counter(pair for row in p.writers for pair in combinations(row, 2))
    # A high-multiplicity pair fixes the order on more keys in a single branch.
    pairs = sorted(pairs, key=lambda pair: (-pairs[pair], pair))
    before = [set() for _ in range(len(p.ids) + 1)]
    for a, b in p.so:
        before[b].add(a)
    if requested:
        for _, a, b in p.ww:
            before[b].add(a)
    fixed = [("SO", 0, a, b, 0) for a, b in p.so]
    positions = Counter()
    readers = []
    for i, k, src in p.reads:
        positions[i] += 1
        pos = positions[i] + 1
        readers.append((i, k, src, pos))
        if src:
            before[i].add(src)
            fixed.append(("WR", k, src, i, pos))

    def visit(pred):
        nonlocal budget
        budget -= 1
        if budget < 0:
            raise ValueError("Version search budget exhausted; no verdict")
        for pivot in p.ids:
            for i in p.ids:
                if pivot in pred[i]:
                    pred[i].update(pred[pivot])
        if any(i in pred[i] for i in p.ids):
            return
        forced = list(fixed)
        undecided = None
        for a, b in pairs:
            if a in pred[b]:
                forced.append(("WW", 0, a, b, 0))
            elif b in pred[a]:
                forced.append(("WW", 0, b, a, 0))
            elif undecided is None:
                undecided = a, b
        # Every known later writer must follow the read. The adjacent WW
        # edges used in the complete graph imply these same inequalities.
        for i, k, src, pos in readers:
            for writer in p.writers[k - 1]:
                if writer != i and (not src or src in pred[writer]):
                    forced.append(("RW", k, i, writer, pos))
        if solve_edges(p, forced, model)[1]:
            return
        if undecided is None:
            versions = tuple(tuple(sorted(row, key=lambda t: len(pred[t]))) for row in p.writers)
            if solve(p, versions, model)[1]:
                raise AssertionError("Inconsistent complete version order")
            yield versions
            return
        a, b = undecided
        for earlier, later in ((a, b), (b, a)):
            child = [row.copy() for row in pred]
            child[later].add(earlier)
            yield from visit(child)

    yield from visit(before)


def searched_predictions(p):
    result = {}
    for model in (SI, SER):
        witness = next(search(p, model, False), None)
        versions = witness or p.writers
        timeline, cycle = solve(p, versions, model)
        result[model] = dict(expected="accept" if witness else "reject", method="shared-writer-search",
                             combinations=p.combinations, versions=versions, order=timeline, cycle=cycle)
    return result


@lru_cache(maxsize=64)
def predictions(p):
    # The text history does not contain commit timestamps or requested WW
    # constraints. Rejection needs a cycle for every possible version order.
    if p.combinations > EXHAUSTIVE_LIMIT:
        return searched_predictions(p)
    result = {model: dict(expected="reject", checked=0) for model in (SI, SER)}
    for versions in orders(p, False):
        for model, proof in result.items():
            if proof["expected"] == "accept":
                continue
            timeline, cycle = solve(p, versions, model)
            proof["checked"] += 1
            if not cycle or proof["checked"] == 1:
                proof.update(versions=versions, order=timeline, cycle=cycle)
            if not cycle:
                proof["expected"] = "accept"
        if all(proof["expected"] == "accept" for proof in result.values()):
            break
    return result


def schedule(p, timeline, model):
    counts = Counter(i for i, _, _ in p.reads)
    gates = []
    for (a, signal), (b, slot) in zip(timeline, timeline[1:]):
        if p.session(a) == p.session(b):
            continue
        before = slot or (counts[b] + 2 if model == directed.RC else 2)
        gates.append(dict(before_txn=b, before_op=before, after_txn=a, after_op=signal))
    return gates


@lru_cache(maxsize=32)
def nearest(p, versions):
    """Minimize changed read slots over serial orders preserving SO and WW."""
    required = Counter()
    for kind, _, a, b, _ in dependencies(p, versions):
        if kind in ("WW", "SO"):
            required[b] |= 1 << (a - 1)
    reads = defaultdict(list)
    for i, k, source in p.reads:
        reads[i].append((k, source))

    def latest(mask, key):
        return next((t for t in reversed(versions[key - 1]) if mask & (1 << (t - 1))), 0)

    @lru_cache(None)
    def visit(mask):
        if mask == (1 << len(p.ids)) - 1:
            return 0, ()
        candidates = []
        for i in p.ids:
            bit = 1 << (i - 1)
            if not mask & bit and not required[i] & ~mask:
                cost = sum(latest(mask, k) != src for k, src in reads[i])
                rest, tail = visit(mask | bit)
                candidates.append((cost + rest, (i,) + tail))
        if not candidates:
            raise ValueError("Session and version orders conflict")
        return min(candidates)

    cost, sequence = visit(0)
    before = {}
    mask = 0
    for i in sequence:
        before[i] = mask
        mask |= 1 << (i - 1)
    changed = tuple((i, k, latest(before[i], k)) for i, k, _ in p.reads)
    return cost, sequence, replace(p, reads=changed)


@lru_cache(maxsize=32)
def feasible(p, level):
    if level not in (directed.RC, directed.RR):
        raise ValueError("Version capture requires RC or RR")
    model = SI if level == directed.RR else directed.RC
    if p.combinations > EXHAUSTIVE_LIMIT:
        matches = tuple(islice(search(p, model, True), MAX_ORDERS + 1))
        if not matches:
            raise ValueError(f"No feasible version order at {level}")
        return matches
    matches = []
    cycle = None
    for versions in orders(p, True):
        timeline, cycle = solve(p, versions, model)
        if not cycle:
            matches.append(versions)
    if not matches:
        raise ValueError(f"No feasible version order at {level}: {cycle or 'contradictory WW'}")
    return tuple(matches)


def coverage(p, choices):
    truncated = p.combinations > EXHAUSTIVE_LIMIT and len(choices) > MAX_ORDERS
    return dict(combinations=p.combinations, feasible_orders=None if truncated else len(choices),
                feasible_lower_bound=len(choices), exhaustive=not truncated)


def variant(p, level, name):
    choices = feasible(p, level)
    if name == "serial":
        versions = choices[0]
        _, sequence, actual = nearest(p, versions)
        gates = [dict(before_txn=b, before_op=1, after_txn=a, after_op=0)
                 for a, b in zip(sequence, sequence[1:]) if p.session(a) != p.session(b)]
        return actual, versions, gates
    if name == "directed":
        index = 0
    elif isinstance(name, str) and name.startswith("order-") and name[6:].isdigit():
        index = int(name[6:]) - 1
        if not 1 <= index < min(MAX_ORDERS, len(choices)) or name != f"order-{index + 1}":
            raise ValueError("Invalid version order index")
    else:
        raise ValueError("Invalid version case")
    versions = choices[index]
    model = SI if level == directed.RR else directed.RC
    timeline, _ = solve(p, versions, model)
    return p, versions, schedule(p, timeline, model)


def verify_events(plan, gates, events, p, versions):
    sources = defaultdict(list)
    for i, k, src in p.reads:
        sources[i].append(p.value(k, src))
    expected = {}
    for session in plan["sessions"]:
        for txn in session["transactions"]:
            i = txn["id"]
            local = {}
            for pos, op in enumerate(txn["operations"], 1):
                key = op["key"]
                if op["type"] == "WRITE":
                    local[key] = op["value"]
                elif key in local:
                    expected[i, pos] = local[key]
                else:
                    expected[i, pos] = 0 if key > len(p.writers) else sources[i][pos - 2]
    result = directed.verify_events(plan, gates, events, expected)
    commits = {e["txn_id"]: e["end_ns"] for e in events if e["record_type"] == "transaction"}
    writes = {}
    for event in events:
        if event["record_type"] == "operation" and event["type"] == "write":
            writes.setdefault((event["txn_id"], event["key"]), event["start_ns"])
    for k, chain in enumerate(versions, 1):
        for a, b in zip(chain, chain[1:]):
            if commits[a] > writes[b, k]:
                raise ValueError(f"Unconfirmed version order on key {k}")
    return result


def is_versioned(plan):
    return plan.get("generator") in directed.GENERATORS and plan.get("historyIndex") == RECIPE


def identify(document, plan, gates, case):
    p = parse(document)
    if directed.compact(compile_plan(p)) != directed.compact(plan):
        raise ValueError("Versioned plan differs from constraints")
    actual, versions, expected = variant(p, case["db_isolation"], case["id"])
    if directed.compact(expected) != directed.compact(gates):
        raise ValueError("Versioned schedule differs from constraints")
    return actual, versions
