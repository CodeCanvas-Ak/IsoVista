"""Audit ordered YCSB scan windows before and after one committed insert."""

import shutil

from predicate import experiment, read, run_checks, sha256, validate_capture, write_json

# Fixed independent expectations for the four supplied plans, in string-key order.
WINDOWS = {
    "shift": (10, 15, [10, 20, 30], [10, 15, 20]),
    "start": (2, 2, [20, 30, 40], [2, 20, 30]),
    "beyond": (10, 35, [10, 20, 30], [10, 20, 30]),
    "below": (10, 0, [10, 20, 30], [10, 20, 30]),
    "grow": (30, 35, [30, 40], [30, 35, 40]),
}
CASES = [(position, level) for position in WINDOWS for level in ("rc", "rr")]
CHECKERS = {"ScanSnapshot": "SCAN_SNAPSHOT_ISOLATION", "PolySI": "SNAPSHOT_ISOLATION"}


def rows(ids):
    return [dict(key=f"user{i}", field0=i) for i in ids]


def observations(plan, events, case, isolation):
    start, key, before, after = WINDOWS[case]
    initial, first, insert, _, second, _ = events
    query = dict(startKey=f"user{start}", order="key_asc", recordCount=3)
    table = rows([1, 10, 20, 30, 40])
    added = rows([key])[0]
    if (plan != dict(template="ycsb-scan/v1", query=query, initial=table, insert=added)
            or first["query"] != query or second["query"] != query
            or insert["inserted"] != added or insert["affected_rows"] != 1):
        raise ValueError("Unexpected default scan inputs or unconfirmed insert")
    expected = after if isolation == "rc" else before
    for event, result in ((initial, table), (first, rows(before)), (second, rows(expected))):
        if event["complete"] is not True or event["rows"] != result or event["row_count"] != len(result):
            raise ValueError("Incomplete or unexpected ordered scan window")
    removed = rows([i for i in before if i not in expected])
    return dict(query=query, inserted=added, expected_snapshot=rows(before), expected_after_insert=rows(after),
                first=rows(before), second=rows(expected), added=rows([i for i in expected if i not in before]),
                removed=removed, displaced=removed, first_matches_snapshot=True,
                second_matches_snapshot=expected == before, second_matches_after_insert=expected == after)


def keys(window):
    return ", ".join(r["key"] for r in window) or "-"


def check(output, source, image, *, archived=None):
    results = []
    lines = ["# PostgreSQL YCSB Scan under SI", "",
             "Transaction A scans twice in ascending key order, with an inclusive start and a limit of 3.",
             "A rejection at RC means the observed windows do not share a snapshot.", "",
             "| Case | Start | Insert | First | Second | Displaced | Expected SI | ScanSnapshot | PolySI | Matched |",
             "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
    for case, isolation in CASES:
        name = f"{case}-{isolation}"
        plan = source / f"{case}.json"
        history, version, events = validate_capture(source / "captures" / name / "run", plan, isolation, "b_insert")
        if read(history)["format"] != "ycsb-scan-history/v1":
            raise ValueError(f"Unexpected history format for {name}")
        diff = observations(read(plan), events, case, isolation)
        expected = "accept" if diff["second_matches_snapshot"] else "reject"
        directory = (archived or output) / "checks" / name
        actual = run_checks(directory, history, image, "ycsb-scan", CHECKERS, archived)
        path = directory / "run/scan_diff.json"
        if read(path) != diff:
            raise ValueError(f"Inconsistent scan difference for {name}")
        if archived:
            target = output / "checks" / name / "run"
            target.mkdir(parents=True)
            shutil.copyfile(path, target / path.name)
        matched = all(v == expected for v in actual.values())
        results.append(dict(case=name, postgres=version, history_sha256=sha256(history), **diff,
                            expected_si=expected, actual=actual, matched=matched))
        lines.append(f"| [{name}](checks/{name}/run/scan_diff.json) | {diff['query']['startKey']} | "
                     f"{diff['inserted']['key']} | {keys(diff['first'])} | {keys(diff['second'])} | "
                     f"{keys(diff['displaced'])} | {expected} | {actual['ScanSnapshot']} | {actual['PolySI']} | {matched} |")
        print(name, actual, "OK" if matched else "MISMATCH", flush=True)
    write_json(output / "results.json", results)
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return all(row["matched"] for row in results)


if __name__ == "__main__":
    raise SystemExit(experiment(__doc__, "ycsb-scan", "isovista:scan", CASES, check))
