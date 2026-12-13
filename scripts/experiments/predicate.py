"""Capture and audit fixed predicate experiments with isolated JDBC and offline checker processes."""

import argparse
import json
import shutil
import subprocess
import time
from contextlib import contextmanager, nullcontext
from pathlib import Path

from analyze import sha256
from run import JAR, ROOT, docker_json, write_json

LEVELS = {"rc": "TRANSACTION_READ_COMMITTED", "rr": "TRANSACTION_REPEATABLE_READ"}


def read(path):
    return json.loads(path.read_bytes())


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


def collect(output, image, pg_image, cases, history_type):
    with (postgres(pg_image) if pg_image else nullcontext()) as container:
        for position, isolation in cases:
            directory = output / "captures" / f"{position}-{isolation}"
            plan = output / f"{position}.json"
            if container:
                config = ["db.type=POSTGRES-SAVE", "db.url=jdbc:postgresql://127.0.0.1:5432/postgres",
                          "db.username=postgres"]
            else:
                config = ["db.type=H2", "db.url=jdbc:h2:mem:predicate", "db.username=sa"]
            config.extend(["db.password=", "db.isolation=" + LEVELS[isolation], "workload.skipgeneration=false"])
            flags = ["--collect-only", "--execute-plan", "/plan.json", "--sha256", sha256(plan)]
            java(image, directory, config, flags, "container:" + container if container else "none",
                 plan=plan, history_type=history_type)


def validate_capture(directory, plan, isolation, change, *, db_type="POSTGRES-SAVE"):
    run = read(directory / "run.json")
    folder = directory / "captures/capture-1"
    capture = read(folder / "capture.json")
    history = folder / "history.json"
    digest = sha256(history)
    events = read(history)["events"]
    trace = [json.loads(line) for line in (folder / "trace.jsonl").read_bytes().splitlines()]
    if ((folder / "incomplete").exists() or run["status"] != "collected" or run["checker_results"]
            or len(run["captures"]) != 1 or capture["status"] != "complete"
            or capture["schedule_complete"] is not True or capture["db_type"] != db_type
            or capture["outcomes"] != {"A": "committed", "B": "committed"}
            or capture["committed"] != 2 or capture["planned"] != 2
            or capture["trace_sha256"] != sha256(folder / "trace.jsonl")
            or capture["requested_isolation"] != LEVELS[isolation]
            or capture["jdbc_isolation"] != {"rc": 2, "rr": 4}[isolation]
            or not (sha256(plan) == capture["plan_sha256"] == run["captures"][0]["plan_sha256"]
                    == sha256(directory / "plans/point-1-history-1.json"))
            or not (digest == capture["history_sha256"] == run["history_sha256"]
                    == run["captures"][0]["history_sha256"])
            or [t["sequence"] for t in trace] != list(range(1, 7))
            or [t["observation"] for t in trace] != events
            or any(a["returned_ns"] > b["returned_ns"] for a, b in zip(trace, trace[1:]))
            or [e["event"] for e in events] != ["initial", "a_read_1", change, "b_commit", "a_read_2", "a_commit"]):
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
            or any(c["history_sha256"] != digest or c["resolved_isolation"] != "SNAPSHOT_ISOLATION"
                   for c in checks)):
        raise ValueError(f"Checker or history mismatch for {name}")
    return {c["checker"]: c["status"] for c in checks}


def experiment(description, history_type, default_image, cases, check, *, allow_h2=False):
    parser = argparse.ArgumentParser(description=description)
    parser.add_argument("--image", default=default_image)
    parser.add_argument("--output", type=Path, required=True)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--recheck", type=Path, help="Use existing captures without starting PostgreSQL")
    mode.add_argument("--report-only", type=Path, help="Rebuild from a full capture and check archive without Docker")
    if allow_h2:
        mode.add_argument("--h2", action="store_true", help="Capture in embedded H2 instead of PostgreSQL")
    args = parser.parse_args()
    output = args.output.resolve()
    output.mkdir(parents=True)
    if args.report_only:
        archive = args.report_only.resolve()
        return 0 if check(output, archive, None, archived=archive) else 1
    image = docker_json("image", "inspect", args.image)[0]["Id"]
    source = args.recheck.resolve() if args.recheck else output
    if not args.recheck:
        pg = None if allow_h2 and args.h2 else docker_json("image", "inspect", "postgres:16-alpine")[0]["Id"]
        for position in sorted({case[0] for case in cases}):
            shutil.copyfile(ROOT / "benchmarks" / history_type / f"{position}.json", output / f"{position}.json")
        write_json(output / "images.json", {"cli": image, "postgres": pg})
        collect(output, image, pg, cases, history_type)
    else:
        write_json(output / "images.json", {"cli": image, "recheck": True})
    return 0 if check(output, source, image) else 1
