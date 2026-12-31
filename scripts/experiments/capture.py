"""Capture one PostgreSQL execution per case, then freeze the committed register histories."""

import json
import os
import re
import shutil
import subprocess
import uuid
from collections import defaultdict, deque

import directed
import version_order as vo
import dependency_graph as graph
from evidence import load, sha256, verify_evidence, verify_inputs
from protocol import CAPABILITIES, CAPTURE_INPUTS

ISOLATIONS = {
    "TRANSACTION_READ_COMMITTED": (2, [0, 1], "reject"),
    "TRANSACTION_REPEATABLE_READ": (4, [0, 0], "accept"),
    "TRANSACTION_SERIALIZATION": (8, [0, 0], "accept"),
}

_REPEAT_READ_SHAPE = [
    (1, [(1, [("READ", 1, None), ("READ", 1, None)])]),
    (2, [(2, [("WRITE", 1, 1), ("READ", 1, None)])]),
]
_WRITE_SKEW_SHAPE = [
    (1, [(1, [("READ", 1, None), ("READ", 2, None), ("WRITE", 1, 1)])]),
    (2, [(2, [("READ", 1, None), ("READ", 2, None), ("WRITE", 2, 1)])]),
]


_UPDATE_SHAPE = [
    (sid, [(sid, [("READ", 1, None), ("WRITE", 1, sid)])]) for sid in (1, 2)
]
_SHARED_READS = [
    dict(before_txn=2, before_op=1, after_txn=1, after_op=1),
    dict(before_txn=1, before_op=2, after_txn=2, after_op=1),
    dict(before_txn=2, before_op=2, after_txn=1, after_op=0),
]
_SERIAL_UPDATES = [dict(before_txn=2, before_op=1, after_txn=1, after_op=0)]


def witness_kind(sessions, schedule=None):
    shape = [
        (s["id"], [(t["id"], [(op["type"], op["key"], op.get("value")) for op in t["operations"]])
                   for t in s["transactions"]])
        for s in sessions
    ]
    if shape == _UPDATE_SHAPE:
        if schedule == _SHARED_READS:
            return "shared-read"
        if schedule == _SERIAL_UPDATES:
            return "serial-update"
        raise ValueError("Unsupported update schedule")
    if shape == _REPEAT_READ_SHAPE:
        return "repeat-read"
    if shape == _WRITE_SKEW_SHAPE:
        return "write-skew"
    return None


def controlled_expectation(kind, isolation, spec):
    if kind in ("shared-read", "serial-update"):
        if isolation != "TRANSACTION_READ_COMMITTED":
            raise ValueError("Update controls require READ COMMITTED")
        return "accept" if kind == "serial-update" else "reject"
    if kind == "repeat-read":
        return ISOLATIONS[isolation][2]
    if kind == "write-skew":
        if isolation not in ("TRANSACTION_REPEATABLE_READ", "TRANSACTION_READ_COMMITTED"):
            raise ValueError(f"Write-skew schedule requires RC or RR isolation, got {isolation}")
        return "reject" if spec == "SERIALIZABLE" else "accept"
    raise ValueError("Unsupported controlled register plan")


def validate(config, root):
    source = config["capture"]
    if (not isinstance(source, dict) or set(source) != {"db_type", "connection_ref"}
            or source["db_type"] != "POSTGRES-SAVE" or not isinstance(source["connection_ref"], str)
            or not re.fullmatch("[a-z][a-z0-9_]{0,47}", source["connection_ref"])):
        raise ValueError("Capture requires POSTGRES-SAVE and a local connection_ref")
    spec = CAPABILITIES[config["checkers"][0]]["resolved_isolation"]
    for case in config["cases"]:
        keys = {"id", "plan", "db_isolation", "expected"}
        if (set(case) not in (keys, keys | {"schedule"}, keys | {"schedule", "constraints"})
                or not isinstance(case["db_isolation"], str)
                or case["db_isolation"] not in ISOLATIONS):
            raise ValueError(f"Invalid capture case {case['id']}")
        for key in CAPTURE_INPUTS:
            if key in case and (not isinstance(case[key], str) or not (root / case[key]).is_file()):
                raise ValueError(f"Missing {key} for {case['id']}")
        try:
            plan = load(root / case["plan"])
        except json.JSONDecodeError as error:
            raise ValueError(f"Invalid JSON in register plans: {case['id']}") from error
        if not isinstance(plan, dict):
            raise ValueError(f"Invalid register plan: {case['id']}")
        if vo.is_versioned(plan) != ("constraints" in case):
            raise ValueError("Versioned plan requires its constraints and schedule")
        if plan.get("generator") in directed.GENERATORS:
            if "schedule" not in case:
                raise ValueError("Directed plan requires its schedule")
            gates = load(root / case["schedule"])
            if vo.is_versioned(plan):
                actual, _ = vo.identify(load(root / case["constraints"]), plan, gates, case)
                expected = vo.predictions(actual)[spec]["expected"]
            elif graph.is_graph(plan):
                proof, _ = graph.identify(plan, gates, case["db_isolation"], case["id"])
                expected = proof[spec]["expected"]
            else:
                goals, _, control = directed.decode(plan, gates)
                expected = directed.expected(goals, case["db_isolation"], spec)
                if control:
                    expected = "accept"
        elif "schedule" in case:
            kind = witness_kind(plan["sessions"], load(root / case["schedule"]))
            expected = controlled_expectation(kind, case["db_isolation"], spec)
        else:
            expected = "unknown"
        if case["expected"] != expected:
            raise ValueError(f"Expected {expected} for {case['id']}")


