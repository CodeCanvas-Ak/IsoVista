"""Capture Dgraph DQL transactions and check their committed doctor-duty histories."""
import argparse
import json
import platform
import shutil
from pathlib import Path

from dgraph_cluster import ALPHAS, LOCAL, SERVER, VERSION, cluster, create_schema, docker, membership, topology
from dgraph_faults import collect_faults, replay_faults
from dgraph_tx import ABORT_MESSAGE, Tx
from dgraph_workload import capture, control
from doctor_duty import PLANS, STEPS, check_history, expected, validate_rows
from predicate import ROOT, docker_json, read, sha256, write_json


def outage(nodes, request):
    topology(request)
    create_schema(request)
    seed = Tx(lambda *args: request(LOCAL, *args))
    uid = seed.mutate({"set": [{"uid": "_:probe", "value": 0}]})["uids"]["probe"]
    seed_commit = seed.commit()
    leader = membership(topology(request), multi=False)[1]["1"]
    follower = next(a for a in ALPHAS[1:] if a != leader)
    docker("stop", "-t", "10", nodes[follower])
    state = docker("inspect", "-f", "{{.State.Status}}", nodes[follower])
    if state != "exited":
        raise RuntimeError("Replica still running")
    tx = Tx(lambda *args: request(LOCAL, *args))
    tx.mutate({"set": [{"uid": uid, "value": 77}]})
    commit = tx.commit()
    docker("start", nodes[follower])
    topology(request)
    query = "{rows(func: has(value)) { uid value }}"
    values = {}
    reads = {}
    for alpha in ALPHAS:
        result = request(alpha + ":8080", "/query", query, "application/dql")
        if result.get("errors"):
            raise RuntimeError(result["errors"])
        values[alpha] = result["data"]["rows"]
        reads[alpha] = result["extensions"]["txn"]["start_ts"]
    cleanup = Tx(lambda *args: request(LOCAL, *args))
    cleanup.mutate({"delete": [{"uid": uid, "value": None}]})
    removed = cleanup.commit()
    return dict(leader=leader, stopped=follower, state=state, uid=uid, start=tx.start_ts, commit=commit,
                seed_commit=seed_commit, values=values, reads=reads, removed=removed)


def validate_outage(data):
    if (data["leader"] not in ALPHAS or data["stopped"] not in ALPHAS[1:] or data["state"] != "exited"
            or data["leader"] == data["stopped"] or not 0 < data["seed_commit"] < data["start"] < data["commit"]
            or not all(data["commit"] < data["reads"][a] < data["removed"] for a in ALPHAS)
            or data["values"] != {a: [dict(uid=data["uid"], value=77)] for a in ALPHAS}):
        raise ValueError("Unconfirmed Dgraph write or replica recovery")


def workload(post, case, plan):
    trace = []

    def emit(event, start_ts, commit_ts):
        trace.append(dict(event=event, start_ts=start_ts, commit_ts=commit_ts))

    if case == "control":
        result = control(post)
    else:
        capture(post, plan["input"], emit)
        result = trace
    remaining = post("/query", "{doctors(func:has(doctor)){uid} flags(func:has(active)){uid} "
                     "probes(func:has(value)){uid}}", "application/dql")
    if remaining.get("errors") or remaining["data"] != dict(doctors=[], flags=[], probes=[]):
        raise ValueError("Private data remains")
    return result


