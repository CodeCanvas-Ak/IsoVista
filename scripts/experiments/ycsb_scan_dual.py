"""Audit filtered top-N scans across two overlapping inserts."""

from predicate import experiment, read, run_checks, sha256, validate_schedule, write_json
from ycsb_scan import CHECKERS, keys, rows

# Explicit windows independent of the Java predicate evaluator.
WINDOWS = {
    "dual": (10, 18, [10, 20, 30], [10, 15, 18]),
    "filtered": (20, 25, [20, 30, 40], [20, 25, 30]),
    "hidden": (20, 18, [20, 30, 40], [20, 30, 40]),
}
CASES = [(case, level) for case in WINDOWS for level in ("rc", "rr")]
STEPS = ["initial", "a_read_1", "b_insert", "c_insert", "b_commit", "c_commit", "a_read_2", "a_commit"]


def observations(plan, events, case, isolation):
    minimum, c, before, after = WINDOWS[case]
    query = dict(startKey="user10", order="key_asc", recordCount=3)
    initial = rows([1, 10, 20, 30, 40])
    b_row, c_row = rows([15, c])
    if plan != dict(template="ycsb-scan/v2", initial=initial, query=query, minField0=minimum,
                    insert=b_row, secondInsert=c_row):
        raise ValueError("Unexpected two-writer plan")
    expected = after if isolation == "rc" else before
    evidence = [dict(event=name) for name in STEPS]
    for i, window in ((0, initial), (1, rows(before)), (6, rows(expected))):
        evidence[i].update(rows=window, row_count=len(window), complete=True)
        if i:
            evidence[i].update(query=query, minField0=minimum)
    for i, row in ((2, b_row), (3, c_row)):
        evidence[i].update(inserted=row, affected_rows=1)
    if evidence != events:
        raise ValueError("Unexpected insert, commit or filtered scan result")
    removed = rows([i for i in before if i not in expected])
    return dict(query=query, minField0=minimum, inserted=b_row, second_inserted=c_row,
                expected_snapshot=rows(before), expected_after_insert=rows(after),
                first=rows(before), second=rows(expected), added=rows([i for i in expected if i not in before]),
                removed=removed, displaced=removed, first_matches_snapshot=True,
                second_matches_snapshot=expected == before, second_matches_after_insert=expected == after)


def check(output, source, image, *, archived=None):
    db = "H2" if read(source / "images.json")["postgres"] is None else "POSTGRES-SAVE"
    results = []
    lines = [f"# Filtered two-writer scans on {db}", "",
             "| Case | Minimum | First | Second | Displaced | Expected SI | ScanSnapshot | PolySI |",
             "| --- | --- | --- | --- | --- | --- | --- | --- |"]
    for case, isolation in CASES:
        name = f"{case}-{isolation}"
        plan = source / f"{case}.json"
        history, version, events = validate_schedule(source / "captures" / name / "run", plan,
            isolation, db, STEPS, dict.fromkeys("ABC", "committed"))
        if read(history)["format"] != "ycsb-scan-history/v2":
            raise ValueError(f"Unexpected history format for {name}")
        diff = observations(read(plan), events, case, isolation)
        expected = "accept" if diff["second_matches_snapshot"] else "reject"
        directory = (archived or output) / "checks" / name
        actual = run_checks(directory, history, image, "ycsb-scan", CHECKERS, archived)
        if read(directory / "run/scan_diff.json") != diff:
            raise ValueError(f"Inconsistent scan difference for {name}")
        matched = all(v == expected for v in actual.values())
        results.append(dict(case=name, database=db, version=version, history_sha256=sha256(history),
                            **diff, expected_si=expected, actual=actual, matched=matched))
        lines.append(f"| {name} | {diff['minField0']} | {keys(diff['first'])} | {keys(diff['second'])} | "
                     f"{keys(diff['displaced'])} | {expected} | {actual['ScanSnapshot']} | {actual['PolySI']} |")
        print(name, actual, "OK" if matched else "MISMATCH", flush=True)
    write_json(output / "results.json", results)
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return all(row["matched"] for row in results)


if __name__ == "__main__":
    raise SystemExit(experiment(__doc__, "ycsb-scan", "isovista:scan2", CASES, check, allow_h2=True))
