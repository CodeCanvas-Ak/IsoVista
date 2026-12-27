"""Run the Web stop path against disposable local JDBC databases."""
import argparse
from contextlib import chdir
import json
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tempfile
import threading
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen

import uvicorn


def docker(*args):
    return subprocess.check_output(["docker", *args], text=True, timeout=90).strip()


def wait_for(check, seconds=45):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        value = check()
        if value:
            return value
        time.sleep(.1)
    raise TimeoutError(check.__name__)


IMAGES = {"postgres": "postgres:16-alpine", "mysql": "mysql:9.3", "mariadb": "mariadb:11.4"}


def exercise(base, engine, password):
    pg = engine == "postgres"
    port = 5432 if pg else 3306
    settings = ["-e", "POSTGRES_PASSWORD=" + password] if pg else [
        "-e", "MYSQL_ROOT_PASSWORD=" + secrets.token_hex(16),
        "-e", "MYSQL_USER=stop_probe", "-e", "MYSQL_PASSWORD=" + password,
        "-e", "MYSQL_DATABASE=dbtest",
    ]
    options = [] if pg else ["--performance-schema=ON", "--performance-schema-instrument=wait/lock/metadata/sql/mdl=ON"]
    container = docker("run", "--rm", "-d", "-p", f"127.0.0.1::{port}", *settings, IMAGES[engine], *options)
    try:
        mapped = docker("port", container, f"{port}/tcp").split(":")[-1]
        check_database(base, engine, container, password, mapped)
    finally:
        docker("rm", "-f", container)


