"""Audit following sets and ordered tweet visibility across one controlled change."""

import shutil

from predicate import experiment, read, run_checks, sha256, validate_capture, write_json

PLANS = {
    "mixed": ("split", "unfollow_post", 3),
    "joined": ("joined", "unfollow_post", 3),
    "follow": ("joined", "follow", 4),
    "silent": ("joined", "unfollow", 5),
    "post": ("joined", "post", 2),
    "outside": ("joined", "post", 4),
    "frozen": ("split", "follow_post", 4),
    "split-post": ("split", "post", 2),
}
CASES = [(case, level) for case in PLANS for level in ("rc", "rr")]
CHECKERS = {"TimelineSnapshot": "TIMELINE_SNAPSHOT_ISOLATION", "PolySI": "SNAPSHOT_ISOLATION"}
FOLLOWING = [2, 3, 5]
TWEETS = [dict(id=i, author=a, body=b) for i, a, b in
          [(104, 4, "outside"), (103, 2, "second"), (102, 3, "update"), (101, 2, "first")]]


def changes(params):
    action, author = params["action"], params["author"]
    edges = set(FOLLOWING)
    if action.startswith("unfollow"):
        edges.remove(author)
    elif action.startswith("follow"):
        edges.add(author)
    tweets = list(TWEETS)
    if action.endswith("post"):
        tweets.insert(0, dict(id=105, author=author, body="new"))
    return sorted(edges), tweets


def observations(plan, events, capture, case, isolation):
    mode, action, author = PLANS[case]
    params = dict(mode=mode, action=action, author=author)
    initial, first, writer, _, second, _ = events
    following, tweets = changes(params)
    if (plan != dict(template="twitter-timeline/v1", input=params)
            or capture["final_following"] != following or capture["final_tweets"] != tweets
            or writer["edgeChanges"] != int(following != FOLLOWING) or writer["posts"] != int(tweets != TWEETS)):
        raise ValueError("Unexpected plan or unconfirmed timeline change")
    joined = mode == "joined"
    before = [t for t in TWEETS if t["author"] in FOLLOWING]
    after = [t for t in tweets if t["author"] in following]
    ids = following if joined and isolation == "rc" else FOLLOWING
    fresh = isolation == "rc" or (not joined and capture["db_type"] == "H2")
    observed = [t for t in (tweets if fresh else TWEETS) if t["author"] in ids]
    for e, edges, rows, bound in ((initial, FOLLOWING, TWEETS, None),
                                  (first, FOLLOWING, before if joined else None, None),
                                  (writer, following, tweets, None),
                                  (second, ids if joined else None, observed, None if joined else FOLLOWING)):
        if (e["complete"] is not True or e["input"] != params or e.get("bound") != bound
                or e.get("following") != edges or e.get("tweets") != rows
                or e.get("followCount") != (len(edges) if edges is not None else None)
                or e.get("tweetCount") != (len(rows) if rows is not None else None)):
            raise ValueError("Unexpected membership, bound authors, tweet order or content")
    diff = dict(input=params, first_following=FOLLOWING, second_authors=ids, final_following=following,
                before=[t["id"] for t in before], after=[t["id"] for t in after],
                observed=[t["id"] for t in observed],
                visible_in_neither=[t["id"] for t in observed if t not in before and t not in after],
                matches_snapshot=ids == FOLLOWING and observed == before)
    if joined:
        diff["first_tweets"] = diff["before"]
    return diff


def check(output, source, image, *, archived=None):
    results = []
    images = read(source / "images.json")
    db_type = "H2" if images["postgres"] is None else "POSTGRES-SAVE"
    product = "H2" if db_type == "H2" else "PostgreSQL"
    lines = [f"# Twitter timeline on {product}", "",
             "Viewer 1 follows authors 2, 3 and 5. The tweet lists show IDs, newest first.",
             "Neither lists observed tweets absent from both committed timelines.",
             "PolySI skips a split post when versions alone cannot establish the order of the statements.", "",
             "| Case | Before | After | Observed | Neither | Expected SI | TimelineSnapshot | PolySI | Matched |",
             "| --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
    for case, isolation in CASES:
        name = f"{case}-{isolation}"
        plan = source / f"{case}.json"
        root = source / "captures" / name / "run"
        history, version, events = validate_capture(root, plan, isolation, "b_change", db_type=db_type)
        if read(history)["format"] != "twitter-timeline-history/v1":
            raise ValueError(f"Unexpected history format for {name}")
        capture = read(history.parent / "capture.json")
        diff = observations(read(plan), events, capture, case, isolation)
        expected = "accept" if diff["matches_snapshot"] else "reject"
        directory = (archived or output) / "checks" / name
        actual = run_checks(directory, history, image, "twitter-timeline", CHECKERS, archived)
        path = directory / "run/timeline_diff.json"
        if read(path) != diff:
            raise ValueError(f"Unexpected difference for {name}")
        if archived:
            target = output / "checks" / name / "run"
            target.mkdir(parents=True)
            shutil.copyfile(path, target / path.name)
        projected = "skipped" if case == "split-post" and expected == "reject" else expected
        if actual["PolySI"] == "skipped":
            checks = read(directory / "run/run.json")["checker_results"]
            reason = next(c["skipped_reason"] for c in checks if c["checker"] == "PolySI")
            if not reason or "observed schedule" not in reason:
                raise ValueError(f"Unexpected projection limitation for {name}")
        matched = actual == {"TimelineSnapshot": expected, "PolySI": projected}
        results.append(dict(case=name, database=product, version=version, history_sha256=sha256(history), **diff,
                            expected_si=expected, expected_projection=projected, actual=actual, matched=matched))
        lines.append(f"| [{name}](checks/{name}/run/timeline_diff.json) | {diff['before']} | {diff['after']} | "
                     f"{diff['observed']} | {diff['visible_in_neither']} | {expected} | {actual['TimelineSnapshot']} | "
                     f"{actual['PolySI']} | {matched} |")
        print(name, actual, "OK" if matched else "MISMATCH", flush=True)
    write_json(output / "results.json", results)
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return all(row["matched"] for row in results)


if __name__ == "__main__":
    raise SystemExit(experiment(__doc__, "twitter-timeline", "isovista:timeline", CASES, check, allow_h2=True))
