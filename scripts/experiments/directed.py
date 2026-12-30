"""Compile register behaviour goals into paired transactions and cross-session gates."""
import argparse
import hashlib
import json
from collections import Counter
from pathlib import Path

import yaml

from protocol import CAPABILITIES, check_group

GENERATOR = "directed/v1"
RC = "TRANSACTION_READ_COMMITTED"
RR = "TRANSACTION_REPEATABLE_READ"
SER = "TRANSACTION_SERIALIZATION"
# Stable bit positions form the synthesis recipe stored in historyIndex.
BEHAVIOURS = ("initial_read", "own_write_read", "same_session_read", "other_session_read",
              "stable_reread", "changed_reread", "multi_session_write")
GOALS = BEHAVIOURS + ("lost_update", "write_skew")


def compact(value):
    return json.dumps(value, separators=(",", ":"), allow_nan=False).encode("ascii")


def synthesize(goals, seed=0):
    goals = set(goals)
    if not goals or goals - set(GOALS) or type(seed) is not int or not -2**63 <= seed < 2**63:
        raise ValueError("Expected supported goals and a signed 64-bit seed")
    recipe = sum(1 << i for i, name in enumerate(GOALS) if name in goals)
    frames = []
    keys = 0

    def key():
        nonlocal keys
        keys += 1
        return keys

    # Symbolic steps are (key, expected read value). None denotes a write.
    # Gates are (waiting side, operation, peer signal), where zero denotes commit.
    if "changed_reread" in goals:
        k = key()
        frames.append(([(k, 0), (k, 1)], [(k, None), (k, 1)], [(1, 1, 1), (0, 2, 0)]))
    if "lost_update" in goals:
        k = key()
        frames.append(([(k, 0), (k, None)], [(k, 0), (k, None)], [(1, 1, 1), (0, 2, 1), (1, 2, 0)]))
    if "write_skew" in goals:
        a, b = key(), key()
        frames.append(([(b, 0), (a, None)], [(a, 0), (b, None)], [(0, 2, 1), (1, 2, 1)]))
    if goals & {"own_write_read", "other_session_read", "multi_session_write", "same_session_read"}:
        k = key()
        frames.append(([(k, None), (k, 1)], [(k, 1), (k, None)], [(1, 1, 0)]))
        if "same_session_read" in goals:
            # The second session reads its preceding transaction's committed version.
            other = key()
            frames.append(([(other, 0), (other, 0)], [(k, 2), (k, 2)], [(0, 1, 0)]))
    if ("stable_reread" in goals and "same_session_read" not in goals) or (
            "initial_read" in goals and not goals & {"changed_reread", "lost_update", "write_skew",
                                                       "same_session_read"}):
        k = key()
        frames.append(([(k, 0), (k, 0)], [(k, None), (k, 1)], [(1, 1, 0)]))

    sessions, schedule, reads = [], [], {}
    versions = Counter()
    for side in range(2):
        txns = []
        for index, frame in enumerate(frames, 1):
            tid = side * len(frames) + index
            steps = []
            for pos, (symbol, value) in enumerate(frame[side], 1):
                k = (symbol - 1 + seed) % keys + 1
                if value is None:
                    versions[k] += 1
                    steps.append(dict(type="WRITE", key=k, value=versions[k]))
                else:
                    steps.append(dict(type="READ", key=k))
                    reads[tid, pos] = value
            txns.append(dict(id=tid, operations=steps))
            for waiter, pos, signal in frame[2]:
                if waiter == side:
                    schedule.append(dict(before_txn=tid, before_op=pos,
                                         after_txn=(1 - side) * len(frames) + index, after_op=signal))
        sessions.append(dict(id=side + 1, transactions=txns))
    params = dict(sessions=2, transactions=len(frames), operations=2, readRatio=len(reads) / (4 * len(frames)),
                  keys=keys, distribution="uniform", seed=seed)
    identity = hashlib.sha256(compact([GENERATOR, params, recipe, sessions])).hexdigest()
    plan = dict(version=1, template="rw-register/v1", generator=GENERATOR, parameters=params,
                distributionParameters="", historyIndex=recipe, instanceId=identity,
                planSeed=int.from_bytes(bytes.fromhex(identity[:16]), "big", signed=True), waits=[], sessions=sessions)
    return plan, schedule, reads


def expected(goals, level, spec):
    if level not in (RC, RR, SER):
        raise ValueError("Unsupported database isolation")
    if set(goals) & {"changed_reread", "lost_update"}:
        if level != RC:
            raise ValueError("Changed rereads and lost updates require READ COMMITTED")
        return "reject"
    if "write_skew" in goals:
        if level == SER:
            raise ValueError("A scheduled rollback invalidates the write-skew control")
        if spec == "SERIALIZABLE":
            return "reject"
    return "accept"


ANOMALIES = {"changed_reread", "lost_update", "write_skew"}


def serial_control(plan):
    first, second = plan["sessions"]
    gate = dict(before_txn=second["transactions"][0]["id"], before_op=1,
                after_txn=first["transactions"][-1]["id"], after_op=0)
    values, reads = Counter(), {}
    for session in (first, second):
        for txn in session["transactions"]:
            for pos, step in enumerate(txn["operations"], 1):
                key = step["key"]
                if step["type"] == "WRITE":
                    values[key] = step["value"]
                else:
                    reads[txn["id"], pos] = values[key]
    return [gate], reads


