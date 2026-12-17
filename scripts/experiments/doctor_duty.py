"""Reproduce the doctors' write skew from Cahill et al., SIGMOD 2008, Example 1."""

import shutil

from predicate import experiment, read, run_checks, sha256, validate_schedule, write_json

PLANS = {"skew": ("concurrent", 2), "spare": ("concurrent", 3), "staggered": ("staggered", 2),
         "serial": ("serial", 2), "serial-spare": ("serial", 3)}
CASES = [(case, iso) for case in PLANS for iso in ("rc", "rr")] + [("skew", "ser")]
CHECKERS = {"PolySI": "SNAPSHOT_ISOLATION", "PolySER": "POLYSI_SERIALIZABLE"}
STEPS = {
    "concurrent": ["a_update", "b_update", "a_count", "b_count", "a_end", "b_end"],
    "staggered": ["a_update", "b_update", "a_count", "a_end", "b_count", "b_end"],
    "serial": ["a_update", "a_count", "a_end", "b_update", "b_count", "b_end"],
}


INNODB = {"MYSQL", "MARIA"}


def expected(case, isolation, db_type, victim=None):
    schedule, doctors = PLANS[case]
    params = dict(schedule=schedule, doctors=doctors)
    initial = list(range(1, doctors + 1))
    if db_type in INNODB and isolation == "ser":
        if victim not in ("A", "B"):
            raise ValueError("Expected a confirmed deadlock victim")
        # Either session may lose. Its failed SELECT returned no roster.
        final = [1 if victim == "A" else 2]
        return dict(input=params, initial=initial, seen_by_a=None if victim == "A" else final,
                    seen_by_b=None if victim == "B" else final,
                    outcomes={k: "deadlock" if k == victim else "committed" for k in "AB"},
                    final_on_duty=final, covered=True)
    sees_a_commit = schedule == "serial" or (schedule == "staggered" and (isolation == "rc" or db_type in INNODB))
    a, b = initial[1:], ([] if sees_a_commit else [1]) + initial[2:]
    # Product baselines are checked against the SQL trace before examining either solver result.
    abort = isolation == "ser" and db_type == "POSTGRES-SAVE"
    outcome = "serialization_failure" if abort else ("committed" if b else "rolled_back")
    final = initial[2:] if outcome == "committed" else initial[1:]
    return dict(input=params, initial=initial, seen_by_a=a, seen_by_b=b,
                outcomes={"A": "committed", "B": outcome}, final_on_duty=final, covered=bool(final))


def validate_rows(diff, events, capture):
    seen = {e["event"]: e for e in events}
    final = diff["final_on_duty"]
    reserve = sorted(set(diff["initial"]) - set(final))
    if capture["final_on_duty"] != final or capture["final_reserve"] != reserve:
        raise ValueError("Final shift does not reconcile")
    for name, rows, off in (("initial", diff["initial"], []), ("final", final, reserve)):
        if seen[name] != dict(event=name, input=diff["input"], complete=True, onDuty=rows, reserve=off):
            raise ValueError(f"Unconfirmed {name} roster")
    for doctor, who in enumerate("ab", 1):
        rows = diff["seen_by_" + who]
        update, count, end = (who + suffix for suffix in ("_update", "_count", "_end"))
        result = dict(event=end, complete=True, outcome=diff["outcomes"][who.upper()])
        observation = (dict(event=count, complete=True, outcome="deadlock", sqlState="40001", errorCode=1213)
                       if rows is None else dict(event=count, complete=True, count=len(rows), onDuty=rows))
        if result["outcome"] in ("serialization_failure", "deadlock"):
            result["sqlState"] = "40001"
        if (seen[update] != dict(event=update, complete=True, doctor=doctor, affected=1)
                or seen[count] != observation
                or seen[end] != result):
            raise ValueError(f"Unexpected update, count or outcome for doctor {doctor}")


def serializable(diff):
    # Enumerate serial executions of just the committed transactions, comparing entire returned sets.
    commits = [who for who in "ab" if diff["outcomes"][who.upper()] == "committed"]
    for order in (commits, commits[::-1]):
        active = list(diff["initial"])
        for who in order:
            active.remove(1 if who == "a" else 2)
            if active != diff["seen_by_" + who]:
                break
        else:
            if active == diff["final_on_duty"]:
                return True
    return False


def validate_versions(path, diff):
    ops = [f"w({key},0,0,0)" for key in diff["initial"]]
    for i, who in enumerate("ab", 1):
        if diff["outcomes"][who.upper()] != "committed":
            continue
        ops.extend([f"r({i},0,{i},{i})", f"w({i},1,{i},{i})"])
        for key in diff["initial"]:
            if key != i:
                version = int(key not in diff["seen_by_" + who])
                ops.append(f"r({key},{version},{i},{i})")
    if path.read_text(encoding="utf-8").splitlines() != ops:
        raise ValueError("Unexpected projected versions or uncommitted transaction")


MYSQL_LEVELS = {"rc": "READ-COMMITTED", "rr": "REPEATABLE-READ", "ser": "SERIALIZABLE"}


def validate_oceanbase(capture, iso):
    if ("OceanBase_CE" not in capture["database_version"] or capture["compatibility_mode"] != "MYSQL"
            or capture["tenant_id"] <= 1
            or any(capture[f"session_{k}_isolation"] != MYSQL_LEVELS[iso] for k in "AB")):
        raise ValueError("Unconfirmed OceanBase tenant or isolation")


