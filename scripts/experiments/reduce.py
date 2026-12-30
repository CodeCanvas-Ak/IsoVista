"""Bounded, offline reduction of PolySI cycle witnesses in text histories."""

import argparse
import hashlib
import re
import subprocess
import time
from collections import defaultdict, deque
from pathlib import Path
from typing import NamedTuple

from run import CHECKERS, docker_json, run_job, write_json
from witnesses import marked_cycle


ROW = re.compile(rb"([rw])\(([0-9]+),([0-9]+),([0-9]+),([0-9]+)\)")
MARKED_EDGE = re.compile(
    r'^"Transaction\(id=(\d+)\)" -> "Transaction\(id=(\d+)\)" \[.*\bin_cycle=true\];$', re.M,
)
CHECKER = "PolySI"
SIGNATURE = "marked_dependency_cycle"
BUDGET = {"timeout_ms": 30000, "memory_mib": 2048, "cpus": 1}


class Operation(NamedTuple):
    kind: bytes
    key: int
    value: int
    session: int
    txn: int


class TextHistory:
    def __init__(self, source):
        self.lines = source.splitlines(keepends=True)
        self.operations = []
        self.transactions = defaultdict(list)
        self.writers = {}
        sessions = {}
        for index, line in enumerate(self.lines):
            match = ROW.fullmatch(line.rstrip(b"\r\n"))
            if not match:
                raise ValueError(f"Line {index + 1}: expected a committed text operation")
            operation = Operation(match[1], *map(int, match.groups()[1:]))
            if any(value >= 1 << 63 for value in operation[1:]):
                raise ValueError(f"Line {index + 1}: value outside the Java long range")
            if sessions.setdefault(operation.txn, operation.session) != operation.session:
                raise ValueError(f"Transaction {operation.txn} belongs to multiple sessions")
            self.operations.append(operation)
            self.transactions[operation.txn].append(index)
            if operation.kind == b"w":
                key_value = (operation.key, operation.value)
                if key_value in self.writers:
                    raise ValueError(f"Line {index + 1}: duplicate write for key/value {key_value}")
                self.writers[key_value] = index

        initial = self.transactions.get(0, [])
        if (not initial or initial != list(range(len(initial)))
                or any(self.operations[index].kind != b"w" for index in initial)):
            raise ValueError("Expected a leading write-only initialization transaction with ID 0")
        self.initial = tuple(initial)
        self.sources = {}
        for index, operation in enumerate(self.operations):
            if operation.kind == b"r":
                writer = self.writers.get((operation.key, operation.value))
                if writer is None:
                    raise ValueError(f"Line {index + 1}: read has no committed source write")
                if self.operations[writer].txn == operation.txn and writer > index:
                    raise ValueError(f"Line {index + 1}: read precedes its own transaction's source write")
                self.sources[index] = writer

    def render(self, kept):
        return b"".join(self.lines[index] for index in sorted(kept))

    def size(self, kept):
        return {"transactions": len({self.operations[index].txn for index in kept}), "operations": len(kept)}

    def units(self, kept, by_transaction):
        if by_transaction:
            return [tuple(indices) for txn, indices in self.transactions.items() if txn and indices[0] in kept]
        return [(index,) for index in sorted(kept) if self.operations[index].txn]

    def remove(self, kept, removed, by_transaction):
        remaining = kept.difference(removed)
        if by_transaction:
            dependent = defaultdict(set)
            for reader, writer in self.sources.items():
                if reader in kept:
                    dependent[self.operations[writer].txn].add(self.operations[reader].txn)
            discarded = {self.operations[index].txn for index in removed}
            pending = deque(discarded)
            while pending:
                txn = pending.popleft()
                for reader_txn in dependent[txn] - discarded:
                    discarded.add(reader_txn)
                    pending.append(reader_txn)
            for txn in discarded:
                remaining.difference_update(self.transactions[txn])
        else:
            remaining.difference_update(reader for reader, writer in self.sources.items() if writer not in remaining)
        used_keys = {self.operations[index].key for index in remaining if self.operations[index].txn}
        unused_initial = [index for index in self.initial if self.operations[index].key not in used_keys]
        remaining.difference_update(unused_initial)
        if not any(index in remaining for index in self.initial):
            remaining.add(self.initial[0])
        return remaining


def signature(dot_path):
    if not dot_path.is_file():
        return None
    edges = MARKED_EDGE.findall(dot_path.read_text(encoding="utf-8"))
    incoming = defaultdict(int)
    outgoing = defaultdict(list)
    for source, target in edges:
        incoming[source] += 0
        incoming[target] += 1
        outgoing[source].append(target)
    pending = deque(node for node, count in incoming.items() if count == 0)
    visited = 0
    while pending:
        source = pending.popleft()
        visited += 1
        for target in outgoing[source]:
            incoming[target] -= 1
            if incoming[target] == 0:
                pending.append(target)
    return SIGNATURE if visited < len(incoming) else None


def witness_path(run_directory):
    bugs = [path for path in run_directory.glob("bug_*") if path.is_dir()]
    if len(bugs) != 1 or not (bugs[0] / "conflict.dot").is_file():
        raise ValueError("A single PolySI check must archive exactly one counterexample DOT")
    return bugs[0] / "conflict.dot"


def shrink(history, kept, by_transaction, limit, verify):
    """Try adjacent chunks, then refine to smaller chunks within the budget."""
    granularity = 2
    used = 0
    while used < limit:
        units = history.units(kept, by_transaction)
        if not units:
            break
        step = (len(units) + granularity - 1) // granularity
        for start in range(0, len(units), step):
            if used == limit:
                return kept, used
            removed = {index for unit in units[start:start + step] for index in unit}
            candidate = history.remove(kept, removed, by_transaction)
            used += 1
            if verify(candidate):
                kept = candidate
                granularity = max(2, granularity - 1)
                break
        else:
            if step == 1:
                break
            granularity = min(len(units), granularity * 2)
    return kept, used


