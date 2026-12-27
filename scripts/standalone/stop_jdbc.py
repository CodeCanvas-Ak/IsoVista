"""Run the Web stop path against a disposable local PostgreSQL server."""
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


def exercise(base, container, password):
    def sql(query):
        return docker("exec", container, "psql", "-U", "postgres", "-Atc", query)

    def request(path, method="GET", body=None):
        data = json.dumps(body).encode() if body else None
        req = Request(base + path, data, {"Content-Type": "application/json"}, method=method)
        with urlopen(req, timeout=45) as response:
            return json.load(response)

    def launch(count):
        return request("/run", "POST", {
            "db.type": "POSTGRES-SAVE", "db.username": "postgres", "db.password": password,
            "db.url": f"jdbc:postgresql://127.0.0.1:{port}/postgres?ApplicationName=stop_probe",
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
        command = ["docker", "exec", container, "pg_isready", "-U", "postgres", "-h", "127.0.0.1"]
        return subprocess.run(command, stdout=subprocess.DEVNULL, timeout=5).returncode == 0

    def check_cleanup():
        wait_for(lambda: sql("SELECT count(*) FROM pg_stat_activity WHERE application_name='stop_probe'") == "0", 5)
        remaining = sql("SELECT tablename FROM pg_tables WHERE schemaname='dbtest' ORDER BY tablename")
        if remaining != "keep_me":
            raise RuntimeError("Unexpected tables after cleanup: " + remaining)

    wait_for(ready)
    sql("CREATE SCHEMA dbtest; CREATE TABLE dbtest.keep_me (id int)")
    port = docker("port", container, "5432/tcp").split(":")[-1]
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
    jar = Path(sys.argv[1]).resolve(strict=True)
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
        container = docker("run", "--rm", "-d", "-p", "127.0.0.1::5432", "-e",
                           "POSTGRES_PASSWORD=" + password, "postgres:16-alpine")
        try:
            exercise(f"http://127.0.0.1:{sock.getsockname()[1]}", container, password)
        finally:
            docker("rm", "-f", container)
            server.should_exit = True
            thread.join(10)


if __name__ == "__main__":
    main()
