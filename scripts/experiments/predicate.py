"""Capture and audit fixed predicate experiments with isolated JDBC and offline checker processes."""

import argparse
import json
import shutil
import subprocess
import sys
import time
from contextlib import contextmanager, nullcontext
from pathlib import Path

from evidence import sha256
from run import JAR, ROOT, docker_json, write_json

LEVELS = {"rc": "TRANSACTION_READ_COMMITTED", "rr": "TRANSACTION_REPEATABLE_READ",
          "ser": "TRANSACTION_SERIALIZATION"}


def read(path):
    return json.loads(path.read_bytes())


@contextmanager
def cleanup_check(cleanup, *args):
    try:
        yield
    except BaseException as original:
        try:
            cleanup(*args)
        except Exception as cleanup:
            message = f"Additional cleanup failure: {cleanup!r}"
            if hasattr(original, "add_note"):
                original.add_note(message)
            else:
                print(message, file=sys.stderr)
        raise
    else:
        cleanup(*args)


@contextmanager
def postgres(image):
    # No ports or external interfaces. Only the collecting process joins this network namespace.
    container = subprocess.check_output([
        "docker", "run", "--rm", "-d", "--network", "none", "--tmpfs", "/var/lib/postgresql/data",
        "-e", "POSTGRES_HOST_AUTH_METHOD=trust", image], text=True).strip()
    try:
        for _ in range(60):
            if subprocess.run(["docker", "exec", container, "pg_isready", "-h", "127.0.0.1", "-U", "postgres"],
                              stdout=subprocess.DEVNULL, timeout=10).returncode == 0:
                break
            time.sleep(1)
        else:
            raise RuntimeError("PostgreSQL did not become ready")
        yield container
        tables = subprocess.check_output(["docker", "exec", container, "psql", "-U", "postgres", "-Atc",
                                          "SELECT count(*) FROM pg_tables WHERE schemaname='dbtest'"], text=True)
        if tables.strip() != "0":
            raise ValueError("Predicate tables were not cleaned up")
    finally:
        subprocess.run(["docker", "stop", container], check=True, stdout=subprocess.DEVNULL, timeout=30)


def java(image, directory, properties, flags=(), network="none", *, plan=None, history=None, history_type="range"):
    directory.mkdir(parents=True)
    # Preserve partial captures and logs on failure, even after docker --rm.
    (directory / "work").mkdir()
    props = ["output.path=/out", "output.run_id=run", "history.type=" + history_type, *properties]
    (directory / "input.properties").write_text("\n".join(props) + "\n", encoding="ascii")
    mounts = []
    for file, target in ((plan, "plan"), (history, "history")):
        if file is not None:
            mounts.extend(["-v", f"{file}:/{target}.json:ro"])
    command = ["docker", "run", "--rm", "--init", "--network", network, "-w", "/out/work",
               "-e", "ISOVISTA_ROOT=/app", "-v", f"{directory}:/out", *mounts, "--entrypoint", "timeout",
               image, "-k", "5s", "180s", "java", "-jar", JAR, *flags, "/out/input.properties"]
    with (directory / "console.log").open("wb") as output:
        subprocess.run(command, stdout=output, stderr=subprocess.STDOUT, check=True)
    return read(directory / "run/run.json")


