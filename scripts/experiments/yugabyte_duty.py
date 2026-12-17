"""Audit YSQL effective isolation and doctor duty on a disposable YugabyteDB node."""
import argparse
import re
import shutil
import subprocess
import time
from contextlib import contextmanager
from pathlib import Path

from doctor_duty import CASES, PLANS, CHECKERS, serializable, validate_versions
from cockroach_duty import replay, validate_journal
from predicate import run_checks, validate_schedule
from predicate import ROOT, LEVELS, cleanup_check, docker_json, java, read, sha256, write_json

SERVER = "yugabytedb/yugabyte:2025.1.0.0-b168"


def client(node):
    return ["docker", "exec", "-i", node, "timeout", "25", "bin/ysqlsh", "-h", "127.0.0.1",
            "-XqAt", "-v", "ON_ERROR_STOP=1", "-v", "VERBOSITY=verbose"]


def sql(node, stmt):
    return subprocess.check_output(client(node) + ["-c", stmt], text=True, timeout=30).strip()


@contextmanager
def server(image, enabled):
    node = subprocess.check_output([
        "docker", "run", "-d", "--network", "none", "--cpus=3", "--memory=4g", image,
        "bin/yugabyted", "start", "--advertise_address=127.0.0.1", "--base_dir=/tmp/yb",
        "--background=false", "--tserver_flags=yb_enable_read_committed_isolation=" + str(enabled).lower()
    ], text=True).strip()
    with cleanup_check(subprocess.check_output, ["docker", "rm", "-fv", node]):
        for _ in range(90):
            ready = subprocess.run(client(node) + ["-c", "SELECT 1"], capture_output=True, timeout=30)
            if ready.returncode == 0:
                break
            time.sleep(1)
        else:
            raise RuntimeError("YSQL did not become ready")
        yield node


def conflict(node):
    # Use the same row here. The duty plans only update distinct keys.
    sql(node, "CREATE TABLE conflict_probe (id INT PRIMARY KEY, v INT)")
    with cleanup_check(sql, node, "DROP TABLE conflict_probe"):
        sql(node, "INSERT INTO conflict_probe VALUES (1,0)")
        with subprocess.Popen(client(node), stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              stderr=subprocess.PIPE, text=True) as a:
            a.stdin.write("BEGIN ISOLATION LEVEL REPEATABLE READ;\n"
                          "SELECT v FROM conflict_probe WHERE id=1;\n")
            a.stdin.flush()
            if a.stdout.readline().strip() != "0":
                raise RuntimeError(a.stderr.read())
            if sql(node, "UPDATE conflict_probe SET v=2 WHERE id=1 RETURNING v") != "2":
                raise RuntimeError("Missing concurrent write")
            _, err = a.communicate("UPDATE conflict_probe SET v=1 WHERE id=1;\nCOMMIT;\n", timeout=30)
        match = re.search(r"ERROR:\s+([A-Z0-9]{5}):", err)
        if not a.returncode or not match or match[1] != "40001":
            raise RuntimeError("Expected serialization failure: " + err)
        final = sql(node, "SELECT v FROM conflict_probe WHERE id=1")
        sql(node, "UPDATE conflict_probe SET v=3 WHERE id=1")
        return dict(sql_state=match[1], final=final, recovered=sql(node, "SELECT v FROM conflict_probe WHERE id=1"))


def verify_cleanup(node):
    if sql(node, "SELECT count(*) FROM pg_tables WHERE schemaname='dbtest'") != "0":
        raise ValueError("Private YSQL tables remain")


def collect(node, image, folder, plan, iso):
    config = ["db.type=YUGABYTEDB", "db.url=jdbc:postgresql://127.0.0.1:5433/yugabyte?sslmode=disable",
              "db.username=yugabyte", "db.password=", "db.isolation=" + LEVELS[iso], "workload.skipgeneration=false"]
    flags = ["--collect-only", "--execute-plan", "/plan.json", "--sha256", sha256(plan)]
    with cleanup_check(verify_cleanup, node):
        java(image, folder, config, flags, "container:" + node, plan=plan, history_type="doctor-duty")


def validate_ysql(capture, iso):
    level = {"rc": "read committed", "rr": "repeatable read"}[iso]
    if ("-YB-" not in capture["database_version"] or any(
            capture[f"session_{actor}_{field}"].lower() != level
            for actor in "AB" for field in ("isolation", "effective"))):
        raise ValueError("Unconfirmed YSQL effective isolation")


def validate_controls(root):
    failure = root / "fallback/work/current/captures/capture-1"
    info = read(failure / "capture.json")
    if (info["status"] != "incomplete" or info["session_A_isolation"] != "read committed"
            or info["session_A_effective"] != "repeatable read" or info["jdbc_isolation"] != 2
            or info["db_type"] != "YUGABYTEDB" or not (failure / "incomplete").exists()
            or (failure / "history.json").exists() or (root / "fallback/run").exists()):
        raise ValueError("RC fallback was not isolated")
    if read(root / "conflict.json") != dict(sql_state="40001", final="2", recovered="3"):
        raise ValueError("Unexpected YSQL write conflict or recovery")


