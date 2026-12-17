"""Capture doctor duty on a disposable three-node CockroachDB cluster and verify it offline."""
import argparse
import json
import shutil
import subprocess
import time
import uuid
from contextlib import contextmanager, ExitStack
from pathlib import Path

from doctor_duty import CHECKERS, PLANS, STEPS, serializable, validate_rows, validate_versions
from predicate import cleanup_check, ROOT, LEVELS, docker_json, java, read, run_checks, sha256, validate_schedule, write_json

SERVER = "cockroachdb/cockroach:v25.4.2"


def docker(*args, timeout=45):
    return subprocess.check_output(["docker", *args], timeout=timeout, text=True).strip()


def sql(node, query):
    return docker("exec", node, "cockroach", "sql", "--insecure", "--format=tsv", "-e", query, timeout=15)


@contextmanager
def cluster(image):
    with ExitStack() as cleanup:
        net = "duty-" + uuid.uuid4().hex
        docker("network", "create", "--internal", net)
        cleanup.callback(docker, "network", "rm", net)
        nodes = []
        for name in ("n1", "n2", "n3"):
            node = docker("run", "-d", "--network", net, "--network-alias", name,
                          "-e", "COCKROACH_SKIP_ENABLING_DIAGNOSTIC_REPORTING=true",
                          image, "start", "--insecure", "--advertise-addr=" + name, "--join=n1,n2,n3",
                          "--store=type=mem,size=768MiB", "--cache=96MiB", "--max-sql-memory=128MiB")
            cleanup.callback(docker, "rm", "-fv", node)
            nodes.append(node)
        docker("exec", nodes[0], "cockroach", "init", "--insecure")
        for _ in range(60):
            try:
                ids = [int(sql(node, "SELECT crdb_internal.node_id()").splitlines()[-1]) for node in nodes]
                if len(set(ids)) == 3:
                    break
            except subprocess.CalledProcessError:
                pass
            time.sleep(1)
        else:
            raise RuntimeError("CockroachDB nodes did not become ready")
        yield net, nodes[0], ids


def validate_exhaustion(directory):
    folder = directory / "work/current/captures/capture-1"
    info = read(folder / "capture.json")
    trace = [json.loads(line)["observation"] for line in (folder / "trace.jsonl").read_bytes().splitlines()]
    expected = [dict(event=who + "_update", attempt=n, outcome="serialization_failure", sqlState="40001",
                     complete=True) for who, n in (("a", 1), ("b", 1), ("a", 2), ("a", 3))]
    if (info["status"] != "incomplete" or info["sql_state"] != "40001" or info["retry_exhausted"] != 1
            or not (folder / "incomplete").exists() or (folder / "history.json").exists()
            or (directory / "run").exists() or trace[1:] != expected):
        raise ValueError("Unexpected retry exhaustion evidence")


def verify_cleanup(node):
    tables = sql(node, "SELECT count(*) FROM information_schema.tables WHERE table_schema='dbtest'")
    if tables.splitlines()[-1] != "0":
        raise ValueError("Private tables not cleaned up")


def capture(output, image, server):
    with cluster(server) as (network, node, ids):
        write_json(output / "images.json", {"cli": image, "cockroachdb": server, "nodes": ids})
        for case in PLANS:
            plan = output / (case + ".json")
            shutil.copyfile(ROOT / "benchmarks/doctor-duty" / plan.name, plan)
            print("Collecting", case, flush=True)
            config = ["db.type=COCKROACHDB", "db.url=jdbc:postgresql://n1:26257,n2:26257,n3:26257/defaultdb"
                      "?sslmode=disable&socketTimeout=40&loadBalanceHosts=true",
                      "db.username=root", "db.password=", "db.isolation=" + LEVELS["ser"], "workload.skipgeneration=false"]
            flags = ["--collect-only", "--execute-plan", "/plan.json", "--sha256", sha256(plan)]
            if case == "serial":
                # Fail every explicit UPDATE, then use fresh sessions on this cluster for the normal plan.
                fault = config.copy()
                fault[1] += "&options=-cinject_retry_errors_enabled%3Dtrue"
                with cleanup_check(verify_cleanup, node):
                    try:
                        java(image, output / "exhausted", fault, flags, network, plan=plan, history_type="doctor-duty")
                    except subprocess.CalledProcessError:
                        validate_exhaustion(output / "exhausted")
                    else:
                        raise ValueError("Injected retries unexpectedly completed")
            with cleanup_check(verify_cleanup, node):
                java(image, output / "captures" / case, config, flags, network, plan=plan, history_type="doctor-duty")


