"""Compare filtered top-N windows before, between and after an update and a delete."""

from predicate import experiment, read, run_checks, sha256, validate_schedule, write_json
from ycsb_scan import CHECKERS, rows


def row(key, value):
    return dict(key=f"user{key}", field0=value)


INITIAL = rows([1, 10, 20, 30, 40])
BEFORE = rows([20, 30, 40])
ENTER = row(10, 25)
FINAL = [ENTER, *rows([20, 40])]
# Independent expected windows for the two commit boundaries.
WINDOWS = {
    "mutate-bc": ("BC", ENTER, row(30, 30), [ENTER, *rows([20, 30])], FINAL),
    "mutate-cb": ("CB", ENTER, row(30, 30), rows([20, 40]), FINAL),
    "mutate-out": ("BC", row(20, 5), row(1, 1), rows([30, 40]), rows([30, 40])),
    "mutate-hidden": ("BC", row(10, 15), row(1, 1), BEFORE, BEFORE),
}
CASES = [(case, level) for case in WINDOWS for level in ("rc", "rr")]


def steps(order):
    return ["initial", "a_read_1", "b_update", "c_delete", order[0].lower() + "_commit",
            "a_read_2", order[1].lower() + "_commit", "a_read_3", "a_commit"]


def observations(plan, events, case, isolation):
    order, update, delete, middle, end = WINDOWS[case]
    query = dict(startKey="user10", order="key_asc", recordCount=3)
    if plan != dict(template="ycsb-scan/v3", initial=INITIAL, query=query, minField0=20,
                    update=update, delete=delete, commitOrder=order):
        raise ValueError("Unexpected scan mutation plan")
    second, third = (middle, end) if isolation == "rc" else (BEFORE, BEFORE)
    evidence = [dict(event=name) for name in steps(order)]
    for i, window in ((0, INITIAL), (1, BEFORE), (5, second), (7, third)):
        evidence[i].update(rows=window, row_count=len(window), complete=True)
        if i:
            evidence[i].update(query=query, minField0=20)
    evidence[2].update(updated=update, affected_rows=1)
    evidence[3].update(deleted=delete, affected_rows=1)
    if evidence != events:
        raise ValueError("Unexpected mutation evidence, commit order or scan result")
    return dict(query=query, minField0=20, commit_order=order, updated=update, deleted=delete,
                expected_snapshot=BEFORE, expected_after_first_commit=middle, expected_after_both=end,
                first=BEFORE, second=second, third=third, matches_snapshot=BEFORE == second == third,
                matches_committed=second == middle and third == end)


def display(window):
    return ", ".join(f"{r['key']}={r['field0']}" for r in window) or "-"


def check(output, source, image, *, archived=None):
    db = "H2" if read(source / "images.json")["postgres"] is None else "POSTGRES-SAVE"
    results = []
    lines = [f"# Update and delete scans on {db}", "",
             "B updates one row and C deletes another. Each cell shows key=value in query order.", "",
             "| Case | Order | First | Between commits | Final | Expected SI | ScanSnapshot | PolySI |",
             "| --- | --- | --- | --- | --- | --- | --- | --- |"]
    for case, isolation in CASES:
        name = f"{case}-{isolation}"
        plan = source / f"{case}.json"
        order = WINDOWS[case][0]
        history, version, events = validate_schedule(source / "captures" / name / "run", plan,
            isolation, db, steps(order), dict.fromkeys("ABC", "committed"))
        if (read(history)["format"] != "ycsb-scan-history/v3"
                or read(history.parent / "capture.json")["commit_order"] != order):
            raise ValueError(f"Unexpected history or commit order for {name}")
        diff = observations(read(plan), events, case, isolation)
        expected = "accept" if diff["matches_snapshot"] else "reject"
        directory = (archived or output) / "checks" / name
        actual = run_checks(directory, history, image, "ycsb-scan", CHECKERS, archived)
        if read(directory / "run/scan_diff.json") != diff:
            raise ValueError(f"Inconsistent scan difference for {name}")
        matched = all(v == expected for v in actual.values())
        results.append(dict(case=name, database=db, version=version, history_sha256=sha256(history),
                            **diff, expected_si=expected, actual=actual, matched=matched))
        lines.append(f"| {name} | {order} | {display(diff['first'])} | {display(diff['second'])} | "
                     f"{display(diff['third'])} | {expected} | {actual['ScanSnapshot']} | {actual['PolySI']} |")
        print(name, actual, "OK" if matched else "MISMATCH", flush=True)
    write_json(output / "results.json", results)
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return all(row["matched"] for row in results)


if __name__ == "__main__":
    raise SystemExit(experiment(__doc__, "ycsb-scan", "isovista:scan3", CASES, check, allow_h2=True))