def connection(ref):
    prefix = "ISOVISTA_" + ref.upper() + "_"
    values = {}
    for key in ("url", "username", "password"):
        value = os.environ.get(prefix + key.upper())
        if value is None or not value or any(c in value for c in "\r\n\0"):
            raise ValueError(f"Missing or invalid {prefix + key.upper()}")
        # Java Properties.load(InputStream) uses Latin-1 and backslash escapes.
        values[key] = value.replace("\\", "\\\\").replace(" ", "\\ ").replace("\t", "\\t").replace("\f", "\\f")
    if not values["url"].startswith("jdbc:postgresql://"):
        raise ValueError("Expected a PostgreSQL JDBC URL")
    data = "".join(f"db.{key}={value}\n" for key, value in values.items())
    encoded = data.encode("utf-16-be")
    escaped = "".join(chr(n) if n < 128 else f"\\u{n:04x}" for n in
                      (int.from_bytes(encoded[i:i+2], "big") for i in range(0, len(encoded), 2)))
    return os.environ.get(prefix + "NETWORK", "bridge"), escaped


# Keep JDBC properties and console output in the disposable container. Export only capture evidence.
_COLLECT = """
set -eu
set -- --collect-only --execute-plan /plan/plan.json --sha256 "$1"
if test -f /plan/schedule.json; then set -- "$@" --schedule /plan/schedule.json; fi
status=0
java -jar "$JAR" "$@" /dev/stdin >/tmp/collector.log 2>&1 || status=$?
if test -d result/run_capture/captures/capture-1; then
    cp -r result/run_capture/captures/capture-1/. /evidence/
elif test -d current/captures/capture-1; then
    cp -r current/captures/capture-1/. /evidence/
fi
exit "$status"
"""


def execute(image, jar, plan, evidence, db, isolation):
    network, credentials = db
    settings = credentials + f"db.type=POSTGRES-SAVE\ndb.isolation={isolation}\noutput.run_id=run_capture\n"
    name = "isovista-capture-" + uuid.uuid4().hex
    args = ["docker", "run", "--rm", "-i", "--init", "--name", name, "--network", network,
            "--workdir", "/tmp", "--entrypoint", "sh", "--env", "JAR=" + jar,
            "--mount", f"type=bind,source={plan},target=/plan,readonly",
            "--mount", f"type=bind,source={evidence},target=/evidence",
            image, "-c", _COLLECT, "capture", sha256(plan / "plan.json")]
    try:
        result = subprocess.run(args, input=settings.encode("ascii"), capture_output=True, timeout=240)
    except BaseException:
        subprocess.run(["docker", "rm", "-f", name], capture_output=True, timeout=30)
        raise
    if result.returncode:
        raise ValueError(f"Collector exited with code {result.returncode}")