def decode(plan, schedule):
    if not isinstance(plan.get("parameters"), dict) or "seed" not in plan["parameters"]:
        raise ValueError("Invalid directed parameters")
    mask = plan.get("historyIndex")
    if type(mask) is not int or not 0 < mask < 1 << len(GOALS):
        raise ValueError("Invalid directed recipe")
    goals = [name for i, name in enumerate(GOALS) if mask & (1 << i)]
    original, gates, reads = synthesize(goals, plan["parameters"]["seed"])
    if compact(original) != compact(plan):
        raise ValueError("Directed operations differ from recipe")
    if compact(gates) == compact(schedule):
        return goals, reads, False
    control, serial_reads = serial_control(plan)
    if ANOMALIES.intersection(goals) and compact(control) == compact(schedule):
        return goals, serial_reads, True
    raise ValueError("Directed gates differ from recipe")


def verify_trace(plan, schedule, events, isolation):
    goals, reads, _ = decode(plan, schedule)
    expected(goals, isolation, "SNAPSHOT_ISOLATION")
    ops, waits, commits = {}, {}, {}
    for event in events:
        if event.get("attempt", 0) != 0:
            raise ValueError("Directed transaction retried")
        kind = event["record_type"]
        if kind in ("operation", "wait"):
            slot = event["txn_id"], event["op_id"]
            table = ops if kind == "operation" else waits
            if slot in table or event["start_ns"] > event["end_ns"]:
                raise ValueError("Invalid directed event")
            table[slot] = event
        elif kind == "transaction":
            if event["status"] != "committed" or event["txn_id"] in commits:
                raise ValueError("Directed transaction did not commit once")
            commits[event["txn_id"]] = event["end_ns"]
    txns = {txn["id"]: txn for session in plan["sessions"] for txn in session["transactions"]}
    if set(commits) != set(txns) or len(ops) != sum(len(txn["operations"]) for txn in txns.values()):
        raise ValueError("Incomplete directed trace")
    if set(waits) != {(g["before_txn"], g["before_op"]) for g in schedule}:
        raise ValueError("Missing or extra directed waits")
    for gate in schedule:
        slot = gate["before_txn"], gate["before_op"]
        peer, signal = gate["after_txn"], gate["after_op"]
        end = ops[peer, signal]["end_ns"] if signal else commits[peer]
        if not end <= waits[slot]["end_ns"] <= ops[slot]["start_ns"]:
            raise ValueError("Directed gate did not precede operation")
    for session in plan["sessions"]:
        last = 0
        for txn in session["transactions"]:
            tid = txn["id"]
            for i, step in enumerate(txn["operations"], 1):
                event = ops[tid, i]
                if (event["start_ns"] < last or event["value"] != reads.get((tid, i), step.get("value"))
                        or event["key"] != step["key"] or event["type"] != step["type"].lower()):
                    raise ValueError(f"Directed observation mismatch at {tid}/{i}")
                last = event["end_ns"]
            if last > commits[tid]:
                raise ValueError("Directed commit before completion")
            last = commits[tid]
    return list(reads.values())


def materialize(directory, goals, seed, audit=False):
    plan, gates, _ = synthesize(goals, seed)
    result = {}
    if not audit:
        directory.mkdir(parents=True, exist_ok=False)
    for name, value in (("plan", plan), ("schedule", gates)):
        path = directory / (name + ".json")
        data = compact(value) + b"\n"
        if audit:
            if path.read_bytes() != data:
                raise ValueError(f"Changed directed {name}")
        else:
            path.write_bytes(data)
        result[name] = path.as_posix()
        result[name + "_sha256"] = hashlib.sha256(data).hexdigest()
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("goals", choices=GOALS, nargs="+")
    parser.add_argument("--target", choices=[RC, RR, SER], default=RC)
    parser.add_argument("--seed", type=int, default=0)
    parser.add_argument("--image", required=True)
    parser.add_argument("--paired", action="store_true", help="also run the same operations in session order")
    parser.add_argument("--checkers", nargs="+", default=["PolySI", "SMT_SI", "Viper"])
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    check_group(args.checkers, capture=True)
    verdict = expected(args.goals, args.target, CAPABILITIES[args.checkers[0]]["resolved_isolation"])
    if args.paired and not ANOMALIES.intersection(args.goals):
        parser.error("--paired requires changed_reread, lost_update or write_skew")
    root = args.output.resolve()
    files = materialize(root, args.goals, args.seed)
    config = dict(schema_version=2, image=args.image, capture=dict(db_type="POSTGRES-SAVE", connection_ref="pg_test"),
                  budget=dict(timeout_ms=240000, cpus=1, memory_mib=2048), repeats=3, checkers=args.checkers,
                  input_sha256={"directed": {k: files[k + "_sha256"] for k in ("plan", "schedule")}},
                  cases=[dict(id="directed", expected=verdict, db_isolation=args.target,
                              plan=files["plan"], schedule=files["schedule"])])
    if args.paired:
        plan = json.loads(Path(files["plan"]).read_bytes())
        data = compact(serial_control(plan)[0]) + b"\n"
        control = root / "serial.json"
        control.write_bytes(data)
        config["cases"].append(dict(config["cases"][0], id="serial", schedule=control.as_posix(), expected="accept"))
        config["input_sha256"]["serial"] = dict(plan=files["plan_sha256"], schedule=hashlib.sha256(data).hexdigest())
    (root / "experiment.yaml").write_text(yaml.safe_dump(config), encoding="utf-8")