def replay(case, events, capture):
    schedule, doctors = PLANS[case]
    initial = list(range(1, doctors + 1))
    active = initial.copy()
    attempts = dict(A=1, B=1)
    aborted, outcomes, reads = set(), {}, {}
    steps, failures = ["initial"], []

    def consume(name):
        actor = name[0].upper()
        doctor = 1 if actor == "A" else 2
        if actor in aborted:
            return
        event = events[len(steps)]
        steps.append(name)
        expected = dict(event=name, attempt=attempts[actor], complete=True)
        if event.get("outcome") == "serialization_failure":
            if name.endswith("_end") and not reads[actor]:
                raise ValueError("Cannot retry a business rollback")
            expected.update(outcome="serialization_failure", sqlState="40001")
            failures.append(dict(step=name, attempt=attempts[actor]))
            aborted.add(actor)
            reads.pop(actor, None)
        elif name.endswith("_update"):
            expected.update(doctor=doctor, affected=1)
        elif name.endswith("_count"):
            visible = [d for d in active if d != doctor]
            if name == "b_count" and schedule == "staggered" and attempts[actor] == 1 and event["onDuty"] != visible:
                visible = [d for d in initial if d != doctor]
            reads[actor] = visible
            expected.update(count=len(visible), onDuty=visible)
        else:
            outcomes[actor] = "committed" if reads[actor] else "rolled_back"
            if reads[actor]:
                active.remove(doctor)
            expected.update(outcome=outcomes[actor])
        if event != expected:
            raise ValueError(f"Unexpected {name} attempt or stale observation")

    for step in STEPS[schedule]:
        consume(step)
    for actor in "AB":
        while actor in aborted:
            aborted.remove(actor)
            attempts[actor] += 1
            if attempts[actor] > 3:
                raise ValueError("Retry limit exceeded")
            for op in ("update", "count", "end"):
                consume(actor.lower() + "_" + op)
    steps.append("final")
    diff = dict(input=dict(schedule=schedule, doctors=doctors), initial=initial,
                seen_by_a=reads["A"], seen_by_b=reads["B"], outcomes=outcomes,
                final_on_duty=active, covered=bool(active), attempts=attempts)
    if len(steps) != len(events) or attempts != capture["attempts"] or capture["max_attempts"] != 3:
        raise ValueError("Inconsistent attempts")
    # Reuse the original roster audit on the terminal attempts only.
    terminal = [dict(e) for e in events if "attempt" not in e or e["attempt"] == attempts[e["event"][0].upper()]]
    for event in terminal:
        event.pop("attempt", None)
    validate_rows(diff, terminal, capture)
    return steps, diff, failures


def validate_journal(folder, history):
    journal = folder / "commits.jsonl"
    if journal.exists():  # Earlier v2 archives predate commit journaling.
        expected = [dict(doctor=1 if e["event"] == "a_end" else 2, attempt=e["attempt"], phase=phase)
                    for e in history["events"] if e["event"].endswith("_end") and e["outcome"] != "rolled_back"
                    for phase in ("intent", e["outcome"])]
        if [json.loads(line) for line in journal.read_bytes().splitlines()] != expected:
            raise ValueError("Commit journal disagrees with terminal attempts")