def reduce_history(source, archive, image, max_attempts, *, preserve_cycle=None):
    source_bytes = source.read_bytes()
    history = TextHistory(source_bytes)
    reference = preserve_cycle.read_bytes() if preserve_cycle is not None else None
    required = sorted(marked_cycle(reference.decode("utf-8"))) if reference is not None else None
    image_info = docker_json("image", "inspect", image)[0]
    plan = {"image_id": image_info["Id"], "budget": BUDGET}
    archive.mkdir(parents=True, exist_ok=False)
    (archive / "original_history.txt").write_bytes(source_bytes)
    config = {
        "schema_version": 1, "checker": CHECKER, "isolation": CHECKERS[CHECKER], "image_id": plan["image_id"],
        "signature": SIGNATURE, "budget": BUDGET, "max_attempts": max_attempts,
    }
    if required is not None:
        (archive / "reference.dot").write_bytes(reference)
        config.update(reference_sha256=hashlib.sha256(reference).hexdigest(), required_edges=required)
    write_json(archive / "checker.json", config)
    attempts = []
    started = time.monotonic()

    def check(kept, phase, mandatory=False):
        job_id = f"{len(attempts) + 1:04d}-{phase}"
        payload = history.render(kept)
        digest = hashlib.sha256(payload).hexdigest()
        size = history.size(kept)
        witness = None
        details = {}
        status = "too_few_transactions"
        if size["transactions"] >= 2:
            folder = archive / "runs" / job_id
            folder.mkdir(parents=True)
            input_path = folder / "candidate.txt"
            input_path.write_bytes(payload)
            case = {"id": job_id, "history": input_path.relative_to(archive).as_posix(), "sha256": digest}
            job = {"id": job_id, "case": job_id, "checker": CHECKER, "repeat": 1}
            try:
                measurement = run_job(plan, case, job, archive, folder)
                if measurement["status"] == "reject":
                    dot = witness_path(folder / "run_check")
                    witness = signature(dot)
                    if required is not None:
                        try:
                            details["marked_edges"] = sorted(marked_cycle(dot.read_text(encoding="utf-8")))
                        except ValueError as error:
                            details["unsupported_cycle"] = str(error)
            except (OSError, ValueError, KeyError, RuntimeError, subprocess.SubprocessError) as error:
                measurement = {**job, "status": "error", "detail": str(error), "history_sha256": digest}
            write_json(folder / "measurement.json", measurement)
            status = measurement["status"]
        matched = status == "reject" and witness == SIGNATURE
        if required is not None:
            matched = matched and details.get("marked_edges") == required
        attempts.append({"id": job_id, "phase": phase, **size, **details, "sha256": digest,
                         "status": status, "signature": witness, "matched": matched})
        write_json(archive / "attempts.json", attempts)
        if mandatory and not matched:
            raise ValueError(f"{phase} check {job_id} did not establish the required cycle witness: {status}")
        if status not in {"accept", "reject", "too_few_transactions"}:
            raise ValueError(f"Check {job_id} was inconclusive ({status}); inspect the trial archive")
        return matched

    original = set(range(len(history.operations)))
    check(original, "baseline", mandatory=True)
    check(original, "baseline", mandatory=True)
    kept, used = shrink(history, original, True, (max_attempts + 1) // 2,
                        lambda candidate: check(candidate, "transactions"))
    kept, fine = shrink(history, kept, False, max_attempts - used,
                        lambda candidate: check(candidate, "operations"))
    check(kept, "final", mandatory=True)
    final = attempts[-1]
    final_run = archive / "runs" / final["id"] / "run_check"
    (archive / "reduced_history.txt").write_bytes((final_run / "history_source.txt").read_bytes())
    (archive / "counterexample.dot").write_bytes(witness_path(final_run).read_bytes())
    summary = {**config, "source_sha256": attempts[0]["sha256"], "reduced_sha256": final["sha256"],
               "original_size": history.size(original), "reduced_size": history.size(kept),
               "candidate_attempts": used + fine, "checker_runs": sum(row["status"] != "too_few_transactions"
                                                                      for row in attempts),
               "elapsed_ms": round((time.monotonic() - started) * 1000), "final_check": final["id"]}
    write_json(archive / "reduction.json", summary)
    return summary


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("history", type=Path)
    parser.add_argument("--image", required=True, help="local IsoVista Docker image or image ID")
    parser.add_argument("--output", type=Path, required=True, help="new archive directory")
    parser.add_argument("--preserve-cycle", type=Path, metavar="REFERENCE_DOT",
                        help="require the same marked transactions, edge directions, keys and dependencies")
    parser.add_argument("--max-attempts", type=int, default=40, help="limit on candidates, excluding baseline/final checks")
    args = parser.parse_args()
    if args.max_attempts < 2:
        parser.error("--max-attempts must be at least 2")
    try:
        summary = reduce_history(args.history, args.output.resolve(), args.image, args.max_attempts,
                                 preserve_cycle=args.preserve_cycle)
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        parser.exit(1, f"Reduction failed: {error}\n")
    original, reduced = summary["original_size"], summary["reduced_size"]
    print(f"{original['transactions']} -> {reduced['transactions']} transactions, "
          f"{original['operations']} -> {reduced['operations']} operations; final PolySI cycle verified")


if __name__ == "__main__":
    main()