def controlled_reads(events, history, isolation, sessions=None, schedule=None):
    """Confirm controlled two-transaction register witnesses."""
    kind = "repeat-read" if sessions is None else witness_kind(sessions, schedule)
    ops = [e for e in events if e["record_type"] == "operation"]
    commits = {e["txn_id"]: e for e in events if e["record_type"] == "transaction"
               and e["status"] == "committed"}
    signature = [(e["txn_id"], e["op_id"], e["type"], e["key"], e["value"]) for e in ops]
    if kind in ("shared-read", "serial-update"):
        serial = kind == "serial-update"
        second = 1 if serial else 0
        first_write = 1 if serial else 2
        expected = [(1, 1, "read", 1, 0), (1, 2, "write", 1, 1),
                    (2, 1, "read", 1, second), (2, 2, "write", 1, 2)]
        if not serial:
            expected[1], expected[2] = expected[2], expected[1]
        if (isolation != "TRANSACTION_READ_COMMITTED" or set(commits) != {1, 2}
                or any(e.get("attempt", 0) != 0 for e in events) or signature != expected
                or any(op["start_ns"] > op["end_ns"] for op in ops)
                or any(a["end_ns"] > b["start_ns"] for a, b in zip(ops, ops[1:]))
                or not ops[first_write]["end_ns"] <= commits[1]["end_ns"] <= ops[first_write + 1]["start_ns"]
                or ops[3]["end_ns"] > commits[2]["end_ns"]
                or history.read_text(encoding="utf-8").splitlines() != [
                    "w(1,0,0,0)", "r(1,0,1,1)", "w(1,1,1,1)", f"r(1,{second},2,2)", "w(1,2,2,2)"]):
            raise ValueError("Update interleaving or observed values not confirmed")
        return [0, second]
    if kind == "repeat-read":
        _, expected, _ = ISOLATIONS[isolation]
        if (set(commits) != {1, 2} or any(e.get("attempt", 0) != 0 for e in events)
                or signature != [(1, 1, "read", 1, 0), (2, 1, "write", 1, 1),
                                 (2, 2, "read", 1, 1), (1, 2, "read", 1, expected[1])]
                or not (ops[0]["end_ns"] <= ops[1]["start_ns"] <= ops[1]["end_ns"]
                        <= ops[2]["start_ns"] <= ops[2]["end_ns"] <= commits[2]["end_ns"]
                        <= ops[3]["start_ns"] <= ops[3]["end_ns"] <= commits[1]["end_ns"])
                or history.read_text(encoding="utf-8").splitlines() != [
                    "w(1,0,0,0)", "r(1,0,1,1)", f"r(1,{expected[1]},1,1)", "w(1,1,2,2)", "r(1,1,2,2)"]):
            raise ValueError("Repeat-read interleaving or observed values not confirmed")
        return [ops[0]["value"], ops[3]["value"]]
    if kind == "write-skew":
        if (isolation not in ("TRANSACTION_REPEATABLE_READ", "TRANSACTION_READ_COMMITTED")
                or set(commits) != {1, 2} or any(e.get("attempt", 0) != 0 for e in events)
                or signature != [(1, 1, "read", 1, 0), (1, 2, "read", 2, 0),
                                 (2, 1, "read", 1, 0), (2, 2, "read", 2, 0),
                                 (1, 3, "write", 1, 1), (2, 3, "write", 2, 1)]
                or not (ops[0]["end_ns"] <= ops[1]["start_ns"] <= ops[1]["end_ns"]
                        <= ops[2]["start_ns"] <= ops[2]["end_ns"] <= ops[3]["start_ns"]
                        <= ops[3]["end_ns"] <= ops[4]["start_ns"] <= ops[4]["end_ns"]
                        <= commits[1]["end_ns"] <= ops[5]["start_ns"] <= ops[5]["end_ns"]
                        <= commits[2]["end_ns"])
                or history.read_text(encoding="utf-8").splitlines() != [
                    "w(1,0,0,0)", "w(2,0,0,0)", "r(1,0,1,1)", "r(2,0,1,1)", "w(1,1,1,1)",
                    "r(1,0,2,2)", "r(2,0,2,2)", "w(2,1,2,2)"]):
            raise ValueError("Write-skew interleaving or observed values not confirmed")
        return [ops[0]["value"], ops[1]["value"]]
    raise ValueError("Unsupported controlled witness plan")


def validate_projection(sessions, events, outcomes, history):
    """Compare each exported business operation to its final confirmed JDBC attempt."""
    attempts = defaultdict(list)
    operations = defaultdict(list)
    for event in events:
        if event["record_type"] == "transaction":
            attempts[event["txn_id"]].append(event)
        elif event["record_type"] == "operation":
            operations[event["txn_id"], event["attempt"]].append(event)
    keys = set()
    expected = []
    for session in sessions:
        for txn in session["transactions"]:
            tid = txn["id"]
            keys.update(op["key"] for op in txn["operations"])
            ends = attempts[tid]
            status = outcomes[str(tid)]
            if (status not in ("committed", "aborted") or not ends or ends[-1]["status"] != status
                    or any(e["status"] != "aborted" for e in ends[:-1])
                    or any(e["attempt"] != i for i, e in enumerate(ends))):
                raise ValueError(f"Unconfirmed transaction {tid}")
            if status == "aborted":
                continue
            observed = operations[tid, ends[-1]["attempt"]]
            for index, (step, event) in enumerate(zip(txn["operations"], observed, strict=True), 1):
                if (event["session_id"] != session["id"] or event["op_id"] != index
                        or event["type"] != step["type"].lower() or event["key"] != step["key"]
                        or event["rows"] != 1 or event["value"] is None
                        or (step["type"] == "WRITE" and step["value"] != event["value"])):
                    raise ValueError(f"Operation mismatch for transaction {tid}")
                expected.append(f"{event['type'][0]}({event['key']},{event['value']},{session['id']},{tid})")
    lines = history.read_text(encoding="utf-8").splitlines()
    if (set(lines[:len(keys)]) != {f"w({key},0,0,0)" for key in keys}
            or lines[len(keys):] != expected):
        raise ValueError("Frozen history differs from committed trace")


