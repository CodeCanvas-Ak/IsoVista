"""Collect four controlled range histories and check their exact bytes with the database stopped."""

import argparse
import json
import shutil
import subprocess
import time
from contextlib import contextmanager
from pathlib import Path

from analyze import sha256
from run import JAR, ROOT, docker_json, write_json

CASES = [(position, level) for position in ("inside", "outside") for level in ("rc", "rr")]
LEVELS = {"rc": "TRANSACTION_READ_COMMITTED", "rr": "TRANSACTION_REPEATABLE_READ"}
CHECKERS = {"RangeSnapshot": "RANGE_SNAPSHOT_ISOLATION", "Viper": "VIPER_SNAPSHOT_ISOLATION"}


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
            raise ValueError("Range tables were not cleaned up")
    finally:
        subprocess.run(["docker", "stop", container], check=True, stdout=subprocess.DEVNULL, timeout=30)


def java(image, directory, properties, flags=(), network="none", *, plan=None, history=None):
    directory.mkdir(parents=True)
    # Preserve partial captures and logs on failure, even after docker --rm.
    (directory / "work").mkdir()
    props = ["output.path=/out", "output.run_id=run", "history.type=range", *properties]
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


def collect(output, image, pg_image):
    with postgres(pg_image) as container:
        for position, isolation in CASES:
            directory = output / "captures" / f"{position}-{isolation}"
            plan = output / f"{position}.json"
            config = ["db.type=POSTGRES-SAVE", "db.url=jdbc:postgresql://127.0.0.1:5432/postgres",
                      "db.username=postgres", "db.password=", "db.isolation=" + LEVELS[isolation],
                      "workload.skipgeneration=false"]
            flags = ["--collect-only", "--execute-plan", "/plan.json", "--sha256", sha256(plan)]
            java(image, directory, config, flags, "container:" + container, plan=plan)


def validate(directory, plan, isolation):
    run = read(directory / "run.json")
    folder = directory / "captures/capture-1"
    capture = read(folder / "capture.json")
    history = folder / "history.json"
    digest = sha256(history)
    events = read(history)["events"]
    trace = [json.loads(line) for line in (folder / "trace.jsonl").read_bytes().splitlines()]
    if ((folder / "incomplete").exists() or run["status"] != "collected" or run["checker_results"]
            or len(run["captures"]) != 1 or capture["status"] != "complete"
            or capture["schedule_complete"] is not True or capture["db_type"] != "POSTGRES-SAVE"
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
            or [e["event"] for e in events] != ["initial", "a_read_1", "b_insert", "b_commit", "a_read_2", "a_commit"]):
        raise ValueError(f"Incomplete or mismatched capture {directory}")
    p = read(plan)
    inside = p["lower"] <= p["insert"]["id"] <= p["upper"]
    if (inside != (plan.stem == "inside") or p["initial"] != events[0]["rows"] or p["insert"] != events[2]["inserted"]
            or events[2]["affected_rows"] != 1
            or any((e["lower"], e["upper"]) != (p["lower"], p["upper"]) for e in (events[1], events[4]))
            or any(e["complete"] is not True or len(e["rows"]) != e["row_count"]
                   for e in (events[0], events[1], events[4]))):
        raise ValueError(f"Observation disagrees with plan {plan}")
    return history, capture["database_version"]


def show(items):
    return ", ".join(f"({r['id']}, {r['val']})" for r in items) or "∅"


def check(output, source, image, *, archived=None):
    rows = []
    for position, isolation in CASES:
        name = f"{position}-{isolation}"
        plan = source / f"{position}.json"
        history, version = validate(source / "captures" / name / "run", plan, isolation)
        directory = (archived or output) / "checks" / name
        digest = sha256(history)
        config = ["db.type=NONE", "workload.skipgeneration=true", "history.path=/history.json",
                  "checker.timeout_ms=60000", "checker.isolation=[" + ",".join(CHECKERS.values()) + "]"]
        run = read(directory / "run/run.json") if archived else java(image, directory, config, history=history)
        checks = run["checker_results"]
        if (run["status"] != "completed" or run["history_source_sha256"] != digest
                or run["history_sha256"] != digest or sha256(directory / "run/history_source.json") != digest
                or len(checks) != len(CHECKERS) or {c["checker"]: c["isolation"] for c in checks} != CHECKERS
                or any(c["history_sha256"] != digest or c["resolved_isolation"] != "SNAPSHOT_ISOLATION"
                       for c in checks)):
            raise ValueError(f"Checker or history mismatch for {name}")
        events = read(history)["events"]
        first, second = events[1]["rows"], events[4]["rows"]
        p = read(plan)
        initial = [r for r in p["initial"] if p["lower"] <= r["id"] <= p["upper"]]
        phantom = position == "inside" and isolation == "rc"
        after = sorted(initial + [p["insert"]], key=lambda r: r["id"]) if phantom else initial
        expected = "reject" if phantom else "accept"
        actual = {c["checker"]: c["status"] for c in checks}
        match = first == initial and second == after and all(v == expected for v in actual.values())
        rows.append(dict(case=name, postgres=version, history_sha256=digest, first=first, second=second,
                         expected_si=expected, actual=actual, matched=match))
        print(name, first, second, actual, "OK" if match else "MISMATCH", flush=True)
    write_json(output / "results.json", rows)
    lines = ["# PostgreSQL range reads under snapshot isolation checks", "",
             "Both checkers read the frozen history after the temporary database stopped.",
             "RC may expose the insert. A rejection here is relative to snapshot isolation.", "",
             "| Case | First (id, value) | Second (id, value) | Expected SI | RangeSnapshot | Viper | Matched |",
             "| --- | --- | --- | --- | --- | --- | --- |"]
    for row in rows:
        case = row["case"]
        if archived:
            target = output / "checks" / case / "run"
            target.mkdir(parents=True)
            shutil.copyfile(archived / "checks" / case / "run/history_source.json", target / "history_source.json")
        lines.append(f"| [{case}](checks/{case}/run/history_source.json) | {show(row['first'])} | "
                     f"{show(row['second'])} | {row['expected_si']} | {row['actual']['RangeSnapshot']} | "
                     f"{row['actual']['Viper']} | {row['matched']} |")
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return all(r["matched"] for r in rows)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", default="isovista:range")
    parser.add_argument("--output", type=Path, required=True)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--recheck", type=Path, help="Use existing captures without starting PostgreSQL")
    mode.add_argument("--report-only", type=Path, help="Rebuild from a full capture and check archive without Docker")
    args = parser.parse_args()
    output = args.output.resolve()
    output.mkdir(parents=True)
    if args.report_only:
        archive = args.report_only.resolve()
        return 0 if check(output, archive, None, archived=archive) else 1
    image = docker_json("image", "inspect", args.image)[0]["Id"]
    source = args.recheck.resolve() if args.recheck else output
    if not args.recheck:
        pg = docker_json("image", "inspect", "postgres:16-alpine")[0]["Id"]
        for position in ("inside", "outside"):
            shutil.copyfile(ROOT / "benchmarks/range" / f"{position}.json", output / f"{position}.json")
        write_json(output / "images.json", {"cli": image, "postgres": pg})
        collect(output, image, pg)
    else:
        write_json(output / "images.json", {"cli": image, "recheck": True})
    return 0 if check(output, source, image) else 1


if __name__ == "__main__":
    raise SystemExit(main())
