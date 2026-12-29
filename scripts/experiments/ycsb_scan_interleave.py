"""Check ordered scans while one writer commits between repeated same-key lock timeouts."""

from predicate import experiment, read, run_checks, sha256, validate_schedule, write_json
from ycsb_scan import CHECKERS, rows
from ycsb_scan_mutation import BEFORE, INITIAL, display, row
from ycsb_scan_retry import TIMEOUTS

# Number of confirmed rollbacks, rollback that releases D, and the two new field values.
PLANS = {"interleave-early": (3, 1, 25, 35), "interleave-late": (3, 3, 25, 35),
         "interleave-hidden": (2, 2, 15, 15)}
CASES = [(case, level) for case in PLANS for level in ("rc", "rr")]


def expected_run(case, isolation, db):
    count, release, updated, inserted = PLANS[case]
    timing = dict(rollbackCount=count, insertAfterRollback=release)
    old, new, extra = row(10, 10), row(10, updated), row(15, inserted)
    query = dict(startKey="user10", order="key_asc", recordCount=3)
    plan = dict(template="ycsb-scan/v5", initial=INITIAL, query=query, minField0=20, insert=extra,
                update=new, delete=old, commitOrder="DBC", timing=timing)
    # Explicit windows independent of the Java scheduler and prefix reconstruction.
    after_d = BEFORE if case == "interleave-hidden" else [extra, *rows([20, 30])]
    after_b = BEFORE if case == "interleave-hidden" else [new, extra, row(20, 20)]
    after_c = after_d
    second, third = (after_b, after_c) if isolation == "rc" else (BEFORE, BEFORE)

    def scan(name, window, **fields):
        return dict(event=name, query=query, minField0=20, rows=window, row_count=len(window), complete=True, **fields)

    events = [dict(event="initial", rows=INITIAL, row_count=len(INITIAL), complete=True),
              scan("a_read_1", BEFORE), dict(event="b_update", updated=new, affected_rows=1),
              dict(event="d_insert", inserted=extra, affected_rows=1)]
    failures, probes, committed = [], [], []
    state, code = TIMEOUTS[db]
    for i in range(1, count + 1):
        if i > 1:
            events.append(dict(event="c_retry_old", rows=[old], row_count=1, complete=True, attempt=i))
        failures.append(dict(event="c_delete_timeout", target=old, sql_state=state, vendor_code=code, attempt=i))
        events.extend([failures[-1], dict(event="c_rollback", attempt=i)])
        if i == release:
            events.append(dict(event="d_commit"))
        committed.append(BEFORE if i < release else after_d)
        probes.append(committed[-1] if isolation == "rc" else BEFORE)
        events.append(scan("a_read_probe", probes[-1], attempt=i))
    retry = count + 1
    stale = dict(event="c_stale_delete", target=old, affected_rows=0, attempt=retry)
    events.extend([dict(event="b_commit"), scan("a_read_2", second),
                   dict(event="c_retry_read", rows=[new], row_count=1, complete=True, attempt=retry),
                   stale, dict(event="c_delete", deleted=new, affected_rows=1, attempt=retry),
                   dict(event="c_commit", attempt=retry), scan("a_read_3", third), dict(event="a_commit")])
    diff = dict(query=query, minField0=20, commit_order="DBC", updated=new, deleted=new, inserted=extra,
                failed_deletes=failures, rollback_confirmed=True, retry_read=[new], stale_delete=stale,
                timing=timing, probes=probes, expected_snapshot=BEFORE, expected_after_insert=after_d,
                expected_after_update=after_b, expected_after_delete=after_c, first=BEFORE, second=second, third=third,
                matches_snapshot=all(w == BEFORE for w in [*probes, second, third]),
                matches_committed=committed == probes and second == after_b and third == after_c)
    return plan, events, diff


def check(output, source, image, *, archived=None):
    db = "H2" if read(source / "images.json")["postgres"] is None else "POSTGRES-SAVE"
    results = []
    lines = [f"# Three writers and repeated rollbacks on {db}", "",
             "Each probe follows a confirmed rollback. D commits immediately before the selected probe.", "",
             "| Case | D commits at | Probes in order | After B | After C | Expected SI | ScanSnapshot | PolySI |",
             "| --- | --- | --- | --- | --- | --- | --- | --- |"]
    for case, isolation in CASES:
        name = f"{case}-{isolation}"
        plan, evidence, diff = expected_run(case, isolation, db)
        path = source / f"{case}.json"
        history, version, events = validate_schedule(source / "captures" / name / "run", path,
            isolation, db, [e["event"] for e in evidence], dict.fromkeys("ABCD", "committed"))
        capture = read(history.parent / "capture.json")
        data = read(history)
        count, release, _, _ = PLANS[case]
        waits = capture["lock_waits_ms"]
        if (data["format"] != "ycsb-scan-history/v5" or events != evidence or read(path) != plan
                or capture["timing"] != plan["timing"] or data["timing"] != plan["timing"]
                or capture["commit_order"] != "DBC" or capture["lock_timeout_ms"] != 300
                or len(waits) != count or any(t < 0 for t in waits)
                or capture["attempts"] != dict(A=1, B=1, C=count + 1, D=1)):
            raise ValueError(f"Unexpected plan, attempts or probe results for {name}")
        expected = "accept" if diff["matches_snapshot"] else "reject"
        directory = (archived or output) / "checks" / name
        actual = run_checks(directory, history, image, "ycsb-scan", CHECKERS, archived)
        run = directory / "run"
        if read(run / "scan_diff.json") != diff:
            raise ValueError(f"Unexpected scan difference for {name}")
        versions = (run / "scan_versions.txt").read_text(encoding="utf-8").splitlines()
        if ([op for op in versions if op.endswith(",3,3)")] != ["r(3,1,3,3)", "w(3,2,3,3)", "w(2,1,3,3)"]
                or [op for op in versions if op.endswith(",4,4)")] != ["w(4,1,4,4)"]):
            raise ValueError(f"Unexpected committed retry or insert for {name}")
        matched = all(v == expected for v in actual.values())
        results.append(dict(case=name, database=db, version=version, history_sha256=sha256(history),
                            **diff, expected_si=expected, actual=actual, matched=matched))
        probes = " → ".join(display(w) for w in diff["probes"])
        lines.append(f"| {name} | {release} | {probes} | {display(diff['second'])} | {display(diff['third'])} | "
                     f"{expected} | {actual['ScanSnapshot']} | {actual['PolySI']} |")
        print(name, actual, "OK" if matched else "MISMATCH", flush=True)
    write_json(output / "results.json", results)
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return all(row["matched"] for row in results)


if __name__ == "__main__":
    raise SystemExit(experiment(__doc__, "ycsb-scan", "isovista:scan5", CASES, check, allow_h2=True))
