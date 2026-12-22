"""Disposable local YDB server and native Query Service client."""
import hashlib
import subprocess
import time
from contextlib import ExitStack, contextmanager

IMAGE = "ydbplatform/local-ydb@sha256:9e46fd45875551a75bcf34d0bb9ca0baa1d8763a4ccf2070af45f4467c4b7402"
MODE = "QuerySerializableReadWrite"
PROBE = "QuerySnapshotReadWrite"


def fingerprint(value):
    if not value:
        raise RuntimeError("Missing native identity")
    return hashlib.sha256(value.encode()).hexdigest()


def docker(*args):
    return subprocess.check_output(["docker", *args], timeout=120, text=True).strip()


def cleanup(label):
    # Also covers a lost docker run reply. Only remove containers owned by this capture.
    for node in docker("ps", "-aq", "--no-trunc", "--filter", "label=" + label).splitlines():
        docker("rm", "-fv", node)


@contextmanager
def connect(table, output):
    import ydb

    with ExitStack() as stack:
        label = "isovista.duty=" + table
        stack.callback(cleanup, label)
        node = docker("run", "-d", "--label", label, "--hostname", "localhost", "--memory=3g",
                      "-p", "127.0.0.1::2136", "-e", "GRPC_PORT=2136", IMAGE)
        for _ in range(60):
            if subprocess.run(["docker", "exec", node, "/health_check"], timeout=15,
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0:
                break
            time.sleep(1)
        else:
            raise RuntimeError("Local YDB did not become ready")
        endpoint = "grpc://" + docker("port", node, "2136/tcp")
        config = ydb.DriverConfig(endpoint=endpoint, database="/local", credentials=ydb.AnonymousCredentials(),
                                  disable_discovery=True, grpc_lb_policy_name="pick_first",
                                  channel_options=[("grpc.enable_http_proxy", 0)])
        driver = stack.enter_context(ydb.Driver(config))
        driver.wait(timeout=20)
        settings = ydb.BaseRequestSettings().with_timeout(15)
        actors, active = {}, {}
        for key in "OAB":
            session = actors[key] = ydb.QuerySession(driver).create(settings)
            stack.callback(session.delete, settings)

        def execute(actor, command):
            session = actors[actor]
            result = dict(session=fingerprint(session.session_id))
            if command == "VERSION":
                return dict(result, image=IMAGE, version=docker("exec", node, "/ydbd", "-V"))
            if command == "TABLE EXISTS":
                entries = driver.scheme_client.list_directory("/local", settings=settings).children
                return dict(result, exists=any(item.name == table for item in entries))
            tx = active.get(actor)
            if tx is not None:
                result["tx"] = fingerprint(tx.tx_id)
            try:
                if command.startswith("BEGIN "):
                    if tx is not None:
                        raise RuntimeError("Transaction still active")
                    mode = ydb.QuerySnapshotReadWrite() if command == "BEGIN " + PROBE else ydb.QuerySerializableReadWrite()
                    result["mode"] = type(mode).__name__
                    tx = active[actor] = session.transaction(mode).begin(settings)
                    result["tx"] = fingerprint(tx.tx_id)
                elif command in ("COMMIT", "ROLLBACK"):
                    if command == "COMMIT":
                        tx.commit(settings)
                    else:
                        tx.rollback(settings)
                    del active[actor]
                    result["ack"] = command
                else:
                    context = session if actor == "O" else active[actor]
                    result["rows"] = [list(map(dict, r.rows)) for r in context.execute(command, settings=settings)]
            except (ydb.BadRequest, ydb.Aborted) as error:
                active.pop(actor, None)
                result.update(status=error.status.value, issues=[i.issue_code for i in error.issues],
                              unsupported=any("Writes aren't supported for Snapshot Isolation" in i.message
                                              for i in error.issues))
            return result

        yield "ydb " + ydb.__version__, execute
