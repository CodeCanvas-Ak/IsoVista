"""Enumerate small synthetic register histories against an independent SI event model."""
import argparse
import itertools
import json
from pathlib import Path

import yaml


KEYS = ((1,), (2,), (1, 2))


def schedules(plan):
    """Return one legal begin/commit sequence per observable tuple of read results."""
    witnesses = {}

    def visit(pending, active, values, reads, events):
        if not pending and not active:
            witnesses.setdefault(reads, events)
            return
        for i in sorted(pending):
            read_set, write_set = plan[i]
            if any(set(write_set).intersection(plan[j][1]) for j in active):
                continue  # Two overlapping writers cannot both commit under SI.
            observed = tuple(values[k] for k in read_set)
            visit(pending - {i}, active | {i}, values, reads[:i] + (observed,) + reads[i + 1:],
                  events + (f"begin {i + 1}",))
        for i in sorted(active):
            updated = dict(values)
            for key in plan[i][1]:
                updated[key] = i + 1
            visit(pending, active - {i}, updated, reads, events + (f"commit {i + 1}",))

    visit(set(range(len(plan))), set(), {1: 0, 2: 0}, (None,) * len(plan), ())
    return witnesses


def histories(writers, append_writers=0):
    if writers not in (2, 3):
        raise ValueError("Expected two or three writers")
    if append_writers < 0:
        raise ValueError("Expected a nonnegative number of appended writers")
    # A legal execution can append these transactions serially. Conversely,
    # deleting them preserves every original read, so verdicts are unchanged.
    extra = range(writers + 1, writers + 1 + append_writers)
    tail = [op for i in extra for op in (f"r(3,0,{i},{i})", f"w(1,{i},{i},{i})")]
    events = tuple(event for i in extra for event in (f"begin {i}", f"commit {i}"))
    suffix = f"-plus{append_writers}" if append_writers else ""
    read_sets = ((), *KEYS) if writers == 2 else KEYS
    number = 0
    for plan in itertools.product(itertools.product(read_sets, KEYS), repeat=writers):
        valid = schedules(plan)
        choices = []
        for i, (reads, _) in enumerate(plan):
            sources = [[0] + [j + 1 for j, (_, writes) in enumerate(plan) if j != i and key in writes]
                       for key in reads]
            choices.append(itertools.product(*sources))
        for observed in itertools.product(*choices):
            # Reading the untouched sentinel makes every transaction observe initialization.
            lines = ["w(1,0,0,0)", "w(2,0,0,0)", "w(3,0,0,0)"]
            for i, ((reads, writes), values) in enumerate(zip(plan, observed), 1):
                lines.append(f"r(3,0,{i},{i})")
                lines.extend(f"r({key},{value},{i},{i})" for key, value in zip(reads, values))
                lines.extend(f"w({key},{i},{i},{i})" for key in writes)
            schedule = valid.get(observed)
            yield dict(id=f"si{writers}-{number:05d}{suffix}", expected="accept" if schedule is not None else "reject",
                       schedule=schedule + events if schedule is not None else None,
                       history="\n".join(lines + tail) + "\n")
            number += 1


def prepare(writers, numbers, output, image, append_writers=0):
    selected = set(numbers)
    if not selected or len(selected) != len(numbers) or min(selected) < 0:
        raise ValueError("Select distinct nonnegative case numbers")
    cases = []
    for index, case in enumerate(histories(writers, append_writers)):
        if index in selected:
            cases.append(case)
            if len(cases) == len(selected):
                break
    if len(cases) != len(selected):
        raise ValueError("Case number outside this family")
    output.mkdir(parents=True, exist_ok=False)
    spec = dict(schema_version=1, image=image, repeats=1, checkers=["PolySI", "SMT_SI", "Viper"],
                budget=dict(cpus=1, memory_mib=2048, timeout_ms=240000), cases=[])
    for case in cases:
        path = output / (case["id"] + ".txt")
        path.write_bytes(case["history"].encode("ascii"))
        spec["cases"].append(dict(id=case["id"], expected=case["expected"], history=path.as_posix()))
    (output / "oracle.json").write_text(json.dumps(cases, indent=2), encoding="utf-8")
    (output / "experiment.yaml").write_text(yaml.safe_dump(spec, sort_keys=False), encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--writers", type=int, choices=(2, 3), required=True)
    parser.add_argument("--append-writers", type=int, default=0,
                        help="Append independent transactions reading key 3 and writing key 1")
    parser.add_argument("--cases", type=int, nargs="+")
    parser.add_argument("--prepare", type=Path)
    parser.add_argument("--image", default="isovista:matrix")
    args = parser.parse_args()
    if args.append_writers < 0:
        parser.error("--append-writers must be nonnegative")
    if bool(args.prepare) != bool(args.cases):
        parser.error("Supply --cases and --prepare together")
    if args.prepare:
        prepare(args.writers, args.cases, args.prepare, args.image, args.append_writers)
    else:
        for item in histories(args.writers, args.append_writers):
            print(json.dumps(item))
