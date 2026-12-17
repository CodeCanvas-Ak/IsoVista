"""Compare doctor duty on TiDB with optimistic and pessimistic transactions."""
import argparse
import re
import shutil
import subprocess
import time
import uuid
from contextlib import ExitStack, contextmanager
from pathlib import Path

from doctor_duty import PLANS, check
from predicate import cleanup_check, ROOT, LEVELS, docker_json, java, read, sha256, write_json

IMAGES = {name: f"pingcap/{name}:v8.5.3" for name in ("pd", "tikv", "tidb")}
IMAGES["client"] = "mysql:9.3"


def docker(*args):
    return subprocess.check_output(["docker", *args], text=True, timeout=45).strip()


@contextmanager
def cluster(images):
    with ExitStack() as cleanup:
        net = "shift-" + uuid.uuid4().hex
        docker("network", "create", "--internal", net)
        cleanup.callback(docker, "network", "rm", net)
        nodes = []

        def start(name, image, *args):
            node = docker("run", "-d", "--network", net, "--network-alias", name,
                          "--cpus=2", "--memory=1700m", "-e", "GOMAXPROCS=2", images[image], *args)
            cleanup.callback(docker, "rm", "-fv", node)
            nodes.append(node)
            return node

        start("pd", "pd", "--name=pd", "--client-urls=http://0.0.0.0:2379",
              "--advertise-client-urls=http://pd:2379", "--peer-urls=http://0.0.0.0:2380",
              "--advertise-peer-urls=http://pd:2380", "--initial-cluster=pd=http://pd:2380")
        for n in range(3):
            start(f"kv{n}", "tikv", "--pd=pd:2379", "--addr=0.0.0.0:20160",
                  f"--advertise-addr=kv{n}:20160", "--data-dir=/tmp/store")
        start("sql", "tidb", "-store=tikv", "-path=pd:2379", "-advertise-address=sql")
        client = start("client", "client", "sleep", "infinity")

        def query(statement):
            return docker("exec", client, "mysql", "-hsql", "-P4000", "-uroot",
                          "--connect-timeout=3", "-NBe", statement)

        for _ in range(90):
            for node in nodes:
                if docker("inspect", "-f", "{{.State.Running}}", node) != "true":
                    state = docker("inspect", "-f", "{{json .State}}", node)
                    docker("logs", "--tail", "12", node)
                    raise RuntimeError(state)
            try:
                if query("SELECT count(*) FROM information_schema.tikv_store_status WHERE store_state_name='Up'") == "3":
                    break
            except subprocess.CalledProcessError:
                pass
            time.sleep(1)
        else:
            raise RuntimeError("TiDB cluster did not become ready")
        yield net, query, client


def conflict(client, query, mode):
    """A separate same-key control. The duty plans deliberately write different rows."""
    cmd = ["docker", "exec", "-i", client, "timeout", "30", "mysql", "-hsql", "-P4000", "-uroot",
           "-NB", "--unbuffered"]
    table = "test.probe_" + uuid.uuid4().hex
    query(f"CREATE TABLE {table} (id INT PRIMARY KEY, v INT)")
    with cleanup_check(query, f"DROP TABLE {table}"):
        query(f"INSERT INTO {table} VALUES (1,0)")
        begin = (f"SET SESSION tidb_txn_mode='{mode}'; SET SESSION tidb_retry_limit=0; "
                 "SET SESSION innodb_lock_wait_timeout=2; BEGIN;\n")
        with subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                              stderr=subprocess.PIPE, text=True) as a:
            a.stdin.write(begin + f"UPDATE {table} SET v=1 WHERE id=1;\nSELECT v FROM {table} WHERE id=1;\n")
            a.stdin.flush()
            if a.stdout.readline().strip() != "1":
                raise RuntimeError(a.stderr.read())
            b = subprocess.run(cmd, input=begin + f"UPDATE {table} SET v=2 WHERE id=1;\nCOMMIT;\n",
                               capture_output=True, text=True, timeout=35)
            _, error = a.communicate("COMMIT;\n", timeout=35)
        if bool(a.returncode) == bool(b.returncode):
            raise RuntimeError("Expected exactly one failed session: " + error + b.stderr)
        failed, message = ("A", error) if a.returncode else ("B", b.stderr)
        match = re.search(r"ERROR (\d+) \((\w+)\) at line (\d+)", message)
        if not match:
            raise RuntimeError(error + b.stderr)
        final = int(query(f"SELECT v FROM {table} WHERE id=1"))
        query(f"UPDATE {table} SET v=3 WHERE id=1")
        recovered = int(query(f"SELECT v FROM {table} WHERE id=1"))
        return dict(mode=mode, failed=failed, code=int(match[1]), sql_state=match[2],
                    line=int(match[3]), final=final, recovered=recovered)


