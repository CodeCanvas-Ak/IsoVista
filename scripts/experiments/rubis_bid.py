"""Audit a RUBiS auction summary against the visible public bids across one StoreBid."""

import shutil

from predicate import experiment, read, run_checks, sha256, validate_capture, write_json

# Mode, item shown, item receiving the new bid, public price in cents.
PLANS = {
    "split": ("split", 1, 1, 2500),
    "tie": ("split", 1, 1, 2000),
    "raise": ("joined", 1, 1, 2500),
    "lower": ("joined", 1, 1, 1700),
    "first": ("joined", 3, 3, 1200),
    "outside": ("split", 1, 2, 5500),
}
CASES = [(case, level) for case in PLANS for level in ("rc", "rr")]
CHECKERS = {"AuctionSnapshot": "AUCTION_SNAPSHOT_ISOLATION", "PolySI": "SNAPSHOT_ISOLATION"}
PRELOAD = [dict(id=i, item=item, bidder=user, cents=cents) for i, item, user, cents in
           [(4, 2, 21, 5000), (3, 1, 13, 1500), (2, 1, 12, 2000), (1, 1, 11, 1000)]]


def summarize(item, bids):
    result = dict(item=item, count=0, maxCents=0, leader=0)
    for b in reversed(bids):
        if b["item"] == item:
            result["count"] += 1
            if b["cents"] > result["maxCents"]:
                result.update(maxCents=b["cents"], leader=b["bidder"])
    return result


def observations(plan, events, capture, case, isolation):
    mode, item, target, price = PLANS[case]
    joined = mode == "joined"
    bid = dict(id=5, item=target, bidder=14, cents=price)
    params = dict(mode=mode, readItem=item, bid=bid)
    initial, first, writer, _, second, _ = events
    after = [bid, *PRELOAD]
    if (plan != dict(template="rubis-bid/v1", input=params)
            or capture["final_bids"] != after or capture["final_items"] != [summarize(i, after) for i in (1, 2, 3)]
            or writer["previous"] != summarize(target, PRELOAD) or writer["updated"] != 1 or writer["inserted"] != 1):
        raise ValueError("Unexpected auction plan, committed ledger or StoreBid effects")
    before_item, after_item = summarize(item, PRELOAD), summarize(item, after)
    old = [b for b in PRELOAD if b["item"] == item]
    # In split mode H2 RR first accesses Bids after the commit.
    fresh = isolation == "rc" or (not joined and capture["db_type"] == "H2")
    visible = [b for b in (after if fresh else PRELOAD) if b["item"] == item]
    current = after_item if fresh else before_item
    for event, items, bids in ((initial, [summarize(i, PRELOAD) for i in (1, 2, 3)], PRELOAD),
                               (first, [before_item], old if joined else None),
                               (writer, [summarize(target, after)], [bid]),
                               (second, [current] if joined else None, visible)):
        if (event["complete"] is not True or event["input"] != params or event.get("items") != items
                or event.get("bids") != bids or event.get("bidCount") != (len(bids) if bids is not None else None)):
            raise ValueError("Unexpected bid order, amount, leader or count")
    diff = dict(input=params, initial_item=before_item, after_item=after_item, first_item=before_item,
                second_bids=visible, from_second_bids=current, first_item_matches_second_bids=before_item == current,
                matches_snapshot=old == visible)
    if joined:
        diff.update(first_bids=old, second_item=current)
    return diff


def label(item):
    return f"{item['maxCents']} / {item['leader']} / {item['count']}" if item["count"] else "-"


def check(output, source, image, *, archived=None):
    results = []
    images = read(source / "images.json")
    db_type = "H2" if images["postgres"] is None else "POSTGRES-SAVE"
    product = "H2" if db_type == "H2" else "PostgreSQL"
    lines = [f"# RUBiS StoreBid on {product}", "",
             "Each summary shows maximum cents, leading bidder and bid count. A dash indicates no bids.",
             "Split reads metadata before commit and history afterwards. Joined reads fetch both each time.", "",
             "| Case | First summary | From second bid list | Expected SI | AuctionSnapshot | PolySI | Matched |",
             "| --- | --- | --- | --- | --- | --- | --- |"]
    for case, isolation in CASES:
        name = f"{case}-{isolation}"
        plan = source / f"{case}.json"
        root = source / "captures" / name / "run"
        history, version, events = validate_capture(root, plan, isolation, "b_store_bid", db_type=db_type)
        if read(history)["format"] != "rubis-bid-history/v1":
            raise ValueError(f"Unexpected history format for {name}")
        capture = read(history.parent / "capture.json")
        diff = observations(read(plan), events, capture, case, isolation)
        expected = "accept" if diff["matches_snapshot"] else "reject"
        directory = (archived or output) / "checks" / name
        actual = run_checks(directory, history, image, "rubis-bid", CHECKERS, archived)
        path = directory / "run/auction_diff.json"
        if read(path) != diff:
            raise ValueError(f"Unexpected difference for {name}")
        if archived:
            target = output / "checks" / name / "run"
            target.mkdir(parents=True)
            shutil.copyfile(path, target / path.name)
        matched = all(v == expected for v in actual.values())
        results.append(dict(case=name, database=product, version=version, history_sha256=sha256(history), **diff,
                            expected_si=expected, actual=actual, matched=matched))
        lines.append(f"| [{name}](checks/{name}/run/auction_diff.json) | {label(diff['first_item'])} | "
                     f"{label(diff['from_second_bids'])} | {expected} | {actual['AuctionSnapshot']} | "
                     f"{actual['PolySI']} | {matched} |")
        print(name, actual, "OK" if matched else "MISMATCH", flush=True)
    write_json(output / "results.json", results)
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return all(row["matched"] for row in results)


if __name__ == "__main__":
    raise SystemExit(experiment(__doc__, "rubis-bid", "isovista:rubis", CASES, check, allow_h2=True))
