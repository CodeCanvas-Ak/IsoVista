"""Exercise snapshot transactions across a MongoDB replica-set election, then check committed histories."""
import argparse
import json
import shutil
import subprocess
import time
import uuid
from contextlib import ExitStack, contextmanager
from pathlib import Path

from doctor_duty import PLANS, STEPS, check_history, expected, validate_rows
from predicate import ROOT, docker_json, read, sha256, write_json

SERVER = "mongo:8.0.12"
HOSTS = [f"doc{i}:27017" for i in range(3)]
URI = "mongodb://" + ",".join(HOSTS) + "/dbtest?replicaSet=duty&retryWrites=false&serverSelectionTimeoutMS=15000"
JS = Path(__file__).with_name("mongo")


def docker(*args, timeout=60):
    proc = subprocess.run(["docker", *args], text=True, capture_output=True, timeout=timeout)
    if proc.returncode:
        raise RuntimeError(proc.stdout + proc.stderr)
    return proc.stdout.strip()


@contextmanager
def cluster(image):
    with ExitStack() as cleanup:
        net = "duty-" + uuid.uuid4().hex
        docker("network", "create", "--internal", net)
        cleanup.callback(docker, "network", "rm", net)
        nodes = []
        for host in HOSTS:
            node = docker("run", "-d", "--network", net, "--network-alias", host.split(":")[0],
                          "--memory=1g", image, "mongod", "--replSet", "duty", "--bind_ip_all",
                          "--wiredTigerCacheSizeGB", "0.25")
            cleanup.callback(docker, "rm", "-fv", node)
            nodes.append(node)
        config = dict(_id="duty", members=[dict(_id=i, host=h) for i, h in enumerate(HOSTS)])
        for node in nodes:
            for _ in range(20):
                try:
                    docker("exec", node, "mongosh", "--quiet", "--eval", "db.adminCommand({ping:1})")
                    break
                except RuntimeError:
                    time.sleep(1)
            else:
                raise RuntimeError(docker("logs", "--tail", "8", node))
        docker("exec", nodes[0], "mongosh", "--quiet", "--eval",
               "if (!rs.initiate(" + json.dumps(config) + ").ok) throw Error('init failed')")
        yield nodes[0]


def execute(node, folder, program):
    folder.mkdir()
    marker = folder / "incomplete"
    marker.touch()
    script = folder / "command.js"
    script.write_text(program, encoding="utf-8")
    docker("cp", str(script), node + ":/tmp/duty.js")
    with (folder / "console.log").open("wb") as log:
        subprocess.run(["docker", "exec", node, "timeout", "100", "mongosh", URI, "--quiet",
                        "--file", "/tmp/duty.js"], stdout=log, stderr=subprocess.STDOUT, timeout=120, check=True)
    return records(folder)


def records(folder):
    return [json.loads(line[6:]) for line in (folder / "console.log").read_text(encoding="utf-8").splitlines()
            if line.startswith("DUTY: ")]


def collect(output, image):
    server = docker_json("image", "inspect", SERVER)[0]["Id"]
    write_json(output / "images.json", dict(mongodb=server, cli=image))
    common = (JS / "replica.js").read_text(encoding="utf-8")
    with cluster(server) as node:
        folder = output / "controls"
        controls, = execute(node, folder, common + (JS / "conflict.js").read_text(encoding="utf-8")
                            + "\ncontrols();")
        write_json(folder / "results.json", controls)
        validate_controls(controls)
        (folder / "incomplete").unlink()
        print("Election and conflict", controls, flush=True)
        for case in PLANS:
            plan = output / (case + ".json")
            shutil.copyfile(ROOT / "benchmarks/doctor-duty" / plan.name, plan)
            data = expected(case, "snapshot", "MONGODB")["input"]
            if read(plan) != dict(template="doctor-duty/v1", input=data):
                raise ValueError(f"Unexpected plan for {case}")
            folder = output / case
            records = execute(node, folder, common + (JS / "capture.js").read_text(encoding="utf-8")
                              + "\nrunDuty(" + json.dumps(data) + ");")
            meta, *trace, cleanup = records
            history = folder / "history.json"
            write_json(history, dict(format="doctor-duty-history/v1", events=[item["event"] for item in trace]))
            write_json(folder / "trace.json", trace)
            write_json(folder / "capture.json", dict(**meta, **cleanup, plan_sha256=sha256(plan),
                       command_sha256=sha256(folder / "command.js"),
                       history_sha256=sha256(history), trace_sha256=sha256(folder / "trace.json")))
            validate_case(output, case, controls["failover"]["after"], collecting=True)
            (folder / "incomplete").unlink()
            print("Captured", case, flush=True)


