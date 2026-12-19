"""Disposable Dgraph replicas and the observations used to check group membership."""
import json
import subprocess
import time
import uuid
from contextlib import ExitStack, contextmanager
from pathlib import Path

VERSION = "v24.1.4"
SERVER = "dgraph/dgraph:" + VERSION
ALPHAS = ["a0", "a1", "a2"]
ALL = [*ALPHAS, "a3", "a4", "a5"]
LOCAL = "127.0.0.1:8080"


def docker(*args):
    return subprocess.check_output(["docker", *args], timeout=60, text=True).strip()


@contextmanager
def cluster(server, client, multi=False):
    with ExitStack() as cleanup:
        net = "shift-" + uuid.uuid4().hex
        docker("network", "create", "--internal", net)
        cleanup.callback(docker, "network", "rm", net)

        def start(name, *args):
            node = docker("run", "-d", "--network", net, "--network-alias", name, "--hostname", name,
                          server, "dgraph", *args)
            cleanup.callback(docker, "rm", "-fv", node)
            return node

        start("zero", "zero", "--my=zero:5080", "--replicas=3", "--rebalance_interval=1h")
        nodes = {a: start(a, "alpha", f"--my={a}:7080", "--zero=zero:5080",
                          "--cache", "size-mb=256") for a in (ALL if multi else ALPHAS)}
        bridge = Path(__file__).with_name("dgraph_http.py").resolve()
        cmd = ["docker", "run", "--rm", "-i", "--network", "container:" + nodes["a0"],
               "-v", f"{bridge}:/bridge.py:ro", "--entrypoint", "python3", client, "/bridge.py"]
        with subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as child:
            def request(host, path, body=None, kind="application/json", cut=False):
                child.stdin.write(json.dumps([host, path, body, kind, cut]) + "\n")
                child.stdin.flush()
                reply = json.loads(child.stdout.readline())
                if "error" in reply:
                    raise RuntimeError(reply["error"])
                return reply["response"]

            yield nodes, request


def membership(snapshot, *, multi, down=None):
    """Require three voters and one live leader per group, with stable server identities."""
    groups = snapshot["state"]["groups"]
    nodes = ALL if multi else ALPHAS
    if set(groups) != ({"1", "2"} if multi else {"1"}):
        raise ValueError("Wrong number of data groups")
    leaders, voters = {}, {}
    for gid, group in groups.items():
        members = group["members"]
        if len(members) != 3:
            raise ValueError("Expected three replicas per group")
        for key, member in members.items():
            name = member["addr"].removesuffix(":7080")
            if (name not in nodes or member["addr"] != name + ":7080" or name in voters
                    or member["id"] != key or member["groupId"] != int(gid)
                    or member["learner"] is not False or type(member["leader"]) is not bool):
                raise ValueError("Invalid voting member")
            voters[name] = (gid, key)
            if member["leader"]:
                if name == down or gid in leaders:
                    raise ValueError("Missing or conflicting leader election")
                leaders[gid] = name
    if set(leaders) != set(groups) or len({v[1] for v in voters.values()}) != len(nodes):
        raise ValueError("Leader election or membership incomplete")
    health = [(row["address"], row["group"], row["version"], row["status"])
              for row in snapshot["health"] if row["instance"] == "alpha"]
    expected = [(name + ":7080", gid, VERSION, "unhealthy" if name == down else "healthy")
                for name, (gid, _) in voters.items()]
    if sorted(health) != sorted(expected):
        raise ValueError("Replica health does not match Zero")
    return voters, leaders


def topology(request, *, multi=False, down=None):
    error = None
    for _ in range(60):
        try:
            snapshot = dict(state=request("zero:6080", "/state"), health=request(LOCAL, "/health?all"))
            voters, _ = membership(snapshot, multi=multi, down=down)
            # Zero can list a restarted Alpha before its HTTP server is ready.
            if all(request(a + ":8080", "/query", "{q(func:has(value)){uid}}",
                           "application/dql").get("data") is not None for a in voters if a != down):
                return snapshot
        except (RuntimeError, KeyError, TypeError, ValueError) as exc:
            error = exc
        time.sleep(1)
    raise RuntimeError("Dgraph replication groups did not become ready") from error


def create_schema(request):
    schema = "doctor: int .\nactive: bool .\nvalue: int ."
    for _ in range(15):
        reply = request(LOCAL, "/alter", schema, "application/dql")
        if reply.get("data", {}).get("code") == "Success":
            return
        time.sleep(1)
    raise RuntimeError(f"Schema creation failed: {reply}")


def placement(snapshot):
    result = {}
    for gid, group in snapshot["state"]["groups"].items():
        for name in ("doctor", "active"):
            key = "0-" + name
            tablet = group["tablets"].get(key)
            if tablet is not None:
                if (name in result or tablet["groupId"] != int(gid) or tablet["predicate"] != key
                        or tablet["remove"] is not False or tablet["readOnly"] is not False):
                    raise ValueError("Unstable tablet assignment")
                result[name] = gid
    if set(result) != {"doctor", "active"}:
        raise ValueError("Missing duty tablet")
    return result


def split_tablets(request):
    topology(request, multi=True)
    create_schema(request)
    snapshot = topology(request, multi=True)
    tablets = placement(snapshot)
    if tablets["doctor"] == tablets["active"]:
        # Explicit placement, even when Zero initially assigned both to one group.
        other = "2" if tablets["doctor"] == "1" else "1"
        request("zero:6080", "/moveTablet?tablet=doctor&group=" + other)
    for _ in range(30):
        try:
            if len(set(placement(dict(state=request("zero:6080", "/state"))).values())) == 2:
                return
        except ValueError:
            pass
        time.sleep(1)
    raise RuntimeError("Did not observe two writable duty tablets in distinct groups")
