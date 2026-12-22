"""Run doctor duty against a disposable YDB Query Service and audit its native aborts."""
import re
from collections import deque

from doctor_duty import STEPS, serializable
from duty_journal import run, same
from ydb_session import IMAGE, MODE, PROBE, connect

PRODUCT = "YDB"


class YDB:
    def __init__(self, invoke, table):
        self.invoke = invoke
        self.table = table
        self.sessions = {}
        self.active = {}
        self.used = set()
        self.select = f"SELECT doctor, active FROM {table} ORDER BY doctor"
        self.insert = f"INSERT INTO {table} (doctor,active) VALUES "

    def call(self, actor, command, *, abort=False):
        reply = self.invoke(actor, command).copy()
        sid = reply.pop("session")
        if actor not in self.sessions:
            if sid in self.sessions.values() or not re.fullmatch("[0-9a-f]{64}", sid):
                raise ValueError("Invalid or reused YDB session")
            self.sessions[actor] = sid
        same(sid, self.sessions[actor], "YDB session changed")
        if command == "VERSION":
            version = reply["version"]
            if "Commit: 1bd0f9c372384549fe4ff21c29f44609a20f5450" not in version or "Branch: tags/26.2.1.14" not in version:
                raise ValueError("Unexpected YDB version")
            same(reply, dict(version=version, image=IMAGE), "Unexpected server image")
            return "YDB 26.2.1.14"
        if command == "TABLE EXISTS":
            same(reply, dict(exists=False), "YDB table remains")
            return
        if command == "BEGIN " + PROBE:
            same(reply, dict(mode=PROBE, status=400010, issues=[0], unsupported=True),
                 "Missing explicit rejection of snapshot writes")
            return
        if command == "BEGIN " + MODE:
            tx = reply["tx"]
            if actor in self.active or tx in self.used or not re.fullmatch("[0-9a-f]{64}", tx):
                raise ValueError("Missing or reused YDB transaction")
            same(reply, dict(mode=MODE, tx=tx), "Wrong transaction mode")
            self.used.add(tx)
            self.active[actor] = tx
            return
        if actor != "O":
            same(reply.pop("tx"), self.active[actor], "Wrong transaction")
        if abort:
            issues = reply.get("issues")
            if not isinstance(issues, list) or not all(type(code) is int for code in issues) or 2001 not in issues:
                raise ValueError("No lock invalidation")
            same(reply, dict(status=400040, issues=issues, unsupported=False), "Unconfirmed YDB abort")
            del self.active[actor]
        elif command in ("COMMIT", "ROLLBACK"):
            same(reply, dict(ack=command), "Unconfirmed transaction end")
            del self.active[actor]
        else:
            rows = reply["rows"]
            same(reply, dict(rows=rows), "Unexpected YDB response")
            return rows

    def sql(self, actor, command, rows=None):
        same(self.call(actor, command), [] if rows is None else [rows], "Unexpected YDB result set")

    def begin(self, actor):
        self.call(actor, "BEGIN " + MODE)

    def controls(self):
        self.call("A", "BEGIN " + PROBE)
        self.sql("O", self.insert + "(1,0)")
        update = f"UPDATE {self.table} SET active="
        suffix = " WHERE doctor=1 RETURNING doctor, active"

        def row(value):
            return [dict(doctor=1, active=value)]

        self.begin("A")
        self.sql("A", self.select, row(0))
        self.begin("B")
        self.sql("B", update + "2" + suffix, row(2))
        self.call("B", "COMMIT")
        self.call("A", update + "1" + suffix, abort=True)
        self.sql("O", self.select, row(2))
        self.begin("A")
        self.sql("A", self.select, row(2))
        self.sql("A", update + "3" + suffix, row(3))
        self.call("A", "COMMIT")
        self.sql("O", self.select, row(3))
        self.sql("O", f"DELETE FROM {self.table}")
        return dict(snapshot_write_rejected=400010, stale_update_aborted=400040, retry_read=2, recovered=3)

    def capture(self, case, plan):
        doctors = list(range(1, plan["doctors"] + 1))
        self.sql("O", self.insert + ",".join(f"({i},1)" for i in doctors))

        def roster(actor):
            rows, = self.call(actor, self.select)
            on = [r["doctor"] for r in rows if r["active"]]
            same(rows, [dict(doctor=i, active=int(i in on)) for i in doctors], "Invalid roster")
            return on

        def snapshot(name):
            on = roster("O")
            return dict(event=name, input=plan, complete=True, onDuty=on, reserve=[i for i in doctors if i not in on])

        events = [snapshot("initial")]
        seen, outcomes = {}, {}
        expect_conflict = plan["schedule"] != "serial"
        attempts = {}
        steps = deque((step, 1) for step in STEPS[plan["schedule"]])
        while steps:
            step, attempt = steps.popleft()
            actor = step[0].upper()
            doctor = 1 if actor == "A" else 2
            event = dict(event=step, attempt=attempt, complete=True)
            if step.endswith("_update"):
                self.begin(actor)
                attempts[actor] = attempt
                self.sql(actor, f"UPDATE {self.table} SET active=0 WHERE active=1 AND doctor={doctor} "
                         "RETURNING doctor, active", [dict(doctor=doctor, active=0)])
                event.update(doctor=doctor, affected=1)
            elif step.endswith("_count"):
                visible = seen[actor] = roster(actor)
                sees_a_commit = actor == "B" and (not expect_conflict or attempt == 2)
                expected = [i for i in doctors if i != doctor and not (i == 1 and sees_a_commit)]
                same(visible, expected, "Unexpected snapshot or stale retry")
                event.update(count=len(visible), onDuty=visible)
            elif expect_conflict and step == "b_end" and attempt == 1:
                self.call(actor, "COMMIT", abort=True)
                event.update(outcome="ydb_aborted", errorCode=400040)
                steps.extend((name, 2) for name in ("b_update", "b_count", "b_end"))
            else:
                self.call(actor, "COMMIT" if seen[actor] else "ROLLBACK")
                outcomes[actor] = "committed" if seen[actor] else "rolled_back"
                event.update(outcome=outcomes[actor])
            events.append(event)
        events.append(snapshot("final"))
        final = events[-1]["onDuty"]
        diff = dict(input=plan, initial=doctors, seen_by_a=seen["A"], seen_by_b=seen["B"],
                    outcomes=outcomes, final_on_duty=final, covered=bool(final), attempts=attempts)
        if events[0]["onDuty"] != doctors or not final or not serializable(diff):
            raise ValueError("Unexpected YDB initial or final roster")
        self.sql("O", f"DELETE FROM {self.table}")
        self.sql("O", self.select, [])
        return case, "SerializableReadWrite", dict(format="doctor-duty-history/v2", events=events), diff


def experiment(invoke, table, plans):
    db = YDB(invoke, table)
    version = db.call("O", "VERSION")
    db.sql("O", f"CREATE TABLE {table} (doctor Int32 NOT NULL, active Int32, PRIMARY KEY (doctor))")
    controls = db.controls()
    cases = {case: db.capture(case, plan) for case, plan in plans.items()}
    db.sql("O", f"DROP TABLE {table}")
    db.call("O", "TABLE EXISTS")
    return version, controls, cases


def describe(controls):
    return ["SerializableReadWrite. Snapshot writes were rejected at BEGIN (400010).",
            "A stale update aborted (400040). A new transaction read 2 and committed 3.",
            "B's first commit aborted in skew, spare and staggered. The table shows terminal attempts."]


if __name__ == "__main__":
    raise SystemExit(run(__doc__, PRODUCT, connect, experiment, describe))