def collect(output, image, multi):
    server = docker_json("image", "inspect", SERVER)[0]["Id"]
    write_json(output / "images.json", dict(dgraph=server, cli=image, version=VERSION, groups=2 if multi else 1,
                                            driver="DQL HTTP / Python " + platform.python_version()))
    with cluster(server, image, multi) as (nodes, request):
        if multi:
            probe = collect_faults(output, nodes, request)
        else:
            probe = outage(nodes, request)
            write_json(output / "outage.json", probe)
            validate_outage(probe)
        print("Recovered", probe, flush=True)
        for case in ["control", *PLANS]:
            folder = output / case
            folder.mkdir()
            marker = folder / "incomplete"
            marker.touch()
            plan = None
            if case != "control":
                shutil.copyfile(ROOT / "benchmarks/doctor-duty" / (case + ".json"), folder / "plan.json")
                plan = read(folder / "plan.json")
                validate_plan(case, plan)
            with (folder / "http.jsonl").open("w", encoding="utf-8") as log:
                def post(path, body, kind):
                    response = request(LOCAL, path, body, kind)
                    print(json.dumps([path, body, kind, response]), file=log, flush=True)
                    return response

                trace = workload(post, case, plan)
            if case == "control":
                validate_control(trace)
            else:
                validate_trace(case, trace)
            write_json(folder / "trace.json", trace)
            files = ["trace.json", "http.jsonl"]
            if plan:
                write_json(folder / "history.json", dict(format="doctor-duty-history/v1",
                                                          events=[t["event"] for t in trace]))
                files.extend(["plan.json", "history.json"])
            write_json(folder / "sha256.json", {name: sha256(folder / name) for name in files})
            marker.unlink()
            print("Captured", case, flush=True)


def validate_plan(case, plan):
    if plan != dict(template="doctor-duty/v1", input=expected(case, "snapshot", "DGRAPH")["input"]):
        raise ValueError("Unexpected duty plan")


def replay(folder, case, fields=None):
    # Re-run the client against the recorded responses. No stored request is sent to a network.
    files = ["trace.json", "http.jsonl"]
    plan = None
    if case != "control":
        files.extend(["plan.json", "history.json"])
        plan = read(folder / "plan.json")
        validate_plan(case, plan)
    if ((folder / "incomplete").exists()
            or read(folder / "sha256.json") != {name: sha256(folder / name) for name in files}):
        raise ValueError("Incomplete or modified capture")
    records = iter((folder / "http.jsonl").read_text(encoding="utf-8").splitlines())

    def post(path, body, kind):
        line = next(records, None)
        if line is None:
            raise ValueError("Missing HTTP evidence")
        method, payload, content_type, response = json.loads(line)
        if (method, payload, content_type) != (path, body, kind):
            raise ValueError("DQL request mismatch")
        if fields and path.startswith("/mutate"):
            mutation = json.loads(body)
            rows = mutation.get("set") or mutation["delete"]
            expected_preds = {f"{fields[key]}-0-{key}" for row in rows for key in row if key != "uid"}
            if set(response["extensions"]["txn"]["preds"]) != expected_preds:
                raise ValueError("Duty mutation does not match tablet assignment")
        return response

    trace = workload(post, case, plan)
    if next(records, None) is not None or trace != read(folder / "trace.json"):
        raise ValueError("HTTP replay differs from capture")
    return trace


def validate_control(data):
    if (data["reads"] != [0, 0, 1, 3] or data["conflict"] != ABORT_MESSAGE
            or not 0 < data["setup_commit"] < data["a_start"] < data["b_start"] < data["a_commit"]
            < data["retry_start"] < data["retry_commit"] < data["final_start"]):
        raise ValueError("Invalid Dgraph conflict or retry")


def validate_trace(case, trace):
    diff = expected(case, "snapshot", "DGRAPH")
    events = [item["event"] for item in trace]
    schedule = diff["input"]["schedule"]
    if [event["event"] for event in events] != ["initial", *STEPS[schedule], "final"]:
        raise ValueError("Unexpected Dgraph execution order")
    validate_rows(diff, events, dict(final_on_duty=events[-1]["onDuty"], final_reserve=events[-1]["reserve"]))
    steps = {t["event"]["event"]: t for t in trace}
    for actor in "ab":
        update, count, end = (steps[actor + suffix] for suffix in ("_update", "_count", "_end"))
        committed = end["event"]["outcome"] == "committed"
        if (not 0 < update["start_ts"] == count["start_ts"] == end["start_ts"]
                or update["commit_ts"] or count["commit_ts"]
                or (end["commit_ts"] <= end["start_ts"] if committed else end["commit_ts"] != 0)):
            raise ValueError("Transaction identity or commit mismatch")
    a, b = steps["a_end"], steps["b_end"]
    if (not 0 < steps["initial"]["start_ts"] < a["start_ts"] < b["start_ts"]
            or steps["final"]["start_ts"] <= max(a["commit_ts"], b["commit_ts"], b["start_ts"]) or a["commit_ts"] == b["start_ts"]
            or (a["commit_ts"] < b["start_ts"]) != (schedule == "serial")
            or b["commit_ts"] and b["commit_ts"] <= a["commit_ts"]):
        raise ValueError("Unexpected snapshot order")
    return diff