def verify_cleanup(query):
    if query("SELECT count(*) FROM information_schema.tables WHERE table_schema='dbtest'") != "0":
        raise ValueError("Private tables remain")


def collect(output, images, net, query, mode):
    output.mkdir()
    write_json(output / "images.json", dict(images, mode=mode))
    config = ["db.type=TIDB-" + mode.upper(), "db.url=jdbc:mysql://sql:4000/test?useSSL=false&connectTimeout=5000",
              "db.username=root", "db.password=", "db.isolation=" + LEVELS["rr"], "workload.skipgeneration=false"]
    for case in PLANS:
        print("Collecting", mode, case, flush=True)
        plan = output / (case + ".json")
        shutil.copyfile(ROOT / "benchmarks/doctor-duty" / plan.name, plan)
        flags = ["--collect-only", "--execute-plan", "/plan.json", "--sha256", sha256(plan)]
        with cleanup_check(verify_cleanup, query):
            java(images["cli"], output / "captures" / (case + "-rr"), config, flags, net,
                 plan=plan, history_type="doctor-duty")


def validate_control(name, control):
    # mysql batch errors report the line of the failing statement. A commits on line 4, B updates on line 2.
    actor, line, code, final = ("A", 4, 9007, 2) if name == "optimistic" else ("B", 2, 1205, 1)
    if control != dict(mode=name, failed=actor, line=line, code=code, sql_state="HY000", final=final, recovered=3):
        raise ValueError(f"Unexpected same-row control: {control}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", default="isovista:tidb")
    parser.add_argument("--output", type=Path, required=True)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--recheck", type=Path)
    mode.add_argument("--report-only", type=Path)
    args = parser.parse_args()
    output = args.output.resolve()
    output.mkdir(parents=True)
    source = (args.recheck or args.report_only or output).resolve()
    modes = ("optimistic", "pessimistic")
    image = None if args.report_only else docker_json("image", "inspect", args.image)[0]["Id"]
    if not args.recheck and not args.report_only:
        images = {k: docker_json("image", "inspect", tag)[0]["Id"] for k, tag in IMAGES.items()}
        images["cli"] = image
        with cluster(images) as (net, query, client):
            for name in modes:
                write_json(output / (name + ".json"), conflict(client, query, name))
                collect(output / name, images, net, query, name)
    passed = True
    for name in modes:
        control = read(source / (name + ".json"))
        print(control, flush=True)
        validate_control(name, control)
        if read(source / name / "images.json")["mode"] != name:
            raise ValueError("Invalid mode or recovery")
        if source != output:
            write_json(output / (name + ".json"), control)
        (output / name).mkdir(exist_ok=True)
        passed &= check(output / name, source / name, image, archived=source / name if args.report_only else None)
    first, second = [read(output / name / "results.json") for name in modes]
    lines = ["# TiDB at REPEATABLE READ", "",
             "The same-row control observed optimistic commit conflict 9007 and pessimistic UPDATE timeout 1205. "
             "Both tables accepted a subsequent write. The duty plans below update distinct rows.", "",
             "| Mode | PolySI accepts | PolySER rejects | Empty shifts |",
             "| --- | --- | --- | --- |"]
    for name, rows in zip(modes, (first, second)):
        lines.append(f"| [{name}]({name}/report.md) | {sum(r['actual']['PolySI']=='accept' for r in rows)} | "
                     f"{sum(r['actual']['PolySER']=='reject' for r in rows)} | {sum(not r['covered'] for r in rows)} |")
    if [r["plan_sha256"] for r in first] != [r["plan_sha256"] for r in second]:
        raise ValueError("Different plan bytes between modes")
    same = sum(a["history_sha256"] == b["history_sha256"] for a, b in zip(first, second))
    lines.extend(["", f"Identical captured histories across modes: {same}/{len(first)}."])
    (output / "report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return passed


if __name__ == "__main__":
    raise SystemExit(0 if main() else 1)
