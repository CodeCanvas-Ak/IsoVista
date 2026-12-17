"""Collect doctor duty and same-key write conflicts on one OceanBase CE MySQL tenant."""
import argparse
import re
import shutil
import subprocess
import time
import uuid
from contextlib import ExitStack, contextmanager
from pathlib import Path

from doctor_duty import CASES, PLANS, check
from predicate import LEVELS, ROOT, cleanup_check, docker_json, java, read, sha256, write_json

SERVER = "oceanbase/oceanbase-ce@sha256:eaa2c3b3513fa21e4a658f197c1deb93c9d6b6eb742cfa5ef0f085f82b9cec54"
CLIENT = ["obclient", "-h127.0.0.1", "-P2881", "-uroot@test", "--connect-timeout=3", "-NB"]
CONTROL_LEVELS = ("READ-COMMITTED", "REPEATABLE-READ", "SERIALIZABLE")


def docker(*args):
    return subprocess.check_output(["docker", *args], text=True, timeout=45).strip()


@contextmanager
def tenant(image):
    # The image's deployment tool needs an interface even for a single node.
    with ExitStack() as cleanup:
        net = "shift-" + uuid.uuid4().hex
        docker("network", "create", "--internal", net)
        cleanup.callback(docker, "network", "rm", net)
        node = docker("run", "-d", "--network", net, "-e", "MODE=mini", "-e", "OB_TENANT_NAME=test", image)
        cleanup.callback(docker, "rm", "-fv", node)

        def query(sql):
            return docker("exec", node, *CLIENT, "-e", sql)

        for _ in range(150):
            if docker("inspect", "-f", "{{.State.Running}}", node) != "true":
                break
            if "boot success!" in docker("logs", "--tail", "8", node):
                if query("SELECT @@ob_compatibility_mode, effective_tenant_id()>1") == "MYSQL\t1":
                    yield node, query
                    return
                break
            time.sleep(2)
        raise RuntimeError(docker("logs", "--tail", "16", node))


def conflict(node, query, level):
    table = "test.probe_" + uuid.uuid4().hex
    query(f"CREATE TABLE {table} (id INT PRIMARY KEY, v INT)")
    with cleanup_check(query, f"DROP TABLE {table}"):
        query(f"INSERT INTO {table} VALUES (1,0)")
        cmd = ["docker", "exec", "-i", node, "timeout", "30", *CLIENT, "--unbuffered"]
        with subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              stderr=subprocess.PIPE, text=True) as a:
            a.stdin.write(f"SET SESSION TRANSACTION ISOLATION LEVEL {level.replace('-', ' ')}; BEGIN;\n"
                          f"SELECT @@session.tx_isolation,v FROM {table} WHERE id=1;\n")
            a.stdin.flush()
            initial = a.stdout.readline().strip()
            if initial != level + "\t0":
                raise RuntimeError(f"Unexpected snapshot {initial!r}")
            query(f"UPDATE {table} SET v=2 WHERE id=1")
            if query(f"SELECT v FROM {table} WHERE id=1") != "2":
                raise RuntimeError("B's commit was not visible")
            _, error = a.communicate(f"UPDATE {table} SET v=1 WHERE id=1;\nCOMMIT;\n", timeout=35)
        match = re.search(r"ERROR (\d+) \((\w+)\) at line (\d+)", error)
        if a.returncode and not match:
            raise RuntimeError("Expected a stale write error: " + error)
        final = int(query(f"SELECT v FROM {table} WHERE id=1"))
        query(f"UPDATE {table} SET v=3 WHERE id=1")
        recovered = int(query(f"SELECT v FROM {table} WHERE id=1"))
        result = dict(level=level, final=final, recovered=recovered)
        if a.returncode:
            result.update(code=int(match[1]), sql_state=match[2], line=int(match[3]))
        return result


def validate_controls(controls):
    # Line 3 is the stale UPDATE. A commit error or connection failure is a different outcome.
    expected = [dict(level="READ-COMMITTED", final=1, recovered=3)]
    expected.extend(dict(level=level, code=6235, sql_state="25000", line=3, final=2, recovered=3)
                    for level in CONTROL_LEVELS[1:])
    if controls != expected:
        raise ValueError(f"Unexpected OceanBase same-key controls: {controls}")


def verify_cleanup(query):
    if query("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='dbtest' "
             "OR (table_schema='test' AND table_name LIKE 'probe_%')") != "0":
        raise ValueError("Private tables remain")


def collect(output, image):
    server = docker_json("image", "inspect", SERVER)[0]["Id"]
    write_json(output / "images.json", dict(oceanbase=server, cli=image))
    for case in PLANS:
        shutil.copy(ROOT / "benchmarks/doctor-duty" / (case + ".json"), output)
    with tenant(server) as (node, query):
        controls = []
        for level in CONTROL_LEVELS:
            with cleanup_check(verify_cleanup, query):
                controls.append(conflict(node, query, level))
        write_json(output / "controls.json", controls)
        validate_controls(controls)
        for case, iso in CASES:
            print("Collecting", case, iso, flush=True)
            plan = output / (case + ".json")
            config = ["db.type=OCEANBASE", "db.url=jdbc:mysql://127.0.0.1:2881/test?useSSL=false&connectTimeout=5000",
                      "db.username=root@test", "db.password=", "db.isolation=" + LEVELS[iso],
                      "workload.skipgeneration=false"]
            flags = ["--collect-only", "--execute-plan", "/plan.json", "--sha256", sha256(plan)]
            with cleanup_check(verify_cleanup, query):
                java(image, output / "captures" / (case + "-" + iso), config, flags, "container:" + node,
                     plan=plan, history_type="doctor-duty")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", default="isovista:ob")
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
    controls = read(source / "controls.json")
    validate_controls(controls)
    if "oceanbase" not in read(source / "images.json"):
        raise ValueError("Missing OceanBase image")
    if source != output:
        write_json(output / "controls.json", controls)
    return check(output, source, image, archived=source if args.report_only else None)


if __name__ == "__main__":
    raise SystemExit(0 if main() else 1)