def validate_innodb(capture, iso):
    level = MYSQL_LEVELS[iso]
    if (capture["storage_engine"] != "InnoDB" or not capture["server_version"]
            or any(capture[f"session_{k}_isolation"] != level
                   or capture[f"session_{k}_deadlock_detect"] is not True
                   or capture[f"session_{k}_lock_wait_seconds"] != 5 for k in "AB")):
        raise ValueError("Unconfirmed InnoDB settings")
    if iso == "ser":
        intervals = capture["count_intervals_ns"]
        start_a, end_a = intervals["A"]
        start_b, end_b = intervals["B"]
        if (capture["parallel_counts"] is not True
                or not 0 <= max(start_a, start_b) < min(end_a, end_b)
                or max(end_a, end_b) > capture["elapsed_ns"]):
            raise ValueError("Missing concurrent count evidence")
        victims = [k for k in "AB" if capture["outcomes"][k] == "deadlock"]
        if len(victims) != 1:
            raise ValueError("Expected exactly one victim")
        return victims[0]


def check_history(output, archived, name, image, h, diff):
    directory = (archived or output) / "checks" / name
    actual = run_checks(directory, h, image, "doctor-duty", CHECKERS, archived)
    run = directory / "run"
    path = run / "duty_diff.json"
    if read(path) != diff:
        raise ValueError(f"Unexpected roster difference for {name}")
    validate_versions(run / "duty_versions.txt", diff)
    if archived:
        target = output / "checks" / name / "run"
        target.mkdir(parents=True)
        shutil.copyfile(path, target / path.name)
    # All validated schedules admit a snapshot per committed transaction, with disjoint writes.
    verdicts = {"PolySI": "accept", "PolySER": "accept" if serializable(diff) else "reject"}
    return actual, verdicts


def check(output, source, image, *, archived=None):
    images = read(source / "images.json")
    if "tidb" in images:
        mode = images["mode"]
        if mode not in ("optimistic", "pessimistic"):
            raise ValueError("Invalid TiDB mode")
        product = "TIDB-" + mode.upper()
    elif "oceanbase" in images:
        product = "OCEANBASE"
    elif "mysql" in images or "maria" in images:
        product = "MYSQL" if "mysql" in images else "MARIA"
    else:
        product = "H2" if images["postgres"] is None else "POSTGRES-SAVE"
    results = []
    lines = [f"# Doctor duty on {product}", "", "Lists show doctors on duty. A dash indicates a failed query, [] an empty shift.",
             "Covered means at least one doctor remains. Matched compares the checkers to the expected verdicts.", "",
             "| Case | A sees | B sees | A outcome | B outcome | Final | Covered | PolySI | PolySER | Matched |",
             "| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
    for case, iso in CASES:
        if "tidb" in images and iso != "rr":
            continue
        name = f"{case}-{iso}"
        plan = source / f"{case}.json"
        root = source / "captures" / name / "run"
        folder = root / "captures/capture-1"
        capture = read(folder / "capture.json")
        if "tidb" in images and ("TiDB" not in capture["database_version"] or any(
                capture[f"session_{k}_mode"].lower() != mode or capture[f"session_{k}_retry_limit"] != 0
                or capture[f"session_{k}_isolation"].upper() != "REPEATABLE-READ" for k in "AB")):
            raise ValueError("Unconfirmed TiDB session settings")
        if product == "OCEANBASE":
            validate_oceanbase(capture, iso)
        victim = validate_innodb(capture, iso) if product in INNODB else None
        diff = expected(case, iso, product, victim)
        steps = ["initial", *STEPS[diff["input"]["schedule"]], "final"]
        if victim and read(folder / "history.json")["events"][3]["event"] == "b_count":
            steps[3], steps[4] = steps[4], steps[3]
        h, version, events = validate_schedule(root, plan, iso, product, steps, diff["outcomes"])
        if (read(plan) != dict(template="doctor-duty/v1", input=diff["input"])
                or read(h)["format"] != "doctor-duty-history/v1"):
            raise ValueError(f"Unexpected plan or history format for {name}")
        validate_rows(diff, events, capture)
        actual, verdicts = check_history(output, archived, name, image, h, diff)
        matched = actual == verdicts
        results.append(dict(case=name, database=product, version=version, driver=capture["driver_version"],
                            jdbc_isolation=capture["jdbc_isolation"], plan_sha256=sha256(plan),
                            history_sha256=sha256(h), **diff,
                            expected=verdicts, actual=actual, matched=matched))
        a, b = (rows if rows is not None else "—" for rows in (diff["seen_by_a"], diff["seen_by_b"]))
        lines.append(f"| [{name}](checks/{name}/run/duty_diff.json) | {a} | {b} | "
                     f"{diff['outcomes']['A']} | {diff['outcomes']['B']} | {diff['final_on_duty']} | {diff['covered']} | "
                     f"{actual['PolySI']} | {actual['PolySER']} | {matched} |")
        print(name, actual, "OK" if matched else "MISMATCH", flush=True)
    write_json(output / "results.json", results)
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return all(row["matched"] for row in results)


if __name__ == "__main__":
    raise SystemExit(experiment(__doc__, "doctor-duty", "isovista:duty-m7", CASES, check, allow_h2=True, allow_innodb=True))
