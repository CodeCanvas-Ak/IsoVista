"""Two snapshot writers on distinct doctors and an independent same-predicate control."""
from dgraph_tx import Conflict, Tx
from doctor_duty import STEPS


def _rows(tx, uids):
    data = tx.query("{ q(func: uid(%s)) { uid doctor active value } }" % ",".join(uids))
    rows = data["q"]
    if len(rows) != len(uids) or {r["uid"] for r in rows} != set(uids):
        raise RuntimeError("Missing or unexpected Dgraph UID")
    return rows


def _state(tx, uids):
    rows = _rows(tx, uids)
    for row in rows:
        doctor = row.get("doctor")
        if (type(doctor) is not int or not 1 <= doctor <= len(uids) or uids[doctor - 1] != row["uid"]
                or type(row.get("active")) is not bool):
            raise RuntimeError("Invalid doctor or active predicate")
    return (sorted(r["doctor"] for r in rows if r["active"]),
            sorted(r["doctor"] for r in rows if not r["active"]))


def _cleanup(post, uids, fields):
    tx = Tx(post)
    tx.mutate({"delete": [dict(uid=uid, **dict.fromkeys(fields)) for uid in uids]})
    tx.commit()


def capture(post, plan, emit):
    setup = Tx(post)
    blank = [{"uid": f"_:doctor{d}", "doctor": d, "active": True} for d in range(1, plan["doctors"] + 1)]
    assigned = setup.mutate({"set": blank})["uids"]
    uids = [assigned[f"doctor{d}"] for d in range(1, len(blank) + 1)]
    if len(set(uids)) != len(blank):
        raise RuntimeError("Duplicate doctor UID")
    setup.commit()

    def roster(event):
        tx = Tx(post)
        on, reserve = _state(tx, uids)
        tx.abort()
        emit(dict(event=event, input=plan, onDuty=on, reserve=reserve, complete=True), tx.start_ts, 0)

    roster("initial")
    writers = {"a": Tx(post), "b": Tx(post)}
    seen = {}
    for step in STEPS[plan["schedule"]]:
        who, action = step.split("_")
        tx = writers[who]
        event = dict(event=step, complete=True)
        commit = 0
        if action == "update":
            doctor = 1 if who == "a" else 2
            uid = uids[doctor - 1]
            tx.mutate({"set": [{"uid": uid, "active": False}]})
            row, = _rows(tx, [uid])
            if row["doctor"] != doctor or row["active"] is not False:
                raise RuntimeError("Update not visible to its writer")
            event.update(doctor=doctor, affected=1)
        elif action == "count":
            seen[who], _ = _state(tx, uids)
            event.update(count=len(seen[who]), onDuty=seen[who])
        elif seen[who]:
            commit = tx.commit()
            event.update(outcome="committed")
        else:
            tx.abort()
            event.update(outcome="rolled_back")
        emit(event, tx.start_ts, commit)
    roster("final")
    _cleanup(post, uids, ["doctor", "active"])


def control(post):
    setup = Tx(post)
    uid = setup.mutate({"set": [{"uid": "_:control", "value": 0}]})["uids"]["control"]
    setup_commit = setup.commit()

    def stage(value, expected):
        tx = Tx(post)
        old = _rows(tx, [uid])[0]["value"]
        if type(old) is not int or old != expected:
            raise RuntimeError("Unexpected probe value")
        tx.mutate({"set": [{"uid": uid, "value": value}]})
        return tx, old

    a, first = stage(1, 0)
    b, second = stage(2, 0)
    if not set(a.keys).intersection(b.keys):
        raise RuntimeError("No shared conflict key")
    a_commit = a.commit()
    try:
        b.commit()
    except Conflict as error:
        reason = str(error)
    else:
        raise RuntimeError("Expected a same-predicate conflict")
    retry, value = stage(3, 1)
    retry_commit = retry.commit()
    final = Tx(post)
    observed = _rows(final, [uid])[0]["value"]
    final.abort()
    _cleanup(post, [uid], ["value"])
    return dict(uid=uid, setup_commit=setup_commit, a_start=a.start_ts, b_start=b.start_ts, a_commit=a_commit,
                conflict=reason, retry_start=retry.start_ts, retry_commit=retry_commit, final_start=final.start_ts,
                reads=[first, second, value, observed])
