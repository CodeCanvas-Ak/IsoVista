"""Cross-group DQL writes through a leader crash and a lost commit reply."""
import json
from http.client import RemoteDisconnected

from dgraph_cluster import ALL, LOCAL, docker, membership, placement, split_tablets, topology
from dgraph_tx import Tx
from predicate import read, sha256, write_json

QUERY = "{ rows(func: has(doctor)) { uid doctor active } flags(func: has(active)) { uid } }"


def verify_groups(snapshot, before=None, down=None):
    voters, leaders = membership(snapshot, multi=True, down=down)
    fields = placement(snapshot)
    if len(set(fields.values())) != 2 or not snapshot["state"]["cid"]:
        raise ValueError("Duty predicates do not span both groups")
    if before is not None:
        old, _ = membership(before, multi=True)
        if (old != voters or fields != placement(before)
                or before["state"]["cid"] != snapshot["state"]["cid"]):
            raise ValueError("Unexpected Dgraph membership or tablet change")
    return leaders


def check_stopped(state, leader):
    if (state["host"] != leader or state["status"] != "exited"
            or state["exit_code"] != 137 or state["oom"] is not False):
        raise ValueError("Unconfirmed leader crash")


def verify_receipt(receipt, start):
    reply = receipt["upstream"]
    txn = reply["extensions"]["txn"]
    commit = txn["commit_ts"]
    if (receipt["client_error"] != "RemoteDisconnected" or receipt["status"] != 200
            or reply.get("errors") or reply["data"]["code"] != "Success" or txn.get("aborted")
            or type(txn["start_ts"]) is not int or txn["start_ts"] != start
            or type(commit) is not int or commit <= start):
        raise ValueError("Missing independent commit evidence")
    return commit


def exercise(step):
    # The same transaction code consumes either live responses or the offline journal.
    def post(*args):
        return step("http", LOCAL, *args)

    split = step("topology")
    verify_groups(split)
    fields = placement(split)
    predicates = {f"{group}-0-{key}" for key, group in fields.items()}

    def stage(writer, uid, number, active):
        data = writer.mutate({"set": [dict(uid=uid, doctor=number, active=active)]})
        if set(writer.preds) != predicates:
            raise ValueError("Mutation did not span the expected data groups")
        return data

    def observe(alpha, number, active, after):
        tx = Tx(lambda *args: step("http", alpha + ":8080", *args))
        result = tx.query(QUERY)
        expected = (dict(rows=[], flags=[]) if number is None else
                    dict(rows=[dict(uid=uid, doctor=number, active=active)], flags=[dict(uid=uid)]))
        if (result != expected or tx.start_ts <= after
                or (number is not None and (type(result["rows"][0]["doctor"]) is not int
                                            or result["rows"][0]["active"] is not active))):
            raise ValueError("Stale, missing or partial multi-group write")
        tx.abort()
        return tx.start_ts

    seed = Tx(post)
    uid = stage(seed, "_:probe", 1, True)["uids"]["probe"]
    seeded = seed.commit()
    before = step("topology")
    leaders = verify_groups(before, split)
    # The bridge shares a0's network namespace. Crash the other group's elected leader.
    voters, _ = membership(before, multi=True)
    gid = next(g for g in leaders if g != voters["a0"][0])
    leader = leaders[gid]
    check_stopped(step("kill", leader), leader)
    elected = verify_groups(step("topology", leader), before, leader)[gid]
    live = observe(elected, 1, True, seeded)
    write = Tx(lambda *args: step("http", elected + ":8080", *args))
    stage(write, uid, 77, False)
    committed = write.commit()
    if write.start_ts <= live:
        raise ValueError("Outage write predates the new leader's read")
    check_stopped(step("inspect", leader), leader)
    if step("start", leader) != leader:
        raise ValueError("Wrong Alpha restarted")
    verify_groups(step("topology"), before)
    reads = {a: observe(a, 77, False, committed) for a in ALL}

    # Only the relay sees the server's receipt. The writer gets a transport failure.
    receipts = []

    def lost_reply(path, body, kind):
        if not path.startswith("/commit?"):
            return post(path, body, kind)
        receipt = step("disconnect", LOCAL, path, body, kind)
        if receipt["client_error"] != "RemoteDisconnected":
            raise ValueError("Commit reply was not lost")
        receipts.append(receipt)
        raise RemoteDisconnected()

    uncertain = Tx(lost_reply)
    stage(uncertain, uid, 88, True)
    try:
        uncertain.commit()
    except RemoteDisconnected:
        if uncertain.state != "unknown" or len(receipts) != 1 or uncertain.start_ts <= max(reads.values()):
            raise ValueError("Ambiguous commit was retried or misclassified")
    else:
        raise ValueError("Writer unexpectedly acknowledged commit")
    receipt_ts = verify_receipt(receipts[0], uncertain.start_ts)
    observed = observe(elected, 88, True, receipt_ts)
    recovery = Tx(post)
    stage(recovery, uid, 99, False)
    recovered = recovery.commit()
    if recovery.start_ts <= observed:
        raise ValueError("Recovery did not follow reconciliation")
    last = observe(leader, 99, False, recovered)
    cleanup = Tx(post)
    cleanup.mutate({"delete": [dict(uid=uid, doctor=None, active=None)]})
    removed = cleanup.commit()
    if cleanup.start_ts <= last:
        raise ValueError("Cleanup predates recovery")
    observe("a0", None, None, removed)
    return dict(group=gid, leader=leader, elected=elected, fields=fields, uid=uid, seed_commit=seeded,
                outage_commit=committed, endpoint_reads=reads, client_outcome=uncertain.state,
                relay_commit=receipt_ts, observed=observed, recovered=recovered, removed=removed)


def collect_faults(output, nodes, request):
    marker = output / "incomplete"
    marker.touch()
    split_tablets(request)

    def perform(action, *args):
        if action == "topology":
            return topology(request, multi=True, down=args[0] if args else None)
        if action in ("http", "disconnect"):
            return request(*args, cut=action == "disconnect")
        name, = args
        node = nodes[name]
        if action == "start":
            if docker("start", node) != node:
                raise RuntimeError("Restart failed")
            return name
        if action == "kill" and docker("kill", "--signal=KILL", node) != node:
            raise RuntimeError("Leader did not exit")
        data = json.loads(docker("inspect", "-f", "{{json .State}}", node))
        return dict(host=docker("inspect", "-f", "{{.Config.Hostname}}", node), status=data["Status"],
                    exit_code=data["ExitCode"], oom=data["OOMKilled"])

    path = output / "faults.jsonl"
    with path.open("x", encoding="utf-8") as log:
        def record(*args):
            value = perform(*args)
            print(json.dumps([args, value]), file=log, flush=True)
            return value

        result = exercise(record)
    write_json(output / "outage.json", dict(result, sha256=sha256(path)))
    marker.unlink()
    return result


def replay_faults(source):
    path = source / "faults.jsonl"
    summary = read(source / "outage.json")
    if (source / "incomplete").exists() or sha256(path) != summary["sha256"]:
        raise ValueError("Missing or changed fault evidence")
    records = iter(path.read_text(encoding="utf-8").splitlines())

    def replay(*args):
        line = next(records, None)
        if line is None:
            raise ValueError("Truncated fault journal")
        call, value = json.loads(line)
        if call != list(args):
            raise ValueError("Fault replay request differs from capture")
        return value

    result = exercise(replay)
    if next(records, None) is not None or dict(result, sha256=summary["sha256"]) != summary:
        raise ValueError("Fault audit differs from capture")
    return result
