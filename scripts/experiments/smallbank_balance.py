"""Check SmallBank Balance and a repeated two-customer join across one Amalgamate."""

import shutil

from predicate import experiment, read, run_checks, sha256, validate_capture, write_json

# Each tuple gives the transfer participants and the three touched keys in ledger order.
TRANSFERS = {
    "split": ("alice", "bob", [1, 2, 4], [0, 0, 1600]),
    "pair": ("alice", "bob", [1, 2, 4], [0, 0, 1600]),
    "reverse": ("bob", "alice", [2, 3, 4], [2600, 0, 0]),
    "outside": ("carol", "dave", [5, 6, 8], [0, 0, 4400]),
}
CASES = [(case, level) for case in TRANSFERS for level in ("rc", "rr")]
CHECKERS = {"BalanceSnapshot": "BALANCE_SNAPSHOT_ISOLATION", "PolySI": "SNAPSHOT_ISOLATION"}


def ledger(changes):
    rows = []
    for i, name in enumerate(("alice", "bob", "carol", "dave"), 1):
        for kind, cents in (("savings", i * 1000), ("checking", i * 200)):
            key = len(rows) + 1
            rows.append(dict(id=i, name=name, kind=kind, cents=changes.get(key, cents), version=int(key in changes)))
    return rows


def observations(plan, events, capture, case, isolation):
    source, target, keys, amounts = TRANSFERS[case]
    split = case == "split"
    params = dict(mode="split" if split else "pair", customer="alice", source=source, target=target)
    initial, first, writer, _, second, _ = events
    before, after = ledger({}), ledger(dict(zip(keys, amounts)))
    old, new = [before[k - 1] for k in keys], [after[k - 1] for k in keys]
    if (plan != dict(template="smallbank-balance/v1", input=params)
            or capture["final_balances"] != after or capture["final_cents"] != 12000
            or writer["updates"] != new or writer["affected"] != 3):
        raise ValueError("Unexpected plan, Amalgamate or committed ledger")
    a1 = before[:1] if split else before[:4]
    prior = before[1:2] if split else before[:4]
    post = after[1:2] if split else after[:4]
    # H2 2.2.222 RR first touches Checking after commit in the split schedule.
    sees_transfer = isolation == "rc" or (split and capture["db_type"] == "H2")
    a2 = post if sees_transfer else prior
    for e, rows in ((initial, before), (first, a1), (writer, old), (second, a2)):
        if (e["input"] != params or e["complete"] is not True or e["rows"] != rows
                or e["rowCount"] != len(rows) or e["totalCents"] != sum(r["cents"] for r in rows)):
            raise ValueError("Unexpected account identity, amount, version or subtotal")
    diff = dict(input=params, first=a1, second=a2, expected_first=a1, expected_second=prior,
                second_after_transfer=post, writer_before=old, writer_after=new, matches_snapshot=a2 == prior)
    if split:
        diff.update(balance_cents=1000 if sees_transfer else 1200, before_cents=1200, after_cents=0)
    else:
        diff.update(first_cents=3600, second_cents=3600)
    return diff


def amounts(rows):
    return ", ".join(str(r["cents"]) for r in rows)


def check(output, source, image, *, archived=None):
    results = []
    images = read(source / "images.json")
    db_type = "H2" if images["postgres"] is None else "POSTGRES-SAVE"
    product = "H2" if db_type == "H2" else "PostgreSQL"
    lines = [f"# SmallBank Balance and Amalgamate on {product}", "",
             "Amounts are in cents. Split reads Alice’s savings, then checking. Her balance changes from 1200 to 0.",
             "Pair reads list Alice and Bob in order, savings then checking per customer. Each pair totals 3600.",
             "A rejection at RC means the observations cannot share a single snapshot.", "",
             "| Case | First | Second | Balance or pair total | Expected SI | BalanceSnapshot | PolySI | Matched |",
             "| --- | --- | --- | --- | --- | --- | --- | --- |"]
    for case, isolation in CASES:
        name = f"{case}-{isolation}"
        plan = source / f"{case}.json"
        root = source / "captures" / name / "run"
        history, version, events = validate_capture(root, plan, isolation, "b_amalgamate", db_type=db_type)
        if read(history)["format"] != "smallbank-balance-history/v1":
            raise ValueError(f"Unexpected history format for {name}")
        capture = read(history.parent / "capture.json")
        diff = observations(read(plan), events, capture, case, isolation)
        expected = "accept" if diff["matches_snapshot"] else "reject"
        directory = (archived or output) / "checks" / name
        actual = run_checks(directory, history, image, "smallbank-balance", CHECKERS, archived)
        path = directory / "run/balance_diff.json"
        if read(path) != diff:
            raise ValueError(f"Unexpected difference for {name}")
        if archived:
            target = output / "checks" / name / "run"
            target.mkdir(parents=True)
            shutil.copyfile(path, target / path.name)
        matched = all(v == expected for v in actual.values())
        results.append(dict(case=name, database=product, version=version, history_sha256=sha256(history), **diff,
                            expected_si=expected, actual=actual, matched=matched))
        total = diff["balance_cents"] if case == "split" else diff["second_cents"]
        lines.append(f"| [{name}](checks/{name}/run/balance_diff.json) | {amounts(diff['first'])} | "
                     f"{amounts(diff['second'])} | {total} | {expected} | {actual['BalanceSnapshot']} | "
                     f"{actual['PolySI']} | {matched} |")
        print(name, actual, "OK" if matched else "MISMATCH", flush=True)
    write_json(output / "results.json", results)
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return all(row["matched"] for row in results)


if __name__ == "__main__":
    raise SystemExit(experiment(__doc__, "smallbank-balance", "isovista:balance", CASES, check, allow_h2=True))
