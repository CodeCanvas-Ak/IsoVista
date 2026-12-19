"""Run the doctor-duty experiment on a disposable DB9 cloud database over verified TLS."""
import os
import re
import sys
from contextlib import ExitStack, closing, contextmanager

from doctor_duty import STEPS, expected, validate_rows
from duty_journal import run, same
from predicate import write_json

PRODUCT = "DB9"
LEVELS = {"rc": "read committed", "rr": "repeatable read"}


def inspect_table(table):
    return ("SELECT count(*) FROM information_schema.tables "
            f"WHERE table_schema='public' AND table_name='{table}'")


def failed_cleanup(output, sessions, table, state, execute):
    # A lost CREATE reply does not establish ownership. Do not drop in that case.
    summary = dict(table=table, last_state=state, cleanup="unconfirmed")
    try:
        for key in "AB":
            sessions[key].close()
        if state == "created":
            execute("O", f"DROP TABLE {table}")
        result = execute("O", inspect_table(table))
        same(result, dict(tag="SELECT 1", rows=[[0]], notices=[]), "Could not confirm cleanup")
        summary["cleanup"] = "absent"
    except Exception as exc:
        summary["error_type"] = type(exc).__name__
    try:
        write_json(output / "cleanup.json", summary)
    except OSError:
        print("Failed to record DB9 cleanup status", file=sys.stderr)


@contextmanager
def connect(table, output, user, password):
    import certifi
    import psycopg

    if not user or not password:
        raise ValueError("Set ISOVISTA_DB9_USER and ISOVISTA_DB9_PASSWORD for a disposable DB9 instance")
    state = "not_created"
    with ExitStack() as stack:
        sessions = {}
        notices = []

        def warning(message):
            # Preserve the category without tenant IDs or other arbitrary message detail.
            text = message.message_primary.lower()
            downgrade = all(word in text for word in ("serializable", "downgraded", "repeatable read"))
            notices.append(dict(state=message.sqlstate, downgrade=downgrade))

        for key in "OAB":
            try:
                conn = psycopg.connect(host="pg.db9.io", port=5433, dbname="postgres", user=user, password=password,
                                       sslmode="verify-full", sslrootcert=certifi.where(), connect_timeout=20,
                                       autocommit=True, prepare_threshold=None)
            except psycopg.Error:
                raise RuntimeError("DB9 connection failed. Verify the trial credentials and TLS endpoint.") from None
            sessions[key] = stack.enter_context(closing(conn))
            if not conn.pgconn.ssl_in_use:
                raise RuntimeError("DB9 TLS negotiation failed")
            conn.add_notice_handler(warning)

        def execute(actor, sql):
            nonlocal state
            notices.clear()
            try:
                if sql.startswith("CREATE TABLE "):
                    state = "creating"
                elif sql.startswith("DROP TABLE "):
                    state = "dropping"
                cursor = sessions[actor].execute(sql)
                if cursor.statusmessage == "CREATE TABLE":
                    state = "created"
                elif cursor.statusmessage == "DROP TABLE":
                    state = "dropped"
                rows = [list(row) for row in cursor.fetchall()] if cursor.description else []
                return dict(tag=cursor.statusmessage, rows=rows, notices=notices.copy())
            except psycopg.Error as exc:
                if exc.sqlstate == "40001" and sql == "COMMIT":
                    return dict(error="40001")
                raise RuntimeError(f"DB9 {actor} {sql.split()[0]} failed ({exc.sqlstate or 'unconfirmed'})") from None

        try:
            yield "psycopg " + psycopg.__version__, execute
        except BaseException:
            if state != "not_created":
                failed_cleanup(output, sessions, table, state, execute)
            raise


