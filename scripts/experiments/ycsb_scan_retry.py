"""Audit scans across a timed-out delete, rollback, update commit and fresh delete."""

from predicate import experiment, read, run_checks, sha256, validate_schedule, write_json
from ycsb_scan import CHECKERS, rows
from ycsb_scan_mutation import BEFORE, INITIAL, display, row

# The first row entering the prefix can disappear again before the last scan.
WINDOWS = {
    "retry-enter": (10, 25, [row(10, 25), *rows([20, 30])], BEFORE),
    "retry-value": (20, 25, [row(20, 25), *rows([30, 40])], rows([30, 40])),
    "retry-out": (20, 5, rows([30, 40]), rows([30, 40])),
    "retry-hidden": (10, 15, BEFORE, BEFORE),
}
CASES = [(case, level) for case in WINDOWS for level in ("rc", "rr")]
STEPS = ["initial", "a_read_1", "b_update", "c_delete_timeout", "c_rollback", "b_commit",
         "a_read_2", "c_retry_read", "c_stale_delete", "c_delete", "c_commit", "a_read_3", "a_commit"]
TIMEOUTS = {"POSTGRES-SAVE": ("55P03", 0), "H2": ("HYT00", 50200)}


def observations(plan, events, case, isolation, db):
    key, value, middle, end = WINDOWS[case]
    old, new = row(key, key), row(key, value)
    query = dict(startKey="user10", order="key_asc", recordCount=3)
    if plan != dict(template="ycsb-scan/v4", initial=INITIAL, query=query, minField0=20,
                    update=new, delete=old, commitOrder="BC"):
        raise ValueError("Unexpected same-key plan")
    second, third = (middle, end) if isolation == "rc" else (BEFORE, BEFORE)
    evidence = [dict(event=name) for name in STEPS]
    for i, window in ((0, INITIAL), (1, BEFORE), (6, second), (7, [new]), (11, third)):
        evidence[i].update(rows=window, row_count=len(window), complete=True)
        if i in (1, 6, 11):
            evidence[i].update(query=query, minField0=20)
    state, code = TIMEOUTS[db]
    evidence[2].update(updated=new, affected_rows=1)
    evidence[3].update(target=old, sql_state=state, vendor_code=code)
    evidence[8].update(target=old, affected_rows=0)
    evidence[9].update(deleted=new, affected_rows=1)
    if events != evidence:
        raise ValueError("Unexpected timeout, retry evidence or scan window")
    return dict(query=query, minField0=20, commit_order="BC", updated=new, deleted=new,
                failed_delete=evidence[3], rollback_confirmed=True, retry_read=[new], stale_delete=evidence[8],
                expected_snapshot=BEFORE, expected_after_first_commit=middle, expected_after_both=end,
                first=BEFORE, second=second, third=third, matches_snapshot=BEFORE == second == third,
                matches_committed=second == middle and third == end)


def check(output, source, image, *, archived=None):
    db = "H2" if read(source / "images.json")["postgres"] is None else "POSTGRES-SAVE"
    results = []
    lines = [f"# Same-key scan retries on {db}", "",
             "C rolls back after a lock timeout. Its retry reads the new value, matches zero rows "
             "with the old predicate and deletes one row with the new predicate.", "",
             "| Case | SQLSTATE | Retry read | First | Between commits | Final | Expected SI | ScanSnapshot | PolySI |",
             "| --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
    for case, isolation in CASES:
        name = f"{case}-{isolation}"
        plan = source / f"{case}.json"
        history, version, events = validate_schedule(source / "captures" / name / "run", plan,
            isolation, db, STEPS, dict.fromkeys("ABC", "committed"))
        capture = read(history.parent / "capture.json")
        if (read(history)["format"] != "ycsb-scan-history/v4" or capture["commit_order"] != "BC"
                or capture["attempts"] != {"A": 1, "B": 1, "C": 2} or capture["lock_timeout_ms"] != 300
                or capture["lock_wait_ms"] < 0):
            raise ValueError(f"Unexpected attempt metadata for {name}")
        diff = observations(read(plan), events, case, isolation, db)
        expected = "accept" if diff["matches_snapshot"] else "reject"
        directory = (archived or output) / "checks" / name
        actual = run_checks(directory, history, image, "ycsb-scan", CHECKERS, archived)
        run = directory / "run"
        if read(run / "scan_diff.json") != diff:
            raise ValueError(f"Inconsistent scan difference for {name}")
        versions = (run / "scan_versions.txt").read_text(encoding="utf-8").splitlines()
        shared = [op for op in versions if op.startswith(("w(3,", "r(3,"))]
        retry = [op for op in versions if op.endswith(",3,3)")]
        if (shared != ["w(3,0,0,0)", "w(3,1,2,2)", "r(3,1,3,3)", "w(3,2,3,3)"]
                or retry != ["r(3,1,3,3)", "w(3,2,3,3)", "w(2,1,3,3)"]):
            raise ValueError(f"Invalid shared row projection for {name}")
        matched = all(v == expected for v in actual.values())
        results.append(dict(case=name, database=db, version=version, history_sha256=sha256(history),
                            **diff, expected_si=expected, actual=actual, matched=matched))
        lines.append(f"| {name} | {events[3]['sql_state']} | {display(diff['retry_read'])} | "
                     f"{display(diff['first'])} | {display(diff['second'])} | {display(diff['third'])} | "
                     f"{expected} | {actual['ScanSnapshot']} | {actual['PolySI']} |")
        print(name, actual, "OK" if matched else "MISMATCH", flush=True)
    write_json(output / "results.json", results)
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return all(row["matched"] for row in results)


if __name__ == "__main__":
    raise SystemExit(experiment(__doc__, "ycsb-scan", "isovista:scan4", CASES, check, allow_h2=True))