def validate_attempts(sessions, events, summary):
    """Reconcile each session independently. Other sessions can interleave at any point."""
    limit = summary["max_attempts"]
    if type(limit) is not int or limit < 1:
        raise ValueError("Invalid attempt limit")
    streams = defaultdict(deque)
    for event in events:
        sid = event["session_id"]
        if type(sid) is not int or event.get("capture_id") != summary["capture_id"]:
            raise ValueError("Invalid session or capture identity")
        streams[sid].append(event)

    for session in sessions:
        sid = session["id"]
        stream = streams.pop(sid, None)
        if not stream or stream.popleft().get("record_type") != "session":
            raise ValueError(f"Missing session start: {sid}")
        for txn in session["transactions"]:
            tid = txn["id"]
            attempt = 0
            while True:
                def take():
                    event = stream.popleft() if stream else {}
                    if (type(event.get("txn_id")) is not int or event["txn_id"] != tid
                            or type(event.get("attempt")) is not int or event["attempt"] != attempt):
                        raise ValueError(f"Unexpected transaction or attempt: {sid}/{tid}/{attempt}")
                    return event

                if attempt >= limit or take()["record_type"] != "begin":
                    raise ValueError(f"Invalid attempt start: {tid}/{attempt}")
                event = take()
                for index, step in enumerate(txn["operations"], 1):
                    if event["record_type"] == "wait" and event.get("op_id") == index:
                        event = take()
                    if event["record_type"] == "rollback":
                        break
                    for kind in ("request", "operation"):
                        if (event["record_type"] != kind or event.get("op_id") != index
                                or event.get("type") != step["type"].lower() or event.get("key") != step["key"]
                                or (step["type"] == "WRITE" and event.get("value") != step["value"])):
                            raise ValueError(f"Invalid {kind}: {tid}/{attempt}/{index}")
                        event = take()
                        if event["record_type"] == "rollback":
                            break  # a failed request need not have a response
                    if event["record_type"] == "rollback":
                        break
                if event["record_type"] == "commit_request":
                    event = take()
                elif event["record_type"] != "rollback":
                    raise ValueError(f"Missing commit request or rollback: {tid}/{attempt}")
                aborted = event["record_type"] == "rollback"
                if aborted:
                    event = take()
                if (event["record_type"] != "transaction"
                        or event["status"] != ("aborted" if aborted else "committed")):
                    raise ValueError(f"Invalid attempt outcome: {tid}/{attempt}")
                if not aborted:
                    break
                if not stream or stream[0].get("txn_id") != tid:
                    # Completed register captures exhaust the retry budget on terminal failure.
                    if attempt + 1 != limit:
                        raise ValueError(f"Premature final abort: {tid}/{attempt}")
                    break
                attempt += 1
        if stream:
            raise ValueError(f"Unexpected trailing events in session {sid}")
    if streams:
        raise ValueError("Unexpected session in capture")


def verify_control(events, history, isolation, document, schedule, name=None):
    if graph.is_graph(document):
        _, reads = graph.identify(document, schedule, isolation, name)
        return directed.verify_events(document, schedule, events, reads)
    if document.get("generator") in directed.GENERATORS:
        return directed.verify_trace(document, schedule, events, isolation)
    return controlled_reads(events, history, isolation, document["sessions"], schedule)


