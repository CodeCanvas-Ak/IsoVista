"""Collect four controlled range histories and check their exact bytes with the database stopped."""

import shutil

from predicate import ROOT, experiment, java, read, run_checks, sha256, validate_capture, write_json

CASES = [(position, level) for position in ("inside", "outside") for level in ("rc", "rr")]
CHECKERS = {"RangeSnapshot": "RANGE_SNAPSHOT_ISOLATION", "Viper": "VIPER_SNAPSHOT_ISOLATION"}


def validate(directory, plan, isolation):
    history, version, events = validate_capture(directory, plan, isolation, "b_insert")
    p = read(plan)
    inside = p["lower"] <= p["insert"]["id"] <= p["upper"]
    if (inside != (plan.stem == "inside") or p["initial"] != events[0]["rows"] or p["insert"] != events[2]["inserted"]
            or events[2]["affected_rows"] != 1
            or any((e["lower"], e["upper"]) != (p["lower"], p["upper"]) for e in (events[1], events[4]))
            or any(e["complete"] is not True or len(e["rows"]) != e["row_count"]
                   for e in (events[0], events[1], events[4]))):
        raise ValueError(f"Observation disagrees with plan {plan}")
    return history, version


def show(items):
    return ", ".join(f"({r['id']}, {r['val']})" for r in items) or "∅"


def check(output, source, image, *, archived=None):
    rows = []
    for position, isolation in CASES:
        name = f"{position}-{isolation}"
        plan = source / f"{position}.json"
        history, version = validate(source / "captures" / name / "run", plan, isolation)
        directory = (archived or output) / "checks" / name
        digest = sha256(history)
        actual = run_checks(directory, history, image, "range", CHECKERS, archived)
        events = read(history)["events"]
        first, second = events[1]["rows"], events[4]["rows"]
        p = read(plan)
        initial = [r for r in p["initial"] if p["lower"] <= r["id"] <= p["upper"]]
        phantom = position == "inside" and isolation == "rc"
        after = sorted(initial + [p["insert"]], key=lambda r: r["id"]) if phantom else initial
        expected = "reject" if phantom else "accept"
        match = first == initial and second == after and all(v == expected for v in actual.values())
        rows.append(dict(case=name, postgres=version, history_sha256=digest, first=first, second=second,
                         expected_si=expected, actual=actual, matched=match))
        print(name, first, second, actual, "OK" if match else "MISMATCH", flush=True)
    write_json(output / "results.json", rows)
    lines = ["# PostgreSQL range reads under snapshot isolation checks", "",
             "Both checkers read the frozen history after the temporary database stopped.",
             "RC may expose the insert. A rejection here is relative to snapshot isolation.", "",
             "| Case | First (id, value) | Second (id, value) | Expected SI | RangeSnapshot | Viper | Matched |",
             "| --- | --- | --- | --- | --- | --- | --- |"]
    for row in rows:
        case = row["case"]
        if archived:
            target = output / "checks" / case / "run"
            target.mkdir(parents=True)
            shutil.copyfile(archived / "checks" / case / "run/history_source.json", target / "history_source.json")
        lines.append(f"| [{case}](checks/{case}/run/history_source.json) | {show(row['first'])} | "
                     f"{show(row['second'])} | {row['expected_si']} | {row['actual']['RangeSnapshot']} | "
                     f"{row['actual']['Viper']} | {row['matched']} |")
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return all(r["matched"] for r in rows)


def main():
    return experiment(__doc__, "range", "isovista:range", CASES, check)


if __name__ == "__main__":
    raise SystemExit(main())
