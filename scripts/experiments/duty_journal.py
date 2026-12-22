"""Record native driver calls, replay them without a database, and check duty histories."""
import argparse
import json
import os
import re
import shutil
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path

from doctor_duty import PLANS, check_history
from predicate import ROOT, docker_json, read, sha256, write_json


def same(actual, expected, message):
    # Python considers True == 1. Numeric doctor IDs and flags must retain their JSON types.
    if json.dumps(actual, sort_keys=True, allow_nan=False) != json.dumps(expected, sort_keys=True, allow_nan=False):
        raise ValueError(message)


def record(log, execute):
    origin = time.monotonic_ns()

    def invoke(actor, command):
        request = dict(actor=actor, command=command, start_ns=time.monotonic_ns() - origin)
        print(json.dumps(request), file=log, flush=True)
        if command == "COMMIT":
            os.fsync(log.fileno())
        try:
            reply = execute(actor, command)
        except Exception as exc:
            # Never write driver messages, credentials, or connection strings.
            print(json.dumps(dict(failure=type(exc).__name__, end_ns=time.monotonic_ns() - origin)),
                  file=log, flush=True)
            raise
        print(json.dumps(dict(reply=reply, end_ns=time.monotonic_ns() - origin)), file=log, flush=True)
        return reply
    return invoke


def replay(path, program, table, plans):
    lines = iter(path.read_bytes().splitlines())
    elapsed = 0

    def invoke(actor, command):
        nonlocal elapsed
        request, response = next(lines, None), next(lines, None)
        if not request or not response:
            raise ValueError("Missing request or unconfirmed operation")
        sent, received = json.loads(request), json.loads(response)
        start, end = sent["start_ns"], received["end_ns"]
        if (sent != dict(actor=actor, command=command, start_ns=start)
                or set(received) != {"reply", "end_ns"} or type(start) is not int or type(end) is not int
                or not elapsed <= start <= end):
            raise ValueError("Unexpected call, time interval or result")
        elapsed = end
        return received["reply"]

    result = program(invoke, table, plans)
    if next(lines, None) is not None:
        raise ValueError("Unexpected trailing operation")
    return result


def load_plans(folder, *, copy=False):
    plans = {}
    for case, (schedule, doctors) in PLANS.items():
        path = folder / (case + ".json")
        if copy:
            shutil.copyfile(ROOT / "benchmarks/doctor-duty" / path.name, path)
        plan = read(path)
        same(plan, dict(template="doctor-duty/v1", input=dict(schedule=schedule, doctors=doctors)),
             "Unexpected doctor duty plan")
        plans[case] = plan["input"]
    return plans


def digests(folder, plans, cases):
    files = ["calls.jsonl", "controls.json", *(k + ".json" for k in plans),
             *(name + "/history.json" for name in cases)]
    return {name: sha256(folder / name) for name in files}


def collect(output, image, product, connect, program):
    marker = output / "incomplete"
    marker.touch()
    plans = load_plans(output, copy=True)
    table = "iv_duty_" + uuid.uuid4().hex
    stamp = datetime.now(timezone.utc).isoformat()
    with connect(table, output) as (driver, execute):
        with (output / "calls.jsonl").open("x", encoding="utf-8") as log:
            version, controls, cases = program(record(log, execute), table, plans)
    write_json(output / "controls.json", controls)
    for name, (_, _, history, _) in cases.items():
        (output / name).mkdir()
        write_json(output / name / "history.json", history)
    write_json(output / "capture.json", dict(format="duty-journal/v1", product=product, version=version,
               driver=driver, cli=image, started_utc=stamp, table=table,
               sha256=digests(output, plans, cases)))
    marker.unlink()


def check(output, source, image, archived, product, program, describe):
    meta = read(source / "capture.json")
    if ((source / "incomplete").exists() or meta["format"] != "duty-journal/v1" or meta["product"] != product
            or not meta["driver"] or not meta["cli"] or not re.fullmatch(r"iv_duty_[a-f0-9]{32}", meta["table"])):
        raise ValueError("Incomplete or wrong product capture")
    plans = load_plans(source)
    version, controls, cases = replay(source / "calls.jsonl", program, meta["table"], plans)
    if not cases or version != meta["version"]:
        raise ValueError("Missing cases or inconsistent server version")
    same(meta["sha256"], digests(source, plans, cases), "Capture digest mismatch")
    same(read(source / "controls.json"), controls, "Control evidence mismatch")
    for name, (_, _, history, _) in cases.items():
        same(read(source / name / "history.json"), history, "History does not match driver calls")
    if output != source:
        write_json(output / "controls.json", controls)
    write_json(output / "images.json", dict(source_cli=meta["cli"], checker_cli=image or meta["cli"],
               mode="report-only" if archived else ("live" if source == output else "recheck")))
    rows = []
    lines = [f"# Doctor duty on {product}", "", version, "", *describe(controls), "",
             "| Plan | A sees | B sees | A outcome | B outcome | Final | PolySI | PolySER | Matched |",
             "| --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
    for name, (case, isolation, history, diff) in cases.items():
        path = source / name / "history.json"
        actual, expected = check_history(output, archived, name, image, path, diff)
        matched = actual == expected
        details = {}
        if "attempts" in diff:
            failures = [e for e in history["events"] if e.get("attempt", 0) and
                        e["attempt"] < diff["attempts"][e["event"][0].upper()] and "outcome" in e]
            details = dict(schedule_complete=not failures, failures=failures)
        rows.append(dict(case=name, database=product, version=version, driver=meta["driver"], isolation=isolation,
                         plan_sha256=sha256(source / (case + ".json")), history_sha256=sha256(path),
                         **diff, **details, expected=expected, actual=actual, matched=matched))
        lines.append(f"| [{name}](checks/{name}/run/duty_diff.json) | {diff['seen_by_a']} | {diff['seen_by_b']} | "
                     f"{diff['outcomes']['A']} | {diff['outcomes']['B']} | {diff['final_on_duty']} | "
                     f"{actual['PolySI']} | {actual['PolySER']} | {matched} |")
        print(name, actual, matched, flush=True)
    write_json(output / "results.json", rows)
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return all(r["matched"] for r in rows)


def run(description, product, connect, program, describe):
    parser = argparse.ArgumentParser(description=description)
    parser.add_argument("--image", default="isovista:duty")
    parser.add_argument("--output", type=Path, required=True)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--live", action="store_true", help="Collect on the specified disposable database")
    mode.add_argument("--recheck", type=Path, help="Run the checkers on a frozen capture without the database")
    mode.add_argument("--report-only", type=Path, help="Audit a full archive and rebuild without Docker")
    args = parser.parse_args()
    archive = args.recheck or args.report_only
    output = args.output.resolve()
    source = archive.resolve(strict=True) if archive else output
    output.mkdir(parents=True)
    image = None if args.report_only else docker_json("image", "inspect", args.image)[0]["Id"]
    if args.live:
        collect(output, image, product, connect, program)
    passed = check(output, source, image, source if args.report_only else None, product, program, describe)
    return 0 if passed else 1
