"""Compare Stock-Level row identities and stock versions across a concurrent commit."""

import shutil

from predicate import experiment, read, run_checks, sha256, validate_capture, write_json

CASES = [(position, level) for position in ("swap", "outside") for level in ("rc", "rr")]
CHECKERS = {"StockSnapshot": "STOCK_SNAPSHOT_ISOLATION", "PolySI": "SNAPSHOT_ISOLATION"}


def observations(plan, events, case, isolation):
    initial, first, update, _, second, _ = events
    params = plan["input"]
    if (plan["template"] != "tpcc-stock-level/v1" or params != dict(warehouse=1, district=2, threshold=15)
            or update["updates"] != plan["updates"] or update["affected"] != len(plan["updates"])
            or any(e["input"] != params or e["nextOrder"] != 3021 or e["complete"] is not True
                   or len(e["lines"]) != e["lineCount"] or len(e["stocks"]) != e["stockCount"]
                   for e in (initial, first, second))):
        raise ValueError("Incomplete or mismatched default Stock-Level inputs")
    lines = [r for r in initial["lines"] if r["warehouse"] == 1 and r["district"] == 2
             and 3001 <= r["orderId"] < 3021]
    items = {r["item"] for r in lines}
    before = [r for r in initial["stocks"] if r["warehouse"] == 1 and r["item"] in items]
    changes = {(r["warehouse"], r["item"]): r for r in update["updates"]}
    keys = {(1, 11), (1, 12)} if case == "swap" else {(1, 31), (1, 32)}
    if (len(lines) != 100 or len(before) != 7 or set(changes) != keys
            or len(changes) != len(update["updates"]) or any(r["version"] != 1 for r in changes.values())):
        raise ValueError("Unexpected default order window or writer")
    after = [changes.get((r["warehouse"], r["item"]), r) for r in before] if isolation == "rc" else before
    for scan, expected in ((first, before), (second, after)):
        low = [r["item"] for r in expected if r["quantity"] < params["threshold"]]
        if (scan["lines"] != lines or scan["stocks"] != expected
                or scan["lowItems"] != low or scan["lowStock"] != len(low)):
            raise ValueError("Unexpected order lines, stock versions or aggregate")
    changed = case == "swap" and isolation == "rc"
    if first["lowItems"] != [11, 21] or second["lowItems"] != ([12, 21] if changed else [11, 21]):
        raise ValueError("Expected the controlled item sets, even when counts match")
    return first["lowItems"], second["lowItems"], "reject" if changed else "accept"


def check(output, source, image, *, archived=None):
    rows = []
    lines = ["# PostgreSQL Stock-Level predicate under SI", "",
             "Each read counts two items. The swap at RC changes which items qualify.",
             "The repeated read tests SI. TPC-C Stock-Level allows weaker isolation.", "",
             "| Case | First low items | Second low items | Expected SI | StockSnapshot | PolySI | Matched |",
             "| --- | --- | --- | --- | --- | --- | --- |"]
    for case, isolation in CASES:
        name = f"{case}-{isolation}"
        plan = source / f"{case}.json"
        history, version, events = validate_capture(source / "captures" / name / "run", plan, isolation, "b_update")
        first, second, expected = observations(read(plan), events, case, isolation)
        directory = (archived or output) / "checks" / name
        actual = run_checks(directory, history, image, "stock-level", CHECKERS, archived)
        diff = read(directory / "run/stock_level_diff.json")
        if (diff["first"]["lowItems"] != first or diff["second"]["lowItems"] != second
                or diff["removed"] != sorted(set(first) - set(second))
                or diff["added"] != sorted(set(second) - set(first))):
            raise ValueError(f"Inconsistent item difference for {name}")
        if archived:
            target = output / "checks" / name / "run"
            target.mkdir(parents=True)
            shutil.copyfile(directory / "run/stock_level_diff.json", target / "stock_level_diff.json")
        matched = all(v == expected for v in actual.values())
        rows.append(dict(case=name, postgres=version, history_sha256=sha256(history), first=first, second=second,
                         expected_si=expected, actual=actual, matched=matched))
        lines.append(f"| [{name}](checks/{name}/run/stock_level_diff.json) | {first} | {second} | {expected} | "
                     f"{actual['StockSnapshot']} | {actual['PolySI']} | {matched} |")
        print(name, first, second, actual, "OK" if matched else "MISMATCH", flush=True)
    write_json(output / "results.json", rows)
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return all(row["matched"] for row in rows)


if __name__ == "__main__":
    raise SystemExit(experiment(__doc__, "stock-level", "isovista:stock", CASES, check))