def check(output, source, image, archived=None):
    validate_exhaustion(source / "exhausted")
    nodes = read(source / "images.json")["nodes"]
    if len(set(nodes)) != 3:
        raise ValueError("Expected three distinct nodes")
    results = []
    lines = ["# CockroachDB doctor duty at SERIALIZABLE", "",
             "Three SQL nodes. B starts at HIGH priority in the two concurrent cases. "
             "Reads and outcomes below are from the final attempts. Each 40001 invalidates the original schedule.", "",
             "Injected retries exhausted the three-attempt budget before the serial control. "
             "The failed capture has no checker input.", "",
             "| Plan | 40001 at | A sees | B sees | A outcome | B outcome | Final | PolySI | PolySER |",
             "| --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
    for case, (schedule, doctors) in PLANS.items():
        plan = source / (case + ".json")
        root = source / "captures" / case / "run"
        folder = root / "captures/capture-1"
        capture = read(folder / "capture.json")
        history = read(folder / "history.json")
        if (read(plan) != dict(template="doctor-duty/v1", input=dict(schedule=schedule, doctors=doctors))
                or history["format"] != "doctor-duty-history/v2"
                or capture.get("first_priority_B") != ("HIGH" if schedule == "concurrent" else None)
                or not capture["database_version"].startswith("CockroachDB ")
                or any(capture[f"session_{actor}_isolation"].lower() != "serializable"
                       or capture[f"session_{actor}_node"] not in nodes for actor in "AB")):
            raise ValueError("Unconfirmed server, isolation, plan or format")
        steps, diff, failures = replay(case, history["events"], capture)
        validate_journal(folder, history)
        h, version, _ = validate_schedule(root, plan, "ser", "COCKROACHDB", steps, diff["outcomes"],
                                          schedule_complete=not failures)
        directory = (archived or output) / "checks" / case
        actual = run_checks(directory, h, image, "doctor-duty", CHECKERS, archived)
        run = directory / "run"
        if read(run / "duty_diff.json") != diff:
            raise ValueError("Unexpected final attempt or roster")
        validate_versions(run / "duty_versions.txt", diff)
        if archived:
            target = output / "checks" / case / "run"
            target.mkdir(parents=True)
            shutil.copyfile(run / "duty_diff.json", target / "duty_diff.json")
        matched = serializable(diff) and diff["covered"] and actual == {"PolySI": "accept", "PolySER": "accept"}
        results.append(dict(case=case, database="COCKROACHDB", version=version, driver=capture["driver_version"],
                            jdbc_isolation=8, gateways=[capture["session_A_node"], capture["session_B_node"]],
                            plan_sha256=sha256(plan), history_sha256=sha256(h),
                            failures=failures, actual=actual, matched=matched, **diff))
        failed = ", ".join(f["step"] for f in failures) or "—"
        lines.append(f"| [{case}](checks/{case}/run/duty_diff.json) | {failed} | {diff['seen_by_a']} | "
                     f"{diff['seen_by_b']} | {diff['outcomes']['A']} | {diff['outcomes']['B']} | "
                     f"{diff['final_on_duty']} | {actual['PolySI']} | {actual['PolySER']} |")
        print(case, failed, actual, "OK" if matched else "MISMATCH", flush=True)
    write_json(output / "results.json", results)
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return all(row["matched"] for row in results)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", default="isovista:crdb")
    parser.add_argument("--output", type=Path, required=True)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--recheck", type=Path)
    mode.add_argument("--report-only", type=Path)
    args = parser.parse_args()
    output = args.output.resolve()
    output.mkdir(parents=True)
    if args.report_only:
        archive = args.report_only.resolve()
        return check(output, archive, None, archived=archive)
    image = docker_json("image", "inspect", args.image)[0]["Id"]
    if args.recheck:
        write_json(output / "images.json", {"cli": image, "recheck": True})
        return check(output, args.recheck.resolve(), image)
    capture(output, image, docker_json("image", "inspect", SERVER)[0]["Id"])
    return check(output, output, image)


if __name__ == "__main__":
    raise SystemExit(0 if main() else 1)