def capture(output, image, db):
    write_json(output / "images.json", {"cli": image, "yugabyte": db})
    for case in PLANS:
        shutil.copyfile(ROOT / "benchmarks/doctor-duty" / (case + ".json"), output / (case + ".json"))
    with server(db, False) as node:
        try:
            collect(node, image, output / "fallback", output / "skew.json", "rc")
        except subprocess.CalledProcessError:
            verify_cleanup(node)
        else:
            raise ValueError("RC fallback unexpectedly accepted")
    with server(db, True) as node:
        write_json(output / "conflict.json", conflict(node))
        validate_controls(output)
        for case, iso in CASES:
            if iso == "ser":
                continue
            print("Collecting", case, iso, flush=True)
            collect(node, image, output / "captures" / f"{case}-{iso}", output / (case + ".json"), iso)


def check(output, source, image, archived=None):
    results = []
    lines = ["# YugabyteDB doctor duty", "",
             "Each row shows final attempts. A 40001 means the original interleaving changed.",
             "The RC fallback was refused. The separate same-key conflict returned 40001 and recovered.", "",
             "| Case | 40001 at | A sees | B sees | A outcome | B outcome | Final | PolySI | PolySER |",
             "| --- | --- | --- | --- | --- | --- | --- | --- | --- |"]
    for case, iso in CASES:
        if iso == "ser":
            continue
        name = case + "-" + iso
        plan = source / (case + ".json")
        schedule, doctors = PLANS[case]
        root = source / "captures" / name / "run"
        folder = root / "captures/capture-1"
        info = read(folder / "capture.json")
        history = read(folder / "history.json")
        validate_ysql(info, iso)
        if (read(plan) != dict(template="doctor-duty/v1", input=dict(schedule=schedule, doctors=doctors))
                or history["format"] != "doctor-duty-history/v2" or not (folder / "commits.jsonl").is_file()):
            raise ValueError("Invalid YSQL plan, history or commit journal")
        steps, diff, failures = replay(case, history["events"], info)
        validate_journal(folder, history)
        h, version, _ = validate_schedule(root, plan, iso, "YUGABYTEDB", steps, diff["outcomes"],
                                          schedule_complete=not failures)
        directory = (archived or output) / "checks" / name
        actual = run_checks(directory, h, image, "doctor-duty", CHECKERS, archived)
        run = directory / "run"
        if read(run / "duty_diff.json") != diff:
            raise ValueError("Unconfirmed YSQL final attempts")
        validate_versions(run / "duty_versions.txt", diff)
        if archived:
            target = output / "checks" / name / "run"
            target.mkdir(parents=True)
            shutil.copyfile(run / "duty_diff.json", target / "duty_diff.json")
        expected = {"PolySI": "accept", "PolySER": "accept" if serializable(diff) else "reject"}
        results.append(dict(case=name, database="YUGABYTEDB", version=version, driver=info["driver_version"],
                            jdbc_isolation=info["jdbc_isolation"], effective=info["session_A_effective"],
                            plan_sha256=sha256(plan), history_sha256=sha256(h), failures=failures,
                            actual=actual, expected=expected, matched=actual == expected, **diff))
        failed = ", ".join(f["step"] for f in failures) or "-"
        lines.append(f"| [{name}](checks/{name}/run/duty_diff.json) | {failed} | {diff['seen_by_a']} | "
                     f"{diff['seen_by_b']} | {diff['outcomes']['A']} | {diff['outcomes']['B']} | "
                     f"{diff['final_on_duty']} | {actual['PolySI']} | {actual['PolySER']} |")
        print(name, failed, actual, flush=True)
    write_json(output / "results.json", results)
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return all(row["matched"] for row in results)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", default="isovista:yb")
    parser.add_argument("--output", type=Path, required=True)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--recheck", type=Path)
    mode.add_argument("--report-only", type=Path)
    args = parser.parse_args()
    output = args.output.resolve()
    output.mkdir(parents=True)
    source = (args.recheck or args.report_only or output).resolve()
    image = None if args.report_only else docker_json("image", "inspect", args.image)[0]["Id"]
    if not args.report_only and not args.recheck:
        capture(output, image, docker_json("image", "inspect", SERVER)[0]["Id"])
    validate_controls(source)
    if "yugabyte" not in read(source / "images.json"):
        raise ValueError("Missing YugabyteDB deployment")
    return check(output, source, image, archived=source if args.report_only else None)


if __name__ == "__main__":
    raise SystemExit(0 if main() else 1)