@contextmanager
def innodb(image, db_type):
    # Disposable tmpfs with no host ports. Only the CLI shares the server's loopback.
    mysql = db_type == "MYSQL"
    client = "mysql" if mysql else "mariadb"
    prefix = "MYSQL" if mysql else "MARIADB"
    empty = "MYSQL_ALLOW_EMPTY_PASSWORD" if mysql else "MARIADB_ALLOW_EMPTY_ROOT_PASSWORD"
    container = subprocess.check_output([
        "docker", "run", "--rm", "-d", "--network", "none", "--tmpfs", "/var/lib/mysql",
        "-e", empty + "=1", "-e", prefix + "_DATABASE=dbtest", image],
        text=True).strip()
    command = ["docker", "exec", container, client, "--protocol=tcp", "-h127.0.0.1", "-uroot", "-N", "dbtest", "-e"]
    try:
        for _ in range(90):
            if subprocess.run(command + ["SELECT 1"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                              timeout=10).returncode == 0:
                break
            if subprocess.run(["docker", "inspect", container], stdout=subprocess.DEVNULL,
                              stderr=subprocess.DEVNULL, timeout=10).returncode:
                raise RuntimeError(f"{db_type} stopped during startup")
            time.sleep(1)
        else:
            raise RuntimeError(f"{db_type} did not become ready")
        try:
            yield container
        finally:
            tables = subprocess.check_output(command + ["SHOW TABLES"], text=True, timeout=15)
            if tables.strip():
                raise ValueError(f"{db_type} predicate tables were not cleaned up")
    finally:
        stopped = subprocess.run(["docker", "stop", container], stdout=subprocess.DEVNULL,
                                 stderr=subprocess.PIPE, text=True, timeout=35)
        if stopped.returncode and "No such container" not in stopped.stderr:
            raise RuntimeError(stopped.stderr)


def collect(output, image, pg_image, cases, history_type, *, db_type=None):
    if db_type in ("MYSQL", "MARIA"):
        server = innodb(pg_image, db_type)
    else:
        server = postgres(pg_image) if pg_image else nullcontext()
    with server as container:
        for position, isolation in cases:
            directory = output / "captures" / f"{position}-{isolation}"
            plan = output / f"{position}.json"
            if db_type in ("MYSQL", "MARIA"):
                protocol = "mysql" if db_type == "MYSQL" else "mariadb"
                config = ["db.type=" + db_type, f"db.url=jdbc:{protocol}://127.0.0.1:3306/dbtest", "db.username=root"]
            elif container:
                config = ["db.type=POSTGRES-SAVE", "db.url=jdbc:postgresql://127.0.0.1:5432/postgres",
                          "db.username=postgres"]
            else:
                config = ["db.type=H2", "db.url=jdbc:h2:mem:predicate", "db.username=sa"]
            config.extend(["db.password=", "db.isolation=" + LEVELS[isolation], "workload.skipgeneration=false"])
            flags = ["--collect-only", "--execute-plan", "/plan.json", "--sha256", sha256(plan)]
            java(image, directory, config, flags, "container:" + container if container else "none",
                 plan=plan, history_type=history_type)


def validate_capture(directory, plan, isolation, change, *, db_type="POSTGRES-SAVE"):
    steps = ["initial", "a_read_1", change, "b_commit", "a_read_2", "a_commit"]
    return validate_schedule(directory, plan, isolation, db_type, steps, {"A": "committed", "B": "committed"})


def validate_schedule(directory, plan, isolation, db_type, steps, outcomes, *, schedule_complete=True):
    run = read(directory / "run.json")
    folder = directory / "captures/capture-1"
    capture = read(folder / "capture.json")
    history = folder / "history.json"
    digest = sha256(history)
    events = read(history)["events"]
    trace = [json.loads(line) for line in (folder / "trace.jsonl").read_bytes().splitlines()]
    if ((folder / "incomplete").exists() or run["status"] != "collected" or run["checker_results"]
            or len(run["captures"]) != 1 or capture["status"] != "complete"
            or capture["schedule_complete"] is not schedule_complete or capture["db_type"] != db_type
            or capture["outcomes"] != outcomes
            or capture["committed"] != list(outcomes.values()).count("committed") or capture["planned"] != len(outcomes)
            or capture["trace_sha256"] != sha256(folder / "trace.jsonl")
            or capture["requested_isolation"] != LEVELS[isolation]
            or capture["jdbc_isolation"] != {"rc": 2, "rr": 4, "ser": 8}[isolation]
            or not (sha256(plan) == capture["plan_sha256"] == run["captures"][0]["plan_sha256"]
                    == sha256(directory / "plans/point-1-history-1.json"))
            or not (digest == capture["history_sha256"] == run["history_sha256"]
                    == run["captures"][0]["history_sha256"])
            or [t["sequence"] for t in trace] != list(range(1, len(steps) + 1))
            or [t["observation"] for t in trace] != events
            or any(a["returned_ns"] > b["returned_ns"] for a, b in zip(trace, trace[1:]))
            or [e["event"] for e in events] != steps):
        raise ValueError(f"Incomplete or mismatched capture {directory}")
    return history, capture["database_version"], events


def run_checks(directory, history, image, history_type, checkers, archived):
    name = directory.name
    digest = sha256(history)
    config = ["db.type=NONE", "workload.skipgeneration=true", "history.path=/history.json",
              "checker.timeout_ms=60000", "checker.isolation=[" + ",".join(checkers.values()) + "]"]
    run = read(directory / "run/run.json") if archived else java(image, directory, config, history=history, history_type=history_type)
    checks = run["checker_results"]
    if (run["status"] != "completed" or run["history_source_sha256"] != digest
            or run["history_sha256"] != digest or sha256(directory / "run/history_source.json") != digest
            or len(checks) != len(checkers) or {c["checker"]: c["isolation"] for c in checks} != checkers
            or any(c["history_sha256"] != digest or c["resolved_isolation"] != (
                "SERIALIZABLE" if c["isolation"] == "POLYSI_SERIALIZABLE" else "SNAPSHOT_ISOLATION")
                   for c in checks)):
        raise ValueError(f"Checker or history mismatch for {name}")
    return {c["checker"]: c["status"] for c in checks}


def experiment(description, history_type, default_image, cases, check, *, allow_h2=False, allow_innodb=False):
    parser = argparse.ArgumentParser(description=description)
    parser.add_argument("--image", default=default_image)
    parser.add_argument("--output", type=Path, required=True)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--recheck", type=Path, help="Use existing captures without starting a database")
    mode.add_argument("--report-only", type=Path, help="Rebuild from a full capture and check archive without Docker")
    if allow_h2:
        mode.add_argument("--h2", action="store_true", help="Capture in embedded H2 instead of PostgreSQL")
    if allow_innodb:
        mode.add_argument("--mysql", dest="engine", action="store_const", const="MYSQL")
        mode.add_argument("--maria", dest="engine", action="store_const", const="MARIA")
    args = parser.parse_args()
    output = args.output.resolve()
    output.mkdir(parents=True)
    if args.report_only:
        archive = args.report_only.resolve()
        return 0 if check(output, archive, None, archived=archive) else 1
    image = docker_json("image", "inspect", args.image)[0]["Id"]
    source = args.recheck.resolve() if args.recheck else output
    if not args.recheck:
        engine = args.engine if allow_innodb else None
        tag = {"MYSQL": "mysql:9.3", "MARIA": "mariadb:11.4", None: "postgres:16-alpine"}[engine]
        server = None if allow_h2 and args.h2 else docker_json("image", "inspect", tag)[0]["Id"]
        for position in sorted({case[0] for case in cases}):
            shutil.copyfile(ROOT / "benchmarks" / history_type / f"{position}.json", output / f"{position}.json")
        write_json(output / "images.json", {"cli": image, (engine or "postgres").lower(): server})
        collect(output, image, server, cases, history_type, db_type=engine)
    else:
        write_json(output / "images.json", {"cli": image, "recheck": True})
    return 0 if check(output, source, image) else 1