def check(output, source, image, archived=None):
    images = read(source / "images.json")
    if not images["dgraph"] or images["version"] != VERSION:
        raise ValueError("Unexpected Dgraph image")
    fields = None
    if images.get("groups", 1) == 1:
        probe = read(source / "outage.json")
        validate_outage(probe)
        notes = [f"Alpha {probe['stopped']} was stopped during a write. All three endpoints read 77 after restart."]
    elif images["groups"] == 2:
        probe = replay_faults(source)
        fields = probe["fields"]
        notes = [f"Group {probe['group']} elected {probe['elected']} after {probe['leader']} was killed. "
                 "A commit spanned two groups during the outage. All six endpoints read 77 after restart.",
                 "The relay closed the TCP connection after a second commit. The client recorded an unknown "
                 "outcome. Separate reads saw 88 and a subsequent write of 99. "
                 "See faults.jsonl in the original capture directory."]
    else:
        raise ValueError("Unexpected group count")
    conflict = replay(source / "control", "control")
    validate_control(conflict)
    rows = []
    lines = [f"# Dgraph {VERSION} doctor duty", "",
             *notes,
             "Two writers targeted the same UID and predicate. The aborted writer retried from 1 and committed 3.",
             "", "| Case | A sees | B sees | Final | PolySI | PolySER | Matched |",
             "| --- | --- | --- | --- | --- | --- | --- |"]
    for case in PLANS:
        folder = source / case
        trace = replay(folder, case, fields)
        diff = validate_trace(case, trace)
        history = folder / "history.json"
        if read(history) != dict(format="doctor-duty-history/v1", events=[t["event"] for t in trace]):
            raise ValueError("Projected history differs from replay")
        actual, verdicts = check_history(output, archived, case, image, history, diff)
        matched = actual == verdicts
        rows.append(dict(case=case, database="DGRAPH", version=VERSION, driver=images["driver"],
                         plan_sha256=sha256(folder / "plan.json"), history_sha256=sha256(history),
                         **diff, expected=verdicts, actual=actual, matched=matched))
        lines.append(f"| [{case}](checks/{case}/run/duty_diff.json) | {diff['seen_by_a']} | {diff['seen_by_b']} | "
                     f"{diff['final_on_duty']} | {actual['PolySI']} | {actual['PolySER']} | {matched} |")
        print(case, actual, matched, flush=True)
    write_json(output / "results.json", rows)
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return all(row["matched"] for row in rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", default="isovista:dgraph")
    parser.add_argument("--output", type=Path, required=True)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--multi-group", action="store_true", help="Run two groups, crash a leader and lose a commit reply")
    mode.add_argument("--recheck", type=Path)
    mode.add_argument("--report-only", type=Path)
    args = parser.parse_args()
    archive = args.recheck or args.report_only
    source = archive.resolve(strict=True) if archive else args.output.resolve()
    output = args.output.resolve()
    output.mkdir(parents=True)
    image = None if args.report_only else docker_json("image", "inspect", args.image)[0]["Id"]
    if not archive:
        collect(output, image, args.multi_group)
    return check(output, source, image, source if args.report_only else None)


if __name__ == "__main__":
    raise SystemExit(0 if main() else 1)