class DB9:
    def __init__(self, invoke, table):
        self.invoke = invoke
        self.table = table
        self.sessions = {}
        self.transactions = set()
        self.roster = f"SELECT doctor, active FROM {table} ORDER BY doctor"

    def sql(self, actor, statement, tag=None, *, warnings=None):
        result = self.invoke(actor, statement)
        if "error" in result:
            raise ValueError("Unplanned DB9 failure outside the same-row control")
        rows = result["rows"]
        if not isinstance(rows, list) or (tag and rows):
            raise ValueError("Unexpected DB9 rows")
        same(result, dict(tag=tag or f"SELECT {len(rows)}", rows=rows, notices=warnings or []),
             f"Unexpected DB9 result for {actor} {statement.split()[0]}")
        return rows

    def verify(self):
        versions = set()
        for actor in "OAB":
            self.sql(actor, "SET statement_timeout=15000", "SET")
            (version, pid), = self.sql(actor, "SELECT version(), pg_backend_pid()")
            if (not re.fullmatch(r"PostgreSQL [0-9.]+ \(db9-server [\w.-]+ [0-9-]+ on TiKV\)", version)
                    or type(pid) is not int or pid <= 0 or pid in self.sessions.values()):
                raise ValueError("Expected three distinct DB9 sessions")
            versions.add(version)
            self.sessions[actor] = pid
            tls = self.sql(actor, "SELECT ssl, version FROM pg_stat_ssl WHERE pid = pg_backend_pid()")
            same(tls, [[True, "TLSv1.3"]], "Missing DB9 TLS evidence")
        version, = versions
        return version

    def begin(self, actor, mode):
        level = LEVELS[mode]
        self.sql(actor, "BEGIN ISOLATION LEVEL " + level.upper(), "BEGIN")
        same(self.sql(actor, "SHOW transaction_isolation"), [[level]], "Wrong effective DB9 isolation")
        (pid, txid), = self.sql(actor, "SELECT pg_backend_pid(), txid_current()")
        if (type(pid) is not int or pid != self.sessions[actor] or type(txid) is not int
                or txid <= 0 or txid in self.transactions):
            raise ValueError("Reused or mismatched DB9 transaction")
        self.transactions.add(txid)

    def controls(self):
        self.sql("A", "BEGIN", "BEGIN")
        self.sql("A", "SET TRANSACTION ISOLATION LEVEL SERIALIZABLE", "SET",
                 warnings=[dict(state="01000", downgrade=True)])
        same(self.sql("A", "SHOW transaction_isolation"), [["repeatable read"]], "Unconfirmed isolation downgrade")
        self.sql("A", "ROLLBACK", "ROLLBACK")
        self.sql("O", f"INSERT INTO {self.table} VALUES (1,0)", "INSERT 0 1")
        update = f"UPDATE {self.table} SET active="
        self.begin("A", "rr")
        same(self.sql("A", self.roster), [[1, 0]], "Missing initial read")
        self.begin("B", "rr")
        self.sql("B", update + "2 WHERE doctor=1", "UPDATE 1")
        self.sql("B", "COMMIT", "COMMIT")
        self.sql("A", update + "1 WHERE doctor=1", "UPDATE 1")
        same(self.sql("A", self.roster), [[1, 1]], "Missing provisional update")
        same(self.invoke("A", "COMMIT"), dict(error="40001"), "Expected a confirmed stale-write abort")
        same(self.sql("O", self.roster), [[1, 2]], "Failed update became visible")
        self.begin("A", "rr")
        same(self.sql("A", self.roster), [[1, 2]], "Retry did not acquire a fresh snapshot")
        self.sql("A", update + "3 WHERE doctor=1", "UPDATE 1")
        self.sql("A", "COMMIT", "COMMIT")
        same(self.sql("O", self.roster), [[1, 3]], "Missing recovery write")
        self.sql("O", f"DELETE FROM {self.table}", "DELETE 1")
        return dict(transport="TLSv1.3", requested="serializable", effective="repeatable read", warning="01000",
                    failed_step="commit", sql_state="40001", initial=0, provisional=1, retry_read=2, recovered=3)

    def capture(self, case, mode, plan):
        doctors = list(range(1, plan["doctors"] + 1))
        values = ",".join(f"({i},1)" for i in doctors)
        self.sql("O", f"INSERT INTO {self.table} VALUES {values}", f"INSERT 0 {len(doctors)}")

        def roster(actor):
            rows = self.sql(actor, self.roster)
            if (any(type(i) is not int or type(v) is not int or v not in (0, 1) for i, v in rows)
                    or [i for i, _ in rows] != doctors):
                raise ValueError("Unexpected DB9 doctor state")
            return [i for i, v in rows if v], [i for i, v in rows if not v]

        def snapshot(name):
            on, off = roster("O")
            return dict(event=name, complete=True, input=plan, onDuty=on, reserve=off)

        events, seen = [snapshot("initial")], {}
        for step in STEPS[plan["schedule"]]:
            who, action = step.split("_")
            actor = who.upper()
            event = dict(event=step, complete=True)
            if action == "update":
                doctor = 1 if actor == "A" else 2
                self.begin(actor, mode)
                self.sql(actor, f"UPDATE {self.table} SET active=0 WHERE doctor={doctor} AND active=1", "UPDATE 1")
                event.update(doctor=doctor, affected=1)
            elif action == "count":
                seen[actor], _ = roster(actor)
                event.update(count=len(seen[actor]), onDuty=seen[actor])
            else:
                decision = "COMMIT" if seen[actor] else "ROLLBACK"
                self.sql(actor, decision, decision)
                event.update(outcome="committed" if seen[actor] else "rolled_back")
            events.append(event)
        final = snapshot("final")
        events.append(final)
        self.sql("O", f"DELETE FROM {self.table}", f"DELETE {len(doctors)}")
        diff = expected(case, mode, PRODUCT)
        validate_rows(diff, events, dict(final_on_duty=final["onDuty"], final_reserve=final["reserve"]))
        return dict(format="doctor-duty-history/v1", events=events), diff


def experiment(invoke, table, plans):
    db = DB9(invoke, table)
    version = db.verify()
    db.sql("O", f"CREATE TABLE {table} (doctor INT PRIMARY KEY, active INT NOT NULL)", "CREATE TABLE")
    controls = db.controls()
    cases = {}
    for case, plan in plans.items():
        for mode, isolation in LEVELS.items():
            cases[f"{case}-{mode}"] = (case, isolation, *db.capture(case, mode, plan))
    db.sql("O", f"DROP TABLE {table}", "DROP TABLE")
    remaining = db.sql("O", inspect_table(table))
    same(remaining, [[0]], "Private DB9 table remains")
    return version, controls, cases


def describe(controls):
    return [f"Verified three {controls['transport']} sessions. SERIALIZABLE was downgraded to REPEATABLE READ "
            f"({controls['warning']}).",
            f"A stale update succeeded provisionally but COMMIT returned {controls['sql_state']}. "
            f"The retry read {controls['retry_read']} and committed {controls['recovered']}.",
            "RC and RR denote READ COMMITTED and REPEATABLE READ. Only these levels enter the histories."]


def main():
    user = os.environ.pop("ISOVISTA_DB9_USER", None)
    password = os.environ.pop("ISOVISTA_DB9_PASSWORD", None)
    return run(__doc__, PRODUCT, lambda table, output: connect(table, output, user, password), experiment, describe)


if __name__ == "__main__":
    raise SystemExit(main())