def check_database(base, engine, container, password, port):
    pg = engine == "postgres"
    kind = {"postgres": "POSTGRES-SAVE", "mysql": "MYSQL", "mariadb": "MARIA"}[engine]
    if pg:
        url = f"jdbc:postgresql://127.0.0.1:{port}/postgres?ApplicationName=stop_probe"
    else:
        url = f"jdbc:{engine}://127.0.0.1:{port}/dbtest"
        if engine == "mysql":
            url += "?allowPublicKeyRetrieval=true&sslMode=DISABLED"

    def client(query):
        if pg:
            return ["sh", "-ec", 'PGPASSWORD="$POSTGRES_PASSWORD" exec psql -h127.0.0.1 -U postgres -Atc "$1"',
                    "probe", query]
        return ["sh", "-ec", 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec "$1" -h127.0.0.1 -uroot -NBe "$2"',
                "probe", engine, query]

    def sql(query):
        return docker("exec", container, *client(query))

    def request(path, method="GET", body=None):
        data = json.dumps(body).encode() if body else None
        req = Request(base + path, data, {"Content-Type": "application/json"}, method=method)
        with urlopen(req, timeout=45) as response:
            return json.load(response)

    def launch(count):
        return request("/run", "POST", {
            "db.type": kind, "db.username": "postgres" if pg else "stop_probe",
            "db.password": password, "db.url": url,
            "db.isolation": "TRANSACTION_READ_COMMITTED", "workload.type": "general",
            "workload.history": 1, "workload.session": 2, "workload.transaction": count,
            "workload.operation": 4, "workload.readproportion": .5, "workload.key": 256,
            "workload.seed": 42, "workload.distribution": "uniform", "workload.skipgeneration": False,
            "checker.isolation": "READ_COMMITTED", "profiler.enable": False,
        })["run_uid"]

    def status(uid):
        return request("/run/" + uid)["status"]

    def locked():
        if status(uid) not in ("Pending", "Running"):
            raise RuntimeError(request("/run/" + uid))
        if not pg:
            return sql("""SELECT DISTINCT l.OBJECT_NAME FROM performance_schema.metadata_locks l
                JOIN performance_schema.threads t ON l.OWNER_THREAD_ID=t.THREAD_ID
                JOIN information_schema.innodb_trx x ON x.trx_mysql_thread_id=t.PROCESSLIST_ID
                WHERE t.PROCESSLIST_USER='stop_probe' AND l.OBJECT_SCHEMA='dbtest'
                AND l.OBJECT_NAME LIKE 'variables_%' AND l.LOCK_STATUS='GRANTED'
                AND l.LOCK_TYPE='SHARED_WRITE' AND x.trx_rows_modified > 0""")
        return sql("""SELECT DISTINCT c.relname FROM pg_stat_activity a
            JOIN pg_locks l ON l.pid=a.pid JOIN pg_class c ON c.oid=l.relation
            WHERE a.application_name='stop_probe' AND c.relkind='r' AND c.relname LIKE 'variables_%'
            AND l.mode='RowExclusiveLock' AND l.granted AND a.query LIKE 'UPDATE %'""")

    def archived(uid, expected):
        folder = Path("result", uid)
        manifest = "completed" if expected == "Finished" else "stopped"
        for name, state in (("metadata.json", expected), ("run.json", manifest)):
            doc = json.loads((folder / name).read_text(encoding="utf8"))
            if doc["status"] != state or doc["run_id"] != uid:
                raise RuntimeError(doc)
        if status(uid) != expected or Path("workspaces", uid).exists():
            raise RuntimeError(request("/run/" + uid))

    def ready():
        command = ["docker", "exec", container, *client("SELECT 1")]
        return subprocess.run(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=5).returncode == 0

    def check_cleanup():
        sessions = ("SELECT count(*) FROM pg_stat_activity WHERE application_name='stop_probe'" if pg else
                    "SELECT count(*) FROM information_schema.processlist WHERE user='stop_probe'")
        wait_for(lambda: sql(sessions) == "0", 5)
        remaining = sql("SELECT table_name FROM information_schema.tables WHERE table_schema='dbtest' ORDER BY table_name")
        if remaining != "keep_me":
            raise RuntimeError("Unexpected tables after cleanup: " + remaining)

    wait_for(ready)
    sql("CREATE SCHEMA IF NOT EXISTS dbtest; CREATE TABLE dbtest.keep_me (id int)")
    uid = launch(12000)
    table = wait_for(locked)
    start = time.monotonic()
    request("/stop?run=" + uid, "PUT")
    print(uid, table, "stop ms", round(1000 * (time.monotonic() - start)))
    archived(uid, "Stopped")
    try:
        request("/stop?run=" + uid, "PUT")
    except HTTPError as error:
        if error.code != 409:
            raise
    else:
        raise RuntimeError("Duplicate stop accepted")
    check_cleanup()
    print("JDBC sessions closed, private table dropped, unrelated table preserved")
    next_uid = launch(2)
    wait_for(lambda: status(next_uid) not in ("Pending", "Running"))
    archived(next_uid, "Finished")
    print(next_uid, "Finished")
    check_cleanup()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    parser.add_argument("--engine", choices=[*IMAGES, "all"], default="postgres")
    args = parser.parse_args()
    jar = args.jar.resolve(strict=True)
    sys.path.insert(0, str(Path.cwd()))
    password = secrets.token_hex(16)
    with tempfile.TemporaryDirectory() as work, socket.socket() as sock, chdir(work):
        from backend import main as backend
        backend.dbtest_path = str(jar)
        sock.bind(("127.0.0.1", 0))
        server = uvicorn.Server(uvicorn.Config(backend.app, log_level="warning"))
        thread = threading.Thread(target=server.run, kwargs={"sockets": [sock]}, daemon=True)
        thread.start()
        wait_for(lambda: server.started)
        try:
            for engine in (IMAGES if args.engine == "all" else [args.engine]):
                print("Testing", IMAGES[engine], flush=True)
                exercise(f"http://127.0.0.1:{sock.getsockname()[1]}", engine, password)
        finally:
            server.should_exit = True
            thread.join(10)


if __name__ == "__main__":
    main()