def inspect_capture(source, plan, evidence):
    summary = load(evidence / "capture.json")
    isolation = source["db_isolation"]
    history = evidence / "history.txt"
    document = load(plan / "plan.json")
    sessions = document["sessions"]
    events = [json.loads(line) for line in (evidence / "trace.jsonl").read_text(encoding="utf-8").splitlines()]
    actual = {e["session_id"]: e["jdbc_isolation"] for e in events if e["record_type"] == "session"}
    if ((evidence / "incomplete").exists() or summary["status"] != "complete"
            or summary["db_type"] != "POSTGRES-SAVE" or summary["requested_isolation"] != isolation
            or summary["jdbc_isolation"] != ISOLATIONS[isolation][0]
            or actual != {s["id"]: ISOLATIONS[isolation][0] for s in sessions}
            or summary["plan_sha256"] != sha256(plan / "plan.json")
            or summary["history_sha256"] != sha256(history) or not history.stat().st_size
            or summary["committed"] <= 0 or summary["committed"] != list(summary["outcomes"].values()).count("committed")
            or summary["planned"] != len(summary["outcomes"])
            or summary["planned"] != sum(len(s["transactions"]) for s in sessions)):
        raise ValueError("Capture did not reconcile with plan, isolation or history")
    validate_attempts(sessions, events, summary)
    validate_projection(sessions, events, summary["outcomes"], history)
    result = {"sha256": summary["history_sha256"], "transactions": summary["committed"],
              "database_version": summary["database_version"], "driver_version": summary["driver_version"]}
    if document.get("generator") in directed.GENERATORS and "schedule" not in source:
        raise ValueError("Directed capture requires a schedule")
    if "schedule" in source:
        if (not summary["schedule_complete"] or summary["schedule_sha256"] != sha256(plan / "schedule.json")
                or summary["schedule_sha256"] != sha256(evidence / "schedule.json")):
            raise ValueError("Schedule not confirmed")
        gates = load(plan / "schedule.json")
        if vo.is_versioned(document):
            actual, versions = vo.identify(load(plan / "constraints.json"), document, gates, source)
            result["reads"] = vo.verify_events(document, gates, events, actual, versions)
        else:
            result["reads"] = verify_control(events, history, isolation, document, gates, source.get("id"))
    return result


def plan_hashes(config, archive):
    return {case["id"]: {key: sha256(archive / "plans" / case["id"] / (key + ".json"))
                         for key in CAPTURE_INPUTS if key in case}
            for case in config["cases"]}


def freeze(config, root, archive, image, jar, *, checkpoint=None):
    db = connection(config["capture"]["connection_ref"])
    for source in config["cases"]:
        plan = archive / "plans" / source["id"]
        plan.mkdir(parents=True)
        for key in CAPTURE_INPUTS:
            if key in source:
                shutil.copyfile(root / source[key], plan / (key + ".json"))
    verify_inputs(config, archive, frozen=True)
    if checkpoint:
        journal = archive / "checkpoints"
        journal.mkdir()
        checkpoint(journal / "_index.json", dict(image_id=image, plans=plan_hashes(config, archive),
                                                 config_sha256=sha256(archive / "experiment.yaml")))
    cases = []
    for source in config["cases"]:
        name = source["id"]
        plan = archive / "plans" / name
        evidence = archive / "captures" / name
        if checkpoint:
            # Replace this intent only after collecting evidence.
            checkpoint(journal / (name + ".json"), {"id": name, "state": "started"})
        evidence.mkdir(parents=True)
        case = {"id": name, "plan": f"plans/{name}/plan.json", "capture": f"captures/{name}/capture.json",
                "expected": source["expected"], "db_isolation": source["db_isolation"],
                "plan_sha256": sha256(plan / "plan.json"), "history": f"inputs/{name}.txt",
                "sha256": None, "transactions": None}
        try:
            execute(image, jar, plan, evidence, db, source["db_isolation"])
            case.update(inspect_capture(source, plan, evidence))
            shutil.copyfile(evidence / "history.txt", archive / case["history"])
        except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError) as error:
            case["capture_error"] = str(error)
            (evidence / "incomplete").touch()
        case["evidence"] = {p.relative_to(archive).as_posix(): sha256(p)
                            for directory in (plan, evidence) for p in sorted(directory.iterdir()) if p.is_file()}
        if checkpoint:
            checkpoint(journal / (name + ".json"), case)
        print(name, case.get("capture_error", case["sha256"]), flush=True)
        cases.append(case)
    return cases


def verify_sources(config, archive, root, cases):
    for source, case in zip(config["cases"], cases, strict=True):
        if (case["id"], case["db_isolation"], case["expected"]) != (
                source["id"], source["db_isolation"], source["expected"]):
            raise ValueError("Capture identity changed")
        for key in CAPTURE_INPUTS:
            if key in source and sha256(root / source[key]) != sha256(archive / "plans" / case["id"] / (key + ".json")):
                raise ValueError(f"Changed {key} for {case['id']}")
        verify_evidence(archive, case)
        if not case.get("capture_error"):
            name = case["id"]
            observed = inspect_capture(source, archive / "plans" / name, archive / "captures" / name)
            if any(case.get(key) != value for key, value in observed.items()):
                raise ValueError(f"Changed capture metadata: {name}")