def validate_controls(data):
    fail = data["failover"]
    labels = ["TransientTransactionError"]
    if (data["remaining"] != [] or fail["before"] not in HOSTS or fail["after"] not in HOSTS
            or fail["before"] == fail["after"] or fail["prior"] != 0 or fail["recovered"] != 3
            or fail["code"] != 251 or fail["labels"] != labels
            or data["conflict"] != dict(initial=0, code=112, labels=labels, retryRead=2, final=3)):
        raise ValueError(f"Unexpected MongoDB controls: {data}")


def validate_case(source, case, primary, *, collecting=False):
    folder = source / case
    plan = source / (case + ".json")
    history = folder / "history.json"
    meta = read(folder / "capture.json")
    diff = expected(case, "snapshot", "MONGODB")
    trace = read(folder / "trace.json")
    first, *observations, last = records(folder)
    events = [item["event"] for item in trace]
    schedule = diff["input"]["schedule"]
    times = [t["elapsed_ns"] for t in trace]
    if ((folder / "incomplete").exists() != collecting or meta["remaining"] != []
            or meta["command_sha256"] != sha256(folder / "command.js")
            or observations != trace or first != {k: meta[k] for k in ("primary", "database_version", "driver_version")}
            or last != {k: meta[k] for k in ("remaining", "final_primary")}
            or not primary == meta["primary"] == meta["final_primary"]
            or meta["database_version"] != SERVER.split(":")[1] or not meta["driver_version"]
            or read(plan) != dict(template="doctor-duty/v1", input=diff["input"])
            or sha256(plan) != meta["plan_sha256"] or sha256(history) != meta["history_sha256"]
            or sha256(folder / "trace.json") != meta["trace_sha256"]
            or read(history) != dict(format="doctor-duty-history/v1", events=events)
            or [e["event"] for e in events] != ["initial", *STEPS[schedule], "final"]
            or times != sorted(times) or times[0] < 0
            or [t["snapshot_sessions"] for t in trace if t["event"]["event"].endswith("_update")]
            != [1, 1 if schedule == "serial" else 2]):
        raise ValueError(f"Invalid MongoDB trace or capture for {case}")
    validate_rows(diff, events, dict(final_on_duty=events[-1]["onDuty"], final_reserve=events[-1]["reserve"]))
    return history, diff, meta


def check(output, source, image, archived=None):
    controls = read(source / "controls/results.json")
    if ((source / "controls/incomplete").exists() or not read(source / "images.json")["mongodb"]
            or records(source / "controls") != [controls]):
        raise ValueError("Incomplete MongoDB run")
    validate_controls(controls)
    fail = controls["failover"]
    rows = []
    lines = ["# MongoDB replica set", "",
             f"Primary changed from {fail['before']} to {fail['after']}. The interrupted transaction returned "
             "251. A separate write conflict returned 112 and a fresh transaction read 2 and committed 3.", "",
             "| Plan | A sees | B sees | Final | PolySI | PolySER | Matched |",
             "| --- | --- | --- | --- | --- | --- | --- |"]
    for case in PLANS:
        history, diff, meta = validate_case(source, case, fail["after"])
        actual, verdicts = check_history(output, archived, case, image, history, diff)
        matched = actual == verdicts
        rows.append(dict(case=case, database="MONGODB", version=meta["database_version"],
                         mongosh=meta["driver_version"], read_concern="snapshot", write_concern="majority",
                         plan_sha256=meta["plan_sha256"], history_sha256=sha256(history), **diff,
                         expected=verdicts, actual=actual, matched=matched))
        lines.append(f"| [{case}](checks/{case}/run/duty_diff.json) | {diff['seen_by_a']} | {diff['seen_by_b']} | "
                     f"{diff['final_on_duty']} | {actual['PolySI']} | {actual['PolySER']} | {matched} |")
        print(case, actual, matched, flush=True)
    write_json(output / "results.json", rows)
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return all(row["matched"] for row in rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", default="isovista:mongo")
    parser.add_argument("--output", type=Path, required=True)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--recheck", type=Path)
    mode.add_argument("--report-only", type=Path)
    args = parser.parse_args()
    output = args.output.resolve()
    output.mkdir(parents=True)
    source = (args.recheck or args.report_only or output).resolve()
    image = None if args.report_only else docker_json("image", "inspect", args.image)[0]["Id"]
    if source == output:
        collect(output, image)
    return check(output, source, image, source if args.report_only else None)


if __name__ == "__main__":
    raise SystemExit(0 if main() else 1)
